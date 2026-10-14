# `//regen` on Folia

Status (2026-10-15): **parked.** The user chose to lift the limitation in Folia (runtime world creation) instead of
working around it in WorldEdit. A WorldEdit-side prototype (option a below) was written and compiles, but is **not
merged and not tested live**; it is kept on the local branch `fork/folia-regen-detached` (commit `d315a9d88`). See also
gap #6 in [`folia-support-status.md`](folia-support-status.md).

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
| (d) Temp level without registering it | Rejected: see §2 — its regions would be scheduled for ticking. |

## 4. Prototype of option (a) — branch `fork/folia-regen-detached`, not merged

- `worldedit-bukkit/.../adapter/BukkitImplAdapter#regenerateDetached` — new default method (unsupported by default).
- `adapter-26.3/.../v26_3/PaperweightDetachedRegen` — keeps a `Map<ChunkPos, DetachedHolder>`; each `DetachedHolder`
  extends `GenerationChunkHolder` and just returns its `ProtoChunk` (the Moonrise-patched getters are overridden).
  For each status `STRUCTURE_STARTS → STRUCTURE_REFERENCES → BIOMES → TERRAIN → FEATURES` it generates every chunk in
  the selection's chunk bounding box expanded by `GENERATION_PYRAMID.getStepTo(FEATURES).getAccumulatedRadiusOf(status)`
  (10 / 2 / 2 / 1 / 0 chunks in 26.3), calling `ChunkStep#apply` with a `StaticCache2D` of the step's direct-dependency
  radius. Structure starts call `ChunkGenerator#createStructures` directly, skipping `ServerLevel#onStructureStartsAvailable`
  so the real level's `StructureCheck` is not touched.
- `PaperweightAdapter#regenerateDetached` copies blocks, block-entity NBT (`getBlockEntityNbtForSaving`) and, with
  `-b`, biomes (`getNoiseBiome` with quart coordinates) into the extent — i.e. the command's normal `EditSession`, so
  history/undo, masks, the Folia region guards and side-effect clipping all apply.
- `BukkitWorld#regenerate` calls `regenerateDetached` on Folia instead of throwing; adapters without it still give
  "not supported on Folia". The Paper path is unchanged.
- `//regen` takes `@Selection`, so `FoliaSelectionListener` already refuses selections the region can't access.

## 5. Limits

- **Runs on the command's region thread**, synchronously (like the rest of WorldEdit on Folia). The region freezes while
  generating; cost grows with the selection's chunk box `n×m`: structure starts for `(n+20)(m+20)` chunks (cheap per
  chunk unless a structure starts there), biomes for `(n+4)(m+4)`, terrain (the expensive part) for `(n+2)(m+2)`,
  features for `n×m`. Expect roughly 0.5–2 s for a 1-chunk selection, more near large structures. Biome/terrain
  sub-tasks may use the background executor; the region thread waits for them.
- **No seed override** (`//regen <seed>`): same as Paper on 26.1+, worldgen can't take another seed.
- **Features crossing chunk borders**: only the selection's chunks get `FEATURES`, so trees/ores whose origin lies in a
  neighbouring chunk are missing near the selection edge (same as the Paper path).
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
3. `//regen 12345` (seed) → "not supported" style error, nothing changed.
4. Selection across a chunk border (e.g. x 10 → 25) → seamless result on both sides.
5. Area with structures/trees (village or forest): `//set air` a 32×32 column, `//regen` → structure pieces/trees
   back inside the selection (expect missing parts of features rooted outside it).
6. `//undo` after each regen → exact previous state.
7. Selection inside another player's region → refused with `selection-not-accessible`, nothing generated.
8. Larger regen (e.g. 3×3 chunks) → note the time and whether the Folia watchdog prints "has not responded" dumps.
9. Server log: no ERROR lines, no "Thread failed main thread check".
