# Upstream contribution candidates (EngineHub/WorldEdit)

> **Decision (2026-10-15):** the maintainer does not plan to contribute these changes to
> EngineHub/WorldEdit. Keep this list for reference only; do not propose, prepare or open
> EngineHub issues or PRs unless the maintainer explicitly asks. Fork fixes are documented
> in [folia-support-status.md](folia-support-status.md) instead.

Candidates from the fork that could be offered upstream as small PRs. **Nothing has been submitted.** This repository
is private and not a GitHub fork; opening issues or PRs on EngineHub would need the user's explicit OK and a public fork.

## 1. EngineHub's rules (checked 2026-10-15)

From `CONTRIBUTING.md` / `README.md` (identical on `upstream/master` and `upstream/version/7.4.x`):

- GPLv3; contributions become GPLv3. **No CLA** file, CLA bot config or PR template in the repository.
- **Target branch:** bug fixes on the newest `version/*` branch (now `version/7.4.x`), features on `master`.
- Java style: 4-space indent, 120 columns, `@Override`, complete Javadoc on public methods, no `@author`.
  Checkstyle/ErrorProne run in CI (`./gradlew build`), so the PR must pass the full build on Linux + Windows.
- Commit summary < 70 chars; rebase onto the target branch and squash to one or a few commits;
  keep PRs small; **discuss major changes with the team first** (Discord: https://discord.gg/enginehub).
- Upstream commit titles use a platform tag (`[Bukkit] …`, `[CoreMC] …`); drop our `[Fork]` prefix.
- **AI-assisted contributions:** no policy in the repository. Not checked: Discord or the EngineHub website. Recommendation:
  ask on Discord before the first PR and say in the PR description that the change was written with AI assistance and
  tested by a human on a live server.
- Folia support upstream is labelled *experimental* (`CHANGELOG.txt`: "Added experimental Folia support"), so Folia
  fixes are bug fixes for `version/7.4.x`.

## 2. Candidates, in suggested order

| # | Change | Fork commit(s) | Size | Target | Risk | Likely reception |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| A | `//schem load` without extension fails (`SchematicConverter`) | not fixed yet | XS (~15 lines) | `version/7.4.x` | Low | Good. Plain bug fix; check for an existing issue first |
| B | `//regen -b` passes block coords to quart-based `getNoiseBiome` (all adapters) | not fixed yet | XS per adapter | `version/7.4.x` | Low | Good once reproduced on Paper |
| C | `FoliaExtentListener`: wrap only `BEFORE_HISTORY`/`BEFORE_CHANGE`, cache last chunk | part of "Report skipped writes, guard reads outside region" | XS | `version/7.4.x` | Low | Good (perf only, no behaviour change) |
| D | Folia border side-effect clipping + thread-check safety net (crash fix) | "Clip neighbour side effects at region border" | S (~110 lines) | `version/7.4.x` | Low–medium | Good: fixes a reproducible "Please report this error" crash |
| E | Folia read guard (clean error instead of `IllegalStateException`) | part of "Report skipped writes, guard reads outside region" | S | `version/7.4.x` | Low–medium (throws on Folia tick threads reading other regions) | Good, maybe with discussion about API users |
| F | Folia skipped-write reporting | part of "Report skipped writes, guard reads outside region" | S | `version/7.4.x` | Low | Probably good; maintainers may want different wording or a config toggle |
| G | `CommandSelectionEvent` (core API) | "Post an event when a command resolves the selection" | S (~125 lines) | `master` (new API) or together with H | Low (additive) | Uncertain on its own; easier to justify together with H |
| H | Folia selection pre-check (loads the selection outwards from the region, refuses if unreachable) | "Refuse selections the region can't access" (needs G) | M | `master` or `version/7.4.x` after discussion | Medium (loads chunks before the command; behaviour depends on Folia internals) | Needs discussion first |

Not for upstream: `AGENTS.md`, `CLAUDE.md`, `docs/ai/*` (fork tooling); the parked regen prototype
(`fork/folia-regen-detached`), since the plan is to solve that in Folia.

## 3. Per-candidate notes

### A — `//schem load` extension inference
- **Bug:** `//schem load wetest2` / `//schem load wetest2 sponge` → "Invalid value for <schematic>…"; `wetest2.schem` works.
  `command/argument/SchematicConverter#convert` accepts only a path that exists as typed (`Files.exists`), so the
  extension inference in `SchematicCommands#load` (`getSafeOpenFile` with the format's extensions) is never reached.
- **Fix idea:** in the converter, if the exact path doesn't exist, try `name + "." + ext` for
  `ClipboardFormats.getFileExtensionArray()` before failing (or return the unresolved path and let `load` resolve it).
- **Test:** `//schem save t`, then `//schem load t`, `//schem load t sponge`, `//schem load t.schem`, a missing name,
  and a name with path traversal (`../x`) — must still be rejected.

### B — regen biome coordinates
- `PaperweightAdapter#regenForWorld` calls `chunk.getNoiseBiome(vec.x(), vec.y(), vec.z())`; the method takes quart
  coordinates. Fix: `QuartPos.fromBlock(...)` for each axis, in every adapter that has the same code.
- **Test (Paper):** `//setbiome desert` on a plains area, `//regen -b` → plains back, checked with F3 at several heights.
  Reproduce on Paper before filing.

### C, E, F — `FoliaExtentListener` / `BukkitWorld` read guard
- Split "Report skipped writes, guard reads outside region" into three PRs or three commits: C (stage filter + chunk cache), F (count + report skipped writes,
  one lang key), E (`FoliaRegionAccess.checkRead` in `BukkitWorld#getBlock/getFullBlock/getBiome`, one lang key).
- Lang keys go into `strings.json` only (translations come from Crowdin).
- **Test (Folia, from `folia-support-status.md` §5):** isolated far `//set` (message, nothing changed), far `//count`
  (clean error, no stack trace), near-region edits unchanged, two-region `//stack 250 east` (skipped-writes message).

### D — border side effects
- `FoliaRegionAccess.clipSideEffects` + the `IllegalStateException` handling in `BukkitWorld#setBlock`/`applySideEffects`.
  Self-contained; doesn't need G/H.
- **Test:** the two-region regression scenario (`//stack 250 east` towards another player's region): no "Please report
  this error", no ERROR in the log, `//undo` exact.

### G + H — selection event and pre-check
- Offer as a design discussion (Discord or issue) first, with the live-test evidence: connected selections far beyond
  view distance work today because Folia adds adjacent chunks to the region as they load; isolated or foreign-region
  selections fail. The pre-check makes that deterministic before any block changes.
- Alternatives upstream may prefer: a Bukkit-only hook without a core event, or a generic "pre-command region check"
  in `PlatformCommandManager`.

## 4. How to prepare a PR (when the user approves)

1. Branch from `upstream/version/7.4.x` (or `upstream/master` for features), e.g. `upstream-pr/schem-load-extension`.
2. Cherry-pick or re-implement the change **without** fork-only bits (`[Fork]` titles, docs/ai, unrelated fork commits).
3. `.\gradlew.bat build` must pass (CI runs Linux + Windows; the NeoForge failure must be gone upstream or unrelated).
4. Squash to one commit with an upstream-style title (`[Bukkit] Clip neighbour updates at Folia region borders`).
5. Only if the user explicitly asks: they publish the branch from a public fork and open the PR (with the
   AI-assistance note); commits must use the noreply identity. Otherwise agents at most prepare the branch locally.
