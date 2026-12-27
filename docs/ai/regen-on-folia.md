# `//regen` on Folia

Status (2026-12-27): **implemented on `fork/7.4.x`** (adapters `v26_3` and `v26_4`), commits "Support //regen without a
temporary world", "Generate regen chunks in parallel, refuse seeds", "Fix //regen crash on structure starts", and
"Port detached //regen to the 26.4 adapter".
Live-tested on 26.3 (2026-10-15, §7); 26.4.1 uses full 1×1×1 block biome lookup (`chunk.getBiome(x, y, z)`) and is pending live retest. See also gap #6 in
[`folia-support-status.md`](folia-support-status.md).

## 1. How regen works on Paper (unchanged)

`PaperweightAdapter#regenerate` → `doRegen` creates a **temporary `ServerLevel`** ("worldeditregentempworld") with the
same generator, seed settings and a throw-away level storage in a temp directory, asks its chunk system for every
selection chunk at `ChunkStatus.FEATURES` (`getChunkFutureMainThread` + `mainThreadProcessor.managedBlock`), copies
blocks, block entities and (with `-b`) biomes into the edit's extent, then closes the level and deletes the directory.

## 2. Why that can't work on Folia

- A `ServerLevel` on Folia owns a regioniser and a Moonrise chunk system. As soon as chunks are requested, chunk holders
  are added to the temp level's regioniser, which creates regions that Folia's `TickRegionScheduler` would start
  ticking — a ticking world that the server doesn't know about. Folia also doesn't support creating worlds at runtime
  (`Bukkit#createWorld` is rejected).
- `ServerChunkCache#getChunkFuture` throws `UnsupportedOperationException` on Folia, and `getChunkFutureMainThread`
  → `getChunkFutureInternal` calls `TickThread.ensureTickThread(level, x, z)`, which fails because the current region
  thread belongs to the real level, not the temp one.

## 3. What WorldEdit needs from the platform (input for the Folia work)

For the unchanged Paper path (`doRegen`) to work on Folia, Folia would have to support:

1. **Creating a `ServerLevel` at runtime that is never ticked** — its regioniser must not hand regions to
   `TickRegionScheduler` (or such a "generation-only" level must be a supported concept), and it must not be added to
   the server's level list (WorldEdit removes it from `CraftServer.worlds` afterwards).
2. **Generating chunks of that level from a region thread of another level** — today `getChunkFutureMainThread` →
   `getChunkFutureInternal` calls `TickThread.ensureTickThread(level, x, z)` and fails; `getChunkFuture` throws
   `UnsupportedOperationException`. A blocking or future-based "generate up to status X" for a non-ticking level would do.
3. **Closing the level cleanly** (`getChunkSource().close(false)`) without the global region / chunk-system shutdown
   assuming it was a real, ticked world, and deleting its temp storage directory.
4. Optionally, Bukkit's `createWorld`/`unloadWorld` on Folia in general — WorldEdit only needs 1–3, but a general
   runtime world API would cover them.

## 3a. Options considered

| Option | Verdict |
| :--- | :--- |
| (a) Run the vanilla generation steps on private `ProtoChunk`s, without any new level | **Chosen.** All step tasks are public (`ChunkStep#apply`, `ChunkStatusTasks`), `WorldGenRegion` only needs a `StaticCache2D<GenerationChunkHolder>`, and the real level's generator, `RandomState`, structure state and registries are reused. Nothing touches the real chunk system. |
| (b) Reuse Folia/Moonrise chunk-system generation for detached chunks | Rejected: the chunk system is tied to a level, its regioniser and tickets; there is no API for "generate but don't add". |
| (c) Delete the chunks on disk and let the server regenerate them | Rejected: impossible for loaded chunks, loses undo, not a WorldEdit edit. |
| (d) Temporary level via the Folia fork's runtime-world support (`../Folia/docs/ai/runtime-worlds.md`) | Rejected for now. The fork allows `createWorld` on the global region thread and says a never-registered `ServerLevel` is not scheduled, but WorldEdit runs on the player's region thread, where `getChunkFutureMainThread` on the temporary level still fails `ensureTickThread`, and generation of an unticked level's chunks isn't part of the contract. |
| (e) `createWorld` + `unloadWorld` with a temporary world | Rejected: must run on the global region thread (the edit runs on a region thread), `unloadWorld` isn't implemented yet, a new world blocks the global tick for the spawn search and is written to `dimensions/` on disk. |

## 4. Implementation of option (a)

- `worldedit-bukkit/.../adapter/BukkitImplAdapter#regenerateDetached` — new default method (unsupported by default).
- `adapter-26.3/.../v26_3/PaperweightDetachedRegen` — keeps a `Map<ChunkPos, DetachedHolder>`; each `DetachedHolder`
  extends `GenerationChunkHolder` and just returns its `ProtoChunk` (the Moonrise-patched getters are overridden).
  For each status `STRUCTURE_STARTS → STRUCTURE_REFERENCES → BIOMES → TERRAIN → FEATURES` it generates every chunk in
  the selection's chunk bounding box expanded by `GENERATION_PYRAMID.getStepTo(FEATURES).getAccumulatedRadiusOf(status)`
  (10 / 2 / 2 / 1 / 0 chunks in 26.3), calling `ChunkStep#apply` with a `StaticCache2D` of the step's direct-dependency
  radius. Structure-reference, biome and terrain steps are started for all chunks of a status before any is awaited,
  so the generator's background executor runs them in parallel; features run one chunk at a time (they write into
  neighbours). Structure starts call `ChunkGenerator#createStructures` directly, skipping `ServerLevel#onStructureStartsAvailable`
  so the real level's `StructureCheck` is not touched.
- `PaperweightAdapter#regenerateDetached` copies blocks, block-entity NBT (`getBlockEntityNbtForSaving`) and, with
  `-b`, biomes (`getNoiseBiome` with quart coordinates) into the extent — i.e. the command's normal `EditSession`, so
  history/undo, masks, the Folia region guards and side-effect clipping all apply.
- `BukkitWorld#regenerate` calls `regenerateDetached` on Folia instead of throwing; adapters without it still give
  "not supported on Folia". A seed gives `worldedit.bukkit.folia.regen-seed-unsupported`; API callers also get the
  `FoliaRegionAccess.makeAccessible` check. The Paper path is unchanged.
- `//regen` takes `@Selection`, so `FoliaSelectionListener` already refuses selections the region can't access.

## 5. Limits

- **The command's region thread waits** for the generation (WorldEdit commands are synchronous; writing back later
  would need an asynchronous command flow in core). Terrain/biome work runs in parallel on the background executor,
  but the region still pauses until generation and copying finish. Cost grows with the selection's chunk box `n×m`
  (including the one-chunk feature margin): structure starts for `(n+22)(m+22)` chunks (cheap per chunk unless a
  structure starts there), biomes for `(n+6)(m+6)`, terrain (the expensive part) for `(n+4)(m+4)`, features for
  `(n+2)(m+2)`. Estimate (not measured yet): 0.5–2 s for a 1-chunk selection, more near large structures.
  Generation time is logged at `FINE` by the adapter.
- **No seed override** (`//regen <seed>`): refused with a clear message; same limitation as Paper on 26.1+.
- **Structure starts run off the tick thread** (background executor): Paper fires the async-only
  `AsyncStructureSpawnEvent` while creating them, so plugins listening to it see regen like normal world generation.
- **Unexpected failures** are logged with a stack trace and shown as `worldedit.bukkit.folia.regen-failed`, not
  "Please report this error".
- **No temporary worlds**: nothing is registered or written to disk, so repeated regens can't leak worlds; the
  generated proto-chunks are garbage once the command ends.
- **Features crossing chunk borders**: the selection's chunks *and their direct neighbours* get `FEATURES` (one-chunk
  margin = the features step's block-write radius), so trees and other decorations rooted next to the selection are
  restored. They still won't match the original world exactly: vanilla decorates a chunk while its neighbours are in
  various states and the order differs, and trees use positional randoms, so tree types/positions can differ
  (first test: oak leaves 64→34, oak logs 4→1, 21 new birch leaves — measured before the margin was added).
  Terrain blocks (stone, dirt, ores, gravel, grass) match the original.
- **Not copied**: entities (structure mobs, item frames, …), light (relit by the normal `LIGHTING` side effect),
  heightmaps of the real chunk (updated by block changes), spawn step.
- **Custom/plugin chunk generators** and datapack worldgen are used as configured for the world; plugin generators run on
  the region thread and must be thread-safe (already required by Folia).
- Blending with pre-1.18 chunks uses the real level's chunk storage (`isOldChunkAround`), as vanilla generation does.
- Only `adapter-26.3` implements it. Older adapters would need a port (the API differs between versions).

## 6. Retest scenarios

1. Small regen near the player: `//pos1`/`//pos2` across ~10×10×10 blocks after `//set stone`; `//regen` → original
   terrain back; time it (server log / chat).
2. `//regen -b` after `//setbiome desert` on the same area → blocks and biomes restored (`/locate biome` or F3).
3. `//regen 12345` (seed) → "Regenerating with a different seed is not supported…", nothing changed.
4. Selection across a chunk border (e.g. x 10 → 25) → seamless result on both sides.
5. Area with structures/trees (village or forest): `//set air` a 32×32 column, `//regen` → structure pieces/trees
   back inside the selection (expect missing parts of features rooted outside it).
6. `//undo` after each regen → exact previous state.
7. Selection inside another player's region → refused with `selection-not-accessible`, nothing generated.
8. Larger regen (e.g. 3×3 chunks) → note the time and whether the Folia watchdog prints "has not responded" dumps.
9. Server log: no ERROR lines, no "Thread failed main thread check".
10. Repeated regens (e.g. 10× the same area): `Bukkit.getWorlds()` unchanged (no `worldeditregentempworld`), no
    growing heap after GC, TPS of other regions unaffected.

## 7. Live test results (2026-10-15, jar 18:39 = commits up to "Generate regen chunks in parallel, refuse seeds")

| # | Scenario | Result |
| :--- | :--- | :--- |
| G1 | −40,55,20 → −31,85,29 (3100 blocks): `//set stone`, `//regen` | OK, "Régió újragenerálva." Terrain restored (andesite 326/326, stone 281/281, gravel 13/13, dirt 281→280, grass 96→97); trees differed (oak leaves 64→34, oak logs 4→1, new birch leaves 21, vine 1) → feature margin added since |
| G2 | `//setbiome desert`, `//regen -b` | OK: `execute if biome -35 70 24 minecraft:desert` fails afterwards (biome restored). Note: the biome info command is `/biomeinfo` (one slash); `//biomeinfo` is not a command |
| G3 | `//regen 12345` | OK, seed refused (message reworded for Folia since) |
| G4 | 10,50,100 → 25,80,105 (crosses a chunk border, structure start nearby), `//set stone`, `//regen` | **Bug:** `IllegalStateException: AsyncStructureSpawnEvent may only be triggered asynchronously` from `ChunkGenerator.tryGenerateStructure` ← `createStructures` on the region thread; "Please report this error"; area unchanged, `//undo` exact. **Fixed** in "Fix //regen crash on structure starts" |
| G6 | `//undo` / `//redo` after G1 | OK, exactly 3100 stone again |
| G7 | selection in the other player's region | OK, `selection-not-accessible` |
| G8 | 3×3 chunks −8,40,80 → 39,100,127 | **Same bug as G4** (from `regenerateDetached`); fixed, timing still to measure |
| G10 | same area 10× | OK, 10 × "Régió újragenerálva.", no `worldeditregen*` world in `Bukkit.getWorlds()`, no errors/watchdog messages |

### Retest after the fix

- **G4:** same selection (10,50,100 → 25,80,105), `//set stone`, `//regen` → terrain back on both sides of x = 15/16,
  no "Please report this error", no ERROR/`Thread failed main thread check` in the log; `//undo` → stone again.
- **G8:** `//pos1 -8,40,80`, `//pos2 39,100,127` (3×3 chunks), `//set stone`, then time `//regen` (harness timestamps
  around the command, or enable `FINE` logging for `com.sk89q.worldedit.bukkit.adapter.impl.v26_3.PaperweightAdapter`
  to get "Generated N chunks for regen in X ms"); note `/tps` of the other player's region during the regen and whether
  `FoliaWatchdogThread` prints "has not responded". Then `//undo`.
- **G1 again:** compare tree blocks with the first run (expected closer to the original, not identical).

### Retest results (2026-10-15, jar 19:09 = "Fix //regen crash on structure starts")

| # | Result |
| :--- | :--- |
| G4 | OK: "Régió újragenerálva."; both halves match the original block counts exactly (x 10–15: coal ore 8, diorite 55, dirt 204, glow lichen 1, gravel 76, stone 682, water 90; x 16–25: air 20, coal ore 14, copper ore 5, dirt 30, grass block 2, gravel 12, stone 1735, water 42). |
| G8 | OK: 3×3 chunks (−8,40,80 → 39,100,127) regenerated within the same second as the command; `/tps` lowest/highest region TPS 20.00 afterwards; no watchdog messages. |
| Log | 0 ERROR lines, no thread-check errors. |
| G1 trees | not re-measured yet |

