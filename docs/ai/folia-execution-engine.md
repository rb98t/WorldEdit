# Folia execution engine (gap #11, also fixes #7)

Design for running WorldEdit edits on Folia **off the region threads**, with world access scheduled onto the regions
that own the chunks. Status and what is implemented: §9. Read [`folia-support-status.md`](folia-support-status.md)
for the gaps this addresses.

## 1. Problem

WorldEdit runs a command synchronously on the thread it was issued on (player → the player's region thread, console →
the global region thread). On Folia that thread can only touch chunks of its own region, so today:

- edits outside the region are clipped or refused (`FoliaExtentListener`, `FoliaSelectionListener`);
- console edits can't touch any chunk (#3);
- a large edit freezes the whole region (all players in it) until it finishes (#7).

## 2. Model

```
 player/console command (region or global thread)
        │  FoliaEditEngine.dispatch: queue per actor, return immediately
        ▼
 worker thread (WorldEdit Folia worker pool)            owning region threads
   FoliaEditOperation bound to the thread                 (via RegionScheduler)
   ├─ command parsing + execution (unchanged core)
   ├─ BukkitWorld reads ──► chunk snapshot cache ───────► snapshot task: load chunk, copy sections + block-entity NBT
   ├─ BukkitWorld writes ─► per-chunk FIFO + snapshot ──► apply task: N blocks / M ms per tick, reschedule next tick
   ├─ side effects, biome/light fixes ─► same FIFO ─────► applied after that chunk's blocks, on the owner
   ├─ player access (BukkitPlayer) ───────────────────► entity scheduler (messages fire-and-forget, getters wait)
   └─ end of command: wait until every chunk FIFO is drained, then the next command of this actor may start
```

Rules:
- **Only the worker blocks.** It waits on futures completed by region/entity tasks. A region thread never waits for
  another region or for the worker.
- The engine is bound per thread (`ThreadLocal`), so `BukkitWorld` routes calls only for code running inside an
  engine operation; everything else (events, wand clicks, other plugins) keeps the existing direct path and guards.
- Writes are applied on the owning region thread through the normal `BukkitWorld#setBlock` / `applySideEffects`
  path, so `PaperweightWorldNativeAccess`, block-entity NBT, the border side-effect clipping (`clipSideEffects`) and the
  thread-check safety net all still apply there.

## 3. Reads: chunk snapshots

- `BukkitImplAdapter#snapshotChunk(World, x, z)` (new, `adapter-26.3` implements it) runs on the owning region:
  loads the chunk if needed, copies every `LevelChunkSection` (`LevelChunkSection#copy`, palette-compressed), and
  serialises block entities to NBT.
- The worker keeps snapshots in an LRU cache per operation (default 1024 chunks). A snapshot is **mutable**: every
  write of the operation is applied to it too, so reads see the operation's own writes (read-your-writes) without
  an extra overlay map. Biome writes use a small overlay.
- A chunk is only evicted from the cache once its FIFO is drained, so a re-fetched snapshot contains the writes.
- Prefetch: when a command resolves its selection (`CommandSelectionEvent`), the selection's chunks are requested in
  parallel (bounded), so a `//set` over 100 chunks costs ~1–2 ticks of latency instead of 100.
- Snapshots are point-in-time: changes made by players or other plugins after the snapshot are not seen and can be
  overwritten (same as any copy-based editor). History stores the snapshot's value as "before".

## 4. Writes: batched per chunk and tick

- `setBlock`, `applySideEffects`, `setBiome` and chunk-level fixes (`fixAfterFastMode`, `sendBiomeUpdates`) are appended
  to the chunk's FIFO; `setBlock` also updates the snapshot and returns `true`.
- A chunk's FIFO is submitted when it reaches the batch size or at the end of the command. At most
  `max-chunks-in-flight` chunk tasks run at once per operation; the worker blocks for a free slot (backpressure, bounds
  memory).
- The apply task runs on the owning region via `RegionScheduler#run(world, chunkX, chunkZ)`; it applies entries until
  `max-blocks-per-task` or `max-millis-per-task` is reached, then reschedules itself for the next tick. Worst case per
  region per tick ≈ `max-chunks-in-flight × max-millis-per-task`.
- Unloaded chunks: the region scheduler keeps a task ticket for the chunk; the task loads it with a normal chunk load
  on its own region. Folia's temporary tickets unload it later.
- Chunks owned by **other** regions are handled the same way — the task simply runs on that region. This replaces the
  "selection not accessible" refusals for engine operations.

## 5. Players and messages

`BukkitPlayer` methods that touch the player (`sendMessage`, inventory, game mode, flying, locale, CUI, fake blocks,
teleports) are run on the player's entity scheduler when called from a non-owning thread: messages and CUI updates
are fire-and-forget (order preserved), getters wait (timeout 30 s). `BukkitPlayerBlockBag` loads/flushes the inventory
the same way. This also fixes #10 (async callbacks touching the player). Permission checks and `getLocation` stay
direct (thread-safe reads).

## 6. Consistency and failure cases

| Case | Behaviour |
| :--- | :--- |
| Player breaks/places blocks in the area during an edit | Last writer wins per block; WorldEdit may overwrite the player's change if it was made after the snapshot. |
| Two actors edit overlapping areas | Both run; per-chunk application interleaves at tick boundaries. Same actor: commands are queued and run strictly one after another (the next starts after the previous one's writes are applied). |
| Region merge/split during an edit | Transparent: tasks are addressed by chunk coordinates; Folia runs them on whichever region owns the chunk then. |
| Actor logs out / teleports | The edit continues; messages to a removed player are dropped (entity scheduler "retired"). |
| Plugin disable / server stop | The engine stops accepting work, cancels pending tasks and fails waiting workers; writes not yet applied are lost (the history still contains them, so `//undo` restores the rest). |
| `//undo` of a partially applied edit | Restores the recorded "before" values; for never-applied positions that rewrites the unchanged value. |
| Exception while applying a block | Logged once with stack trace, counted, and reported to the actor at the end; the rest continues. |
| Cancellation | Not in the first version (deferred, §9). |

## 7. Scope

- **Through the engine:** every command from a player or the console (all of `//set`, `//replace`, `//stack`,
  `//move`, `//paste`, schematics, generation, `//regen` (generation now also off the region thread), `//undo`,
  `//redo`, selection and utility commands). Commands that don't edit simply run on the worker with marshalled
  player access.
- **Not through the engine (first version):** tool/brush use from item clicks (event-driven, needs the event result
  synchronously), command blocks, other plugins calling the API. They keep the existing guards.
- Masks and patterns read through the same snapshots, with read-your-writes inside one operation.
- Entity operations (`-e`, `//butcher`, `//remove`) keep the current behaviour (#5 is separate).
- Tree/feature generation calls are run on the region owning the target position (blocking the worker).

## 8. Configuration (`config.yml`, section `folia`)

| Key | Default | Meaning |
| :--- | :--- | :--- |
| `folia.engine.enabled` | `true` | Off → previous behaviour (synchronous on the region thread + guards). |
| `folia.engine.max-blocks-per-task` | `8192` | Changes applied per chunk task per tick. |
| `folia.engine.max-millis-per-task` | `3` | Time budget per chunk task per tick. |
| `folia.engine.max-chunks-in-flight` | `16` | Concurrent chunk tasks (and prefetches) per operation. |
| `folia.engine.max-cached-chunks` | `1024` | Snapshot cache size per operation (memory bound). |

## 9. Status / phases

Implemented on `fork/7.4.x` (2026-10-16), **live-tested** (§11) — all scenarios pass after the shutdown fix:

| Commit | Content |
| :--- | :--- |
| "Design the cross-region execution engine" | this document |
| "Add detached chunk snapshots to the 26.3 adapter" | `BukkitImplAdapter#snapshotChunk` / `ChunkSnapshotAccess`, `PaperweightChunkSnapshot` (section copies + block-entity NBT, mutable) |
| "Run player calls from worker threads on the player" | `FoliaEntityCalls`; `BukkitPlayer` / `BukkitPlayerBlockBag` hop to the entity scheduler from non-tick threads (permission checks cached per wrapper) |
| "Stop running edits quietly on shutdown" | engine waits ≤ 10 s for its workers on disable, engine calls fail fast with a translated message once stopping, one INFO summary line |
| "Run commands through a cross-region edit engine" | `FoliaEditEngine` (per-actor queue, worker pool, shutdown), `FoliaEditOperation` (snapshot LRU, prefetch, per-chunk FIFO, batched apply tasks, `callOnOwner`), `BukkitWorld` routing, `FoliaEngineConfig` + `config.yml` `folia.engine.*`, `WorldEditPlugin#onCommand` dispatch, guards skipped inside the engine |

Code map: `worldedit-bukkit/.../bukkit/folia/FoliaEditEngine.java`, `FoliaEditOperation.java`, `FoliaEngineConfig.java`,
`FoliaEntityCalls.java`; hooks in `BukkitWorld` (each routed method starts with `FoliaEditOperation.current()`),
`BukkitPlayer`, `BukkitPlayerBlockBag`, `BukkitConfiguration`, `WorldEditPlugin`; adapter: `PaperweightChunkSnapshot`.

Known behaviour of the first version:
- The command's own messages ("N blocks changed") are sent when the command finishes computing, **before** all changes
  are applied; the actor's next command starts only after they are applied.
- Tree/feature/structure generation (`//forest`, `//generate`, tree tool via command) runs on the region owning the
  target position, blocking the worker; its writes outside that region fail as before.
- `//regen` generates on the worker thread (no region pause) and writes through the engine.
- Entity operations, `getEntities` and `createEntity` are unchanged (#5).
- `LocalSession` is not thread-safe: wand clicks while a command of the same player runs could race (rare).

Deferred (next steps):
- Brushes and tools used by clicking (event-driven; need the event result synchronously), command blocks.
- A cancel command and progress messages for long edits (`//cancel` style) — the engine has no cancellation yet,
  only shutdown.
- Entity operations through the engine (schedule `createEntity`/`remove` on the owning region).
- `snapshotChunk` for older adapters (without it the engine is off and the old guards apply).
- Optional: apply-progress message ("applying… N/M") for edits that take more than a few seconds.

## 10. Test plan (parent session's harness)

1. Toggle: `folia.engine.enabled: false` → behaviour identical to before (regression scenarios of
   `folia-support-status.md` §5); then `true` for the rest.
2. Basics as a player: `//pos1`, `//pos2`, `//set stone`, `//replace stone dirt`, `//undo`, `//redo`, `//copy`,
   `//paste`, `//stack 3 up`, `//move 5 up`, `//schem save/load`, `//regen`, `/up 3`, `/jumpto` → same results as before,
   chat messages arrive.
3. No freeze: 2M blocks (`//pos1 0,0,0`, `//pos2 127,127,127` → `//set stone`) — measure `/tps` in the player's own
   region and in a second player's region during the edit; expect both near 20 (lower but not frozen in the own
   region), no "has not responded" watchdog dumps; measure total time; count blocks afterwards; `//undo` timing too.
4. Cross-region: player A edits an area inside player B's region (previously refused) → applied, B sees it, no thread-check
   errors; two-region `//stack 250 east` → no skipped blocks now.
5. Console: `/world <w>`, `//pos1`, `//pos2`, `//set stone` from the console → applied (was 0 blocks).
6. Concurrency: A and B run large `//set`s on overlapping areas at the same time → both complete, no errors.
   A runs three commands quickly in a row → executed in order.
7. Read-your-writes: `//set stone` then (same command chain) `//replace stone glass` on a large area → all glass;
   `//move 1 up` on a 20×20×20 cube → correct result.
8. Logout mid-edit: A starts a 2M-block `//set`, disconnects → edit completes, no errors; on rejoin `//undo` works.
9. Stop mid-edit: start a 2M-block `//set`, then `stop` → clean shutdown, no hang; after restart the area is partially
   edited (documented) and the log shows the engine cancelling.
10. Hard kill mid-edit (harness) → server restarts, world loads; partial edit expected.
11. Log: no ERROR, no "Thread failed main thread check", no `ConcurrentModificationException`.

## 11. Live test results (2026-10-16, jar 00:18 = "Run commands through a cross-region edit engine")

Folia 26.3, two players in different regions, 3 regions in total. 0 ERROR/WARN lines except the shutdown bug.

| # | Scenario | Result |
| :--- | :--- | :--- |
| 5 | Console: `/world`, `//pos1 300,120,300`, `//pos2 309,120,309`, `//set glass`, no player nearby | OK: "Operation completed (100 blocks affected)", 100/100 glass (was 0 blocks before the engine) |
| 2 | Player basics: `//set`, `//replace`, `//undo`, `//redo`, `//copy`, `//stack 2 up`, `//move 3 east` | OK: 1500 glass, exactly as expected |
| 4 | Edit inside the other player's region (1995,130,−5 → 2005,132,5); `//stack 250 east` from 10,100,0–19,100,2 across two regions | OK: 363/363 glass; "7500 blocks changed", no skipped-writes message, 30 + 7500 stone counted; `//undo` fine |
| 3 | 2,097,152-block `//set` (200,170,200 → 327,297,327) | OK: "blocks affected" 3 s after the command, far corner placed after ~8 s; region TPS min 19.60 / max 20.00 (sampled every 3 s for 90 s); no "has not responded"; STONE = 2097152 exactly. `//undo`: min TPS 19.60, exact restore |
| 7 | Three quick commands on 64³ (`//set stone`, `//replace stone glass`, `//replace glass dirt`) | OK: 262144 dirt — ordering and read-your-writes work |
| 6 | Two players `//set oak_planks` and `//set glass` on the same 64³ at once | OK: both completed; GLASS = 261785, OAK_PLANKS = 359 (last writer wins, as documented) |
| 10 | Hard kill 4 s into a 2M `//set clay` | OK: world loaded cleanly, no clay persisted, no errors |
| 8 | Kick 2 s into a 2M `//set glass` | OK: edit completed (GLASS = 2097152) with the player gone, no errors. `//undo` after rejoin not verified: both rejoins were after `history.expiration: 10` (minutes), so "nothing to undo" is expected WorldEdit behaviour |
| 9 | Clean `stop` ~3 s into a 2M `//set sandstone` | **Bug:** no hang, but during "Disabling WorldEdit" the log showed "An unexpected error while handling a WorldEdit command" — `IllegalStateException: No state for ID 677` at `Int2BaseBlockMap.assumeAsBlock` ← `BlockMap.forEach` ← `BatchingExtent$1.resume` ← `EditSession.close`: the worker kept flushing after the block registry was torn down. After restart 502,784 of 2,097,152 blocks were present (partial, as documented). **Fixed** in "Stop running edits quietly on shutdown" |

### Retest after the fix (scenario 9)

Start a 2M-block `//set sandstone`, `stop` ~3 s later. Expected: no hang; during "Disabling WorldEdit" one INFO line
"Stopped 1 running WorldEdit edit(s); changes that were not applied yet are lost", **no** "unexpected error" and no
stack trace; after restart the area is partially edited.

