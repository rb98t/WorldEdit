# Folia 26.3 support status

Audit of WorldEdit `7.4.6-SNAPSHOT` (fork base = `upstream/version/7.4.x` @ `a642cf0af`) against the user's
Folia 26.3 (sibling checkout `../Folia`, branch `ver/26.3.x`, `paperRef=cc7ee9ae…`). Static code review only, no runtime
testing at first; live results are in §5. Items still marked **(unverified)** need a smoke test on the local Folia server.

Effort scale: **S** ≤ ½ day · **M** 1–3 days · **L** ~1 week · **XL** multi-week / architectural.

## 1. How WorldEdit runs on Folia today

- Folia is detected in `WorldEditPlugin#isFolia()` (brand `papermc:folia`, fallback: class
  `io.papermc.paper.threadedregions.RegionizedServer`). `plugin.yml` declares `folia-supported: true`.
- Commands are executed **synchronously on the calling thread** (`PlatformCommandManager#handleCommand`):
  a player's region thread, the global region thread for console, the block's region thread for command blocks.
- `bukkit/folia/FoliaExtentListener` wraps every `EditSession` with an extent that **silently returns `false`** from
  `setBlock`/`setBiome` when `Bukkit.isOwnedByCurrentRegion(location)` is false. Reads (`getBlock`, `getFullBlock`,
  `getBiome`) are not guarded.
- Hard-blocked with `worldedit.bukkit.unsupported-on-folia` ("This feature of WorldEdit is currently not supported
  on Folia."): `BukkitWorld#createEntity`, `BukkitWorld#regenerate`, `BukkitEntity#remove`.
- Folia-aware: `BukkitPlayer`/`BukkitEntity` use `teleportAsync`; `BukkitServerInterface#schedule` uses the global
  region scheduler; `BukkitBlockCommandSender` uses the region scheduler; `onDisable` cancels global/async tasks.
- A Folia "region" is a group of loaded chunks ticked by one thread — roughly the chunks loaded around a player
  (nearby players' areas merge into one region). Anything outside it belongs to another thread or is unloaded.

## 2. Build / API targets

| Item | Value | Folia 26.3 OK? |
| :--- | :--- | :--- |
| `worldedit-bukkit` compile API | `io.papermc.paper:paper-api:1.21.5-R0.1-SNAPSHOT` (oldest supported) | Yes — Folia scheduler API has existed since 1.19.4; the plugin jar is version-independent. |
| NMS adapter | `adapter-26.3`, `paperDevBundle("26.3.build.40-alpha")`, data version 5023 | Expected yes. Reflected names in `StaticRefraction` (`getChunkFutureMainThread`, `mainThreadProcessor`, `nextTickTimeNanos`) exist in Folia's `ServerChunkCache`/`MinecraftServer`. **(unverified at runtime)** |
| Version guard | adapter refuses ≤ 26.2, only *warns* on newer data versions | OK for 26.3. |
| Baseline build | see §5 | |

No dependency bump is needed for Folia 26.3; upstream already added the 26.3 adapter (`fbedee788`).
If the user's Folia `paperRef` drifts far from Paper build 40, see `upstream-sync.md` §4.3.

## 3. Prioritized gaps

### P0 — correctness / silent data loss

#### 1. Edits outside the executing region are silently dropped
- **Behaviour:** `//set`, `//replace`, `//paste`, `//stack`, `//move`, brushes, etc. apply only to blocks owned by
  the player's region; the rest is skipped with no warning. The "N blocks changed" message only counts accepted
  changes, so users see a smaller number and a half-done edit.
- **Live test correction:** unloaded chunks *next to* the region are already owned by it (Folia keeps empty padding
  sections around loaded chunks), and loading them from the region thread grows the region further. So a long
  selection that starts near the player (x = −30 → 400, far beyond view distance) is set completely. Only areas that
  are not connected to the player's region, or that belong to another region, are dropped — and the result can depend
  on the iteration order (an edit that starts at the far end drops the far part).
- **Root cause:** `worldedit-bukkit/.../bukkit/folia/FoliaExtentListener.java` returns `false` instead of reporting;
  WorldEdit has no cross-region execution model.
- **Approach (short term):** count rejected positions in the extent and, on `EditSession#close`/commit, tell the actor
  "X blocks outside your current region were skipped" (new lang key). Optionally fail fast: before running a
  region command, check that every chunk of the selection is `isOwnedByCurrentRegion(world, cx, cz)` and refuse
  with a clear message (config toggle `folia.allow-partial-edits`).
- **Approach (long term):** see #11 (cross-region execution engine).
- **Effort:** S (warning) · S–M (pre-flight check) · XL (real fix).
- **Status (fork, "Report skipped writes, guard reads outside region" + "Refuse selections the region can't access", verified live 2026-10-14 except the skipped-writes message, §5.1):** skipped writes are counted and reported to the
  actor after the edit (`worldedit.bukkit.folia.skipped-outside-region`, or a log warning without an actor). Commands
  that take the selection (`@Selection` — the region, clipboard and generation commands) are pre-checked through the
  new core `CommandSelectionEvent`: `FoliaRegionAccess.makeAccessible` loads the selection's chunks outwards from the
  owned ones (so connected selections keep working regardless of iteration order) and the command is refused with
  `worldedit.bukkit.folia.selection-not-accessible` if any chunk stays unowned. Selections over 65536 chunks skip the
  pre-check. Not pre-checked: commands that read the selection themselves (`//count`, `//distr`, `//setbiome`, …),
  `//paste`, brushes — they rely on the per-block guards.

#### 2. Reads outside the executing region are unguarded
- **Behaviour:** anything that reads the world outside the current region — masks (`//replace`, `//gmask`),
  `//copy`/`//cut`, `//count`, `//distr`, `//stack`/`//move` sources, `//smooth`, `//naturalize`, brushes with masks,
  feature/tree generation neighbours — either throws Folia's `IllegalStateException`
  ("Cannot asynchronously load chunks" from `ServerChunkCache#syncLoad`) when the chunk is unloaded, or performs
  **racy reads** of chunks owned by another region thread when loaded. Users get a raw stack trace / "unknown error"
  or a clipboard with inconsistent data. Confirmed live for `//count` and `//copy` (§5).
- **Root cause:** `FoliaExtentListener` only overrides `setBlock`/`setBiome`; `ChunkLoadingExtent` and the adapter read
  straight from `ServerLevel`.
- **Approach:** override `getBlock`, `getFullBlock`, `getBiome` in the Folia extent: outside the region, throw a
  `RegionOperationException` with a translated message ("…outside your current Folia region") instead of touching the
  world. Combine with the pre-flight check from #1 so most commands fail before doing anything.
- **Effort:** S.
- **Status (fork, "Report skipped writes, guard reads outside region", verified live 2026-10-14, §5.1):** `BukkitWorld#getBlock`/`getFullBlock`/`getBiome` call
  `FoliaRegionAccess.checkRead` first; on a Folia tick thread that doesn't own the chunk they throw a
  `RegionOperationException` (`worldedit.bukkit.folia.read-outside-region`, with the coordinates). Non-tick threads
  (async API users) are unchanged. Note the guard sits in the world, not an extent, because `EditSession#getBlock`
  reads the world directly.

#### 3. Console (and other global-thread) commands silently do nothing
- **Status (2026-10-16):** solved by the edit engine (#11): console edits run off the global thread and are
  applied on the owning regions (live test: 100/100 blocks). Command blocks still use the old path.
- **Behaviour:** console runs on the global region thread, which owns no chunks, so every write is filtered out
  (and reads throw, see #2). CraftScripts and other plugins calling the API from the global thread / async threads
  have the same problem.
- **Root cause:** synchronous command execution + #1.
- **Approach:** on Folia, when the actor is not a player/command block, either (a) refuse region-modifying commands
  with a clear message, or (b) dispatch the command to `Bukkit.getRegionScheduler().execute(plugin, world, cx, cz, …)`
  for the selection's centre chunk — only valid when the whole selection fits in that region (re-use #1's check).
  Document the API rule for third-party plugins: create/use `EditSession`s on the owning region thread.
- **Effort:** S (refuse) · M (dispatch).
- **Status:** partly addressed by #1/#2 — console selection commands are now refused with the
  "selection not accessible" message and reads fail with a clear error instead of "0 blocks affected". Dispatching to
  the region scheduler is still open.

### P1 — blocked or unsafe features

#### 4. Undo / redo can be partially applied and lose history
- **Behaviour:** `//undo` replays the change set through a new `EditSession` on the current thread. If the player has
  moved, or the region has split since the edit, part of the undo is dropped by #1 while the history pointer still
  advances — the skipped part can no longer be undone. Same for `//redo` and session-saved history.
- **Root cause:** `LocalSession#undo`/`redo` + `FoliaExtentListener`.
- **Approach:** before undo/redo on Folia, iterate the change set's positions (in-memory change sets support this),
  collect chunks, and refuse with "move closer / into the edited area" unless all are owned. Never advance history
  on a partial undo.
- **Effort:** M.

#### 5. Entity operations are blanket-disabled
- **Behaviour:** `//paste -e`, `//copy -e` + paste, `//move -e`, `//stack -e`, schematics with entities (`-e`),
  `//butcher`, `//remove`, `//cut -e` fail with "not supported on Folia". Entity *reads* are also unsafe:
  `BukkitWorld#getEntities()` / `getEntities(Region)` iterate **all** entities of the world (`World#getEntities`) from
  the current thread, including entities owned by other regions; later `getState()` → `CraftEntity#getHandle()` throws
  "Accessing entity state off owning region's thread" for those.
- **Root cause:** `BukkitWorld.java` (`createEntity`, `getEntities`), `BukkitEntity.java` (`remove`).
- **Approach:** replace the blanket bans with ownership checks — `createEntity` allowed when
  `isOwnedByCurrentRegion(location)`; `remove` allowed when `isOwnedByCurrentRegion(entity)` (otherwise
  `entity.getScheduler().run(...)` or skip and count); filter `getEntities` to owned entities on Folia.
- **Effort:** S.

#### 6. `//regen` on Folia
- **Behaviour (before):** threw "not supported on Folia".
- **Root cause:** `PaperweightAdapter#regenerate` needs a temporary `ServerLevel`, which Folia can't host.
- **Status (2026-10-15):** implemented on `fork/7.4.x` for `adapter-26.3` (commits "Support //regen without a temporary
  world", "Generate regen chunks in parallel, refuse seeds"): fresh chunks are generated detached from any world with
  the real level's generator and copied back through the command's `EditSession` (undo, masks, region guards apply).
  Chosen over a temporary world via the Folia fork's runtime-world support because the edit runs on a region thread,
  `unloadWorld` isn't available and temporary levels would still fail chunk-thread checks. Limits (region thread waits,
  no seed, features rooted outside the selection, no entities) and retest scenarios: [`regen-on-folia.md`](regen-on-folia.md).
  Live test 2026-10-15: small regen, `-b`, seed refusal, `//undo`/`//redo`, foreign-region refusal and 10 repeated
  regens passed; areas with structure starts crashed (`AsyncStructureSpawnEvent` on the region thread) — fixed by
  running structure starts on the background executor; trees now get a one-chunk feature margin. Retest passed
  (G4 exact block counts across a chunk border, G8 3×3 chunks in about a second with region TPS 20.00, 0 errors).
  Details: [`regen-on-folia.md`](regen-on-folia.md) §7.
- **Effort:** M (done).

### P2 — performance, robustness

#### 7. Large edits freeze the whole region
- **Status (2026-10-16):** solved by the edit engine (#11): a 2M-block `//set` kept every region at ≥ 19.6 TPS,
  no watchdog dumps. Tools/brushes used by clicking still run on the region thread.
- **Behaviour:** an edit runs to completion on the region thread; every player/entity in that region stalls, and
  `FoliaWatchdogThread` logs a thread dump every 5 s. WorldEdit's watchdog ticking (`SpigotWatchdog`/`MojangWatchdog`
  in the adapter) targets the Spigot/vanilla watchdog and does nothing for Folia's region watchdog.
- **Approach:** part of #11 (incremental, per-tick batched application via the region scheduler). Short term: rely on
  `max-blocks-changed` limits and document.
- **Effort:** L (with #11).

#### 8. Block-break effect queue runs on the global thread and never stops
- **Behaviour:** area/recursive pickaxe (`AreaPickaxe`, `RecursivePickaxe`) call `AbstractWorld#queueBlockBreakEffect`,
  which schedules a 1-tick repeating task via `BukkitServerInterface#schedule` → global region scheduler; the task calls
  `World#playEffect`, which reads player locations from the global thread (racy). The task is never cancelled and
  `schedule` returns a fake id `1`.
- **Approach:** on Folia, play the effect immediately in `BukkitWorld` (the caller already owns the block), or schedule it
  with `getRegionScheduler()` at the block; make `schedule` return a real id backed by a map of `ScheduledTask`s.
- **Effort:** S.

#### 9a. Side effects at the region border (found 2026-10-14, fixed on the fork)
- **Behaviour:** see §5.2 — deferred neighbour/shape updates of border blocks crashed the command.
- **Status:** fixed by `FoliaRegionAccess.clipSideEffects` + thread-check safety net; **verified live** in the
  two-player retest (2026-10-15): `//stack 250 east` → "2244 blocks changed" + "5256 skipped", no ERROR, `//undo` exact.
- **Observation:** that `//stack` loaded a contiguous strip of chunks between the two players, and Folia merged the two
  regions into one afterwards (`/tps`: 1 region, 2 players). Large edits can therefore join regions, which is normal
  Folia behaviour but reduces parallelism until the chunks unload.

#### 9. `FoliaExtentListener` cost
- **Behaviour:** the listener does not check `event.getStage()`, so it is installed three times per `EditSession`
  (`BEFORE_CHANGE`, `BEFORE_REORDER`, `BEFORE_HISTORY`); each block does three ownership checks, each creating a Bukkit
  `Location` and re-adapting the world.
- **Approach:** install at `BEFORE_HISTORY` (keeps history accurate) and `BEFORE_CHANGE` (safety net for
  `rawSetBlock`/`smartSetBlock` paths), skip `BEFORE_REORDER`; resolve the Bukkit `World` once; check by chunk with a
  last-chunk cache (`isOwnedByCurrentRegion(world, cx, cz)`).
- **Effort:** S (natural to do together with #1/#2).
- **Status (fork, "Report skipped writes, guard reads outside region"):** done — wraps only `BEFORE_HISTORY` and `BEFORE_CHANGE`, resolves the Bukkit world
  once, caches the last chunk's ownership.

#### 10. Async command callbacks touching player state
- **Behaviour:** `AsyncCommandBuilder` success callbacks run on WorldEdit's executor thread. Most only touch the session
  or send messages (fine), but `//brush heightmap` reads `player.getItemInHand(...)` there. On Folia this may throw or
  read inconsistent inventory state. **(unverified)**
- **Approach:** on Folia, hop to `player.getScheduler().run(...)` for callbacks that touch the player/world.
- **Effort:** S.

### P3 — architecture / nice to have

#### 11. Cross-region execution engine (the real fix for #1–#4, #7)
- **Status (2026-10-16):** implemented on `fork/7.4.x` behind `folia.engine.enabled` (default on) and **verified live**:
  console edits (100/100), edits inside another player's region and across regions (no skipped blocks), a 2M-block
  `//set` with region TPS ≥ 19.6 everywhere and an exact block count, ordering/read-your-writes, concurrent edits,
  kick and hard kill mid-edit. A clean `stop` mid-edit logged an unexpected error — fixed ("Stop running edits
  quietly on shutdown"), retest pending.
  Player and console commands run off the region threads; reads use chunk snapshots, writes are applied on the owning
  regions in batches per tick. This addresses #1 (no clipping inside the engine), #3 (console edits work), #7 (no
  region freeze) and #10 (player calls from worker threads); tools/brushes and command blocks still use the old path.
  Design, limits, deferred parts and test plan: [`folia-execution-engine.md`](folia-execution-engine.md).
- Run Folia edits **off** region threads (WorldEdit executor), behind a Folia `World`/extent implementation that:
  - reads blocks by fetching per-chunk snapshots on the owning region (`getRegionScheduler().run(world, cx, cz, …)` +
    `CompletableFuture`), caching them for the operation;
  - buffers writes per chunk and applies them in bounded per-tick batches on the owning region thread
    (also fixes the freeze in #7);
  - records history only for applied changes and reports progress/completion to the actor via its entity scheduler.
- Never block a region thread waiting for another region (deadlock); the worker thread blocks instead.
- Much of the batching pattern already exists in `ChunkBatchingExtent`/`MultiStageReorder`; side effects (lighting,
  neighbour updates, block-entity NBT) must run on the owning thread inside `PaperweightWorldNativeAccess`.
- **Effort:** XL. Design doc first; keep it in `bukkit/folia/` to minimise upstream conflicts.

#### 12. Smaller observations
- Teleports return `true` immediately (`teleportAsync` result ignored); code that reads the player position right after
  `/jumpto`, `/thru`, `/up` sees the old location. Low impact.
- `onDisable` cannot cancel region/entity scheduler tasks (Folia has no API) — irrelevant since Folia does not support
  `/reload`.
- `sendBiomeUpdates` / `fixLighting` only receive chunks that were actually modified, so they stay region-local.
- CUI (plugin channel), wand selection, `//pos`, `//hpos`, session save timer, schematic load/save I/O — no Folia issue found.

## 4. Recommended order

1. ~~**#1 + #2 + #9 together**~~ (implemented on `fork/7.4.x`, verified live except the skipped-writes message) (S–M): make the Folia extent count/report skipped writes, guard reads with a clean
   message, add the pre-flight selection check, and slim the listener. Biggest UX win, no architecture change.
2. **#5** (S): allow entity create/remove/read inside the owned region.
3. **#4** (M): safe undo/redo.
4. **#3** (S/M): console handling (refuse first, dispatch later).
5. **#8, #10** (S): scheduler/effect clean-ups.
6. **#11 + #7** (XL): cross-region execution engine — only after 1–5 are in and smoke-tested.
7. ~~**#6**~~: `//regen` on Folia — implemented and verified live.

## 5. Live test results (2026-10-14)

Folia 26.3 @ `dedcd62`, `worldedit-bukkit-7.4.6-SNAPSHOT-dist.jar` built from "Add tool-agnostic AI development docs" (no Folia fixes yet);
`v26_3.PaperweightAdapter` loaded without warnings. Commands were dispatched as a real creative player (at
−46 91 −53, view distance 10) on the player's entity scheduler by a small test plugin; block results were counted on
the owning region thread.

| Result | Commands |
| :--- | :--- |
| OK, no console errors, result verified | `//pos1`, `//pos2`, `//set`, `//replace`, `//undo`, `//redo`, `//undo 2`, `//stack 1 up`, `//copy` + `//set air` + `//paste -o` (restored exactly), `//schem save -f` / `load` / `list` (file written) |
| OK, no console errors, result not verified block by block | `//count`, `//size`, `//distr`, `//setbiome`, `//smooth 2`, `//forest oak 20`, `//naturalize`, `/up 2`, `/ascend` (position changed, so async teleport works) |
| OK, better than expected (see #1) | `//set` on x = −30 → 400 at y = 120 (unloaded, beyond view distance): 431/431 blocks set |
| #1 confirmed | `//set` on an isolated far area (3000,100,3000 → 3004,102,3004): nothing changed, no message, no console error |
| #2 confirmed | `//count stone` on the far area: `IllegalStateException` "Thread failed main thread check: Cannot asynchronously load chunks" (`ServerChunkCache.syncLoad` ← `PaperweightAdapter.getBlock` ← `BukkitWorld.getBlock` ← `EditSession.getBlock` ← `BlockMask.test` ← `EditSession.countBlocks`), logged as WARN "Unable to retrieve block via impl adapter"; `//copy` on the same area: same exception, player gets "An unexpected error while handling a WorldEdit command" |
| #3 confirmed | console `/world folia263test`, `/pos1`, `/pos2`, `/set stone` → "Operation completed (0 blocks affected)." |
| Expected per code, awaiting confirmation of chat output | `//butcher -a 30`, `//copy -e` + `//paste -o -e`, `//regen` → should print "This feature of WorldEdit is currently not supported on Folia." (not verifiable from the console: Folia forbids entity queries from the global thread, and the messages only reach the player's chat) |

### 5.1 Retest after the region guards (2026-10-14)

Same server; jar built 21:38 from `fork/7.4.x` (contains `CommandSelectionEvent`, `FoliaRegionAccess`,
`FoliaSelectionListener`). The test harness now captures the player's chat packets (client locale: Hungarian), so the
messages below are what the player saw.

| Result | Scenario |
| :--- | :--- |
| OK, no regression | near-region `//set`, `//replace`, `//undo`, `//redo`, `//count` (500 blocks, correct messages); `//setbiome` (~4100 blocks); `//smooth 1`, `//naturalize` without errors |
| OK, no regression | long connected selection −30,121,−60 → 400,121,−60: 431/431 glass |
| #1 fixed | isolated far `//set` (3000,100,3000 → 3004,102,3004): refused with `selection-not-accessible`, world unchanged (75 air) |
| #1 fixed | far `//copy`: refused with `selection-not-accessible` |
| #2 fixed | far `//count stone` (3000,60,3000 → 3004,70,3004): "Cannot read the world at 3000, 60, 3000: it is outside the Folia region you are in…", no stack trace, 0 ERROR lines in the server log. (`//count` reads the selection itself, so it hits the read guard, not the pre-check — as designed.) |
| #3 improved | console `/world` + `//pos1` `//pos2` `//set`: refused with `selection-not-accessible` instead of "0 blocks affected"; console still can't edit |
| #5/#6 confirmed via chat | `//butcher -a 30`, `//paste -o -e` (after `//copy -e` reported "1 entities affected"), `//regen` → "This feature of WorldEdit is currently not supported on Folia." |
| Untested | `skipped-outside-region` message — needs a second region (another player) next to the edit |

Cosmetic: the new `worldedit.bukkit.folia.*` keys have no Hungarian translation yet (English fallback; translations come
from Crowdin upstream), and some existing Hungarian strings are mixed-language (e.g. "Redid 1 elérhető szerkesztés").

### 5.2 Two-region retest (2026-10-14)

Same jar (21:38). Two players: player A near 0,0 and player B at 2000,0 (`/tps` showed 2 regions).

| Result | Scenario |
| :--- | :--- |
| OK | selection inside the other player's region (1995,100,−5 → 2005,102,5) + `//set`: refused with `selection-not-accessible` |
| OK | non-op player `//pos1`: permission denied |
| OK | `//undo` after a partial `//stack`: undid exactly the written part, the original 30 blocks stayed |
| OK | `skipped-outside-region` message: "5256 block changes were skipped…" after the `//stack` below |
| **Bug, fixed in "Clip neighbour side effects at region border", verified 2026-10-15** | `//pos1 10,100,0`, `//pos2 19,100,2`, `//stack 250 east` → "2244 blocks changed", "5256 block changes were skipped…", then "Please report this error: [See console]": `IllegalStateException` "Cannot asynchronously load chunks" from `ServerChunkCache.syncLoad` ← `Level.getBlockState` ← `v26_3.PaperweightWorldNativeAccess.fireNeighborChanged` ← `notifyNeighbors` ← `WorldNativeAccess.markAndNotifyBlock` ← `applySideEffects` ← `BukkitWorld.applySideEffects` ← `SideEffectExtent` ← `EditSession.close`. The deferred neighbour updates of blocks written at the region border read neighbours in chunks the region doesn't own. |

**Fix:** `BukkitWorld#setBlock` and `#applySideEffects` call `FoliaRegionAccess.clipSideEffects` first: when a
changed block is within 2 blocks of a chunk the region doesn't own, the `NEIGHBORS` (neighbour notifications, shape
updates, physics), `UPDATE` (`onPlace`) and `VALIDATION` side effects are turned off for that block — the block is
changed, its neighbours across the border are not updated. Lighting, network, entity AI and POI updates stay on
(they only touch the block's own chunk or go through Folia's light engine). Safety net for longer shape-update chains:
a Folia thread-check `IllegalStateException` during deferred side effects skips that block's side effects (logged
once as WARN), and during an immediate `setBlock` it stops the edit with
`worldedit.bukkit.folia.thread-check-failed` instead of "Please report this error". Folia itself still logs an ERROR
with a stack trace for every failed check, so a clean log means the clipping caught it first.

**Regression scenario (keep for every Folia change):** two players in separate regions; from the first player
`//pos1 10,100,0`, `//pos2 19,100,2`, `//stack 250 east` toward the second region. Expected: blocks up to the region
border are stacked, "N block changes were skipped…" is shown, no "Please report this error", no ERROR/stack trace in
the server log; blocks at the border have no neighbour updates applied.



- **`//schem load` without a file extension fails.** `//schem load wetest2` and `//schem load wetest2 sponge` fail with
  "Invalid value for <schematic>, acceptable values are schematic filename"; `//schem load wetest2.schem` works.
  `command/argument/SchematicConverter#convert` only accepts a path that exists as typed (`Files.exists`), so the
  extension inference in `SchematicCommands#load` (`getSafeOpenFile` with the format's extensions) is never reached.
  Seen on 7.4.6-SNAPSHOT, independent of Folia. Check upstream issues before fixing; a fix belongs in its own
  upstream-style commit.

- **`//regen -b` reads biomes at the wrong position (Paper path).** `PaperweightAdapter#regenForWorld` (all adapters)
  calls `ChunkAccess#getNoiseBiome(vec.x(), vec.y(), vec.z())` with block coordinates, but the method takes quart
  coordinates (block >> 2), so the biome comes from a clamped/wrong cell (usually the top section). The Folia path
  (`regenerateDetached`) uses `QuartPos.fromBlock`. Verify on Paper before reporting upstream.

## 7. Baseline build

`gradlew.bat build -s --continue` on `version/7.4.x` @ `a642cf0af` (2026-10-14, Windows 11, JDK 25.0.4, cold caches,
39m 46s): **BUILD FAILED, but only in NeoForge.**

- Passed: `:worldedit-core:build` (incl. tests), `:worldedit-bukkit:build` (incl. checkstyle, tests, `shadowJar`),
  all Bukkit adapters including `adapter-26.3:compileJava`, Fabric, Sponge, CLI, verification checks.
  Folia-ready jar: `worldedit-bukkit/build/libs/worldedit-bukkit-7.4.6-SNAPSHOT-dist.jar`.
- Failed: `:worldedit-neoforge:neoFormPatchUserDev` — NeoGradle could not apply NeoForge's userdev patch to
  `net/minecraft/world/level/block/Blocks.java` (hunks 0 and 1, "Patch failure"). This is an upstream NeoForge 26.3 /
  NeoGradle toolchain issue (upstream's 26.3 commit already says NeoForge was untested), unrelated to Bukkit/Folia.
  For fork work use `.\gradlew.bat :worldedit-bukkit:build :worldedit-core:test` until upstream fixes NeoForge.
