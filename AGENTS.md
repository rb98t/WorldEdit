# AGENTS.md — AI-assisted development guide for WorldEdit (rb98t fork)

This is the canonical instruction file for every AI coding tool working in this repository
(Claude Code, Google Antigravity, Codex, Cursor, …). Tool-specific files (`CLAUDE.md`,
`.cursorrules`, `GEMINI.md`, …) must **only** point here; do not duplicate content into them.
Longer material lives in [`docs/ai/`](docs/ai/).

| Document | Purpose |
| :--- | :--- |
| [`docs/ai/upstream-sync.md`](docs/ai/upstream-sync.md) | Pulling EngineHub upstream, fork branch model, supporting a new MC/Paper/Folia version ahead of upstream |
| [`docs/ai/folia-support-status.md`](docs/ai/folia-support-status.md) | Audit of what works / is blocked / is unsafe on Folia 26.3, with a prioritized backlog |
| [`docs/ai/regen-on-folia.md`](docs/ai/regen-on-folia.md) | How `//regen` works on Folia (detached chunk generation), why not a temporary world, limits, retest scenarios |
| [`docs/ai/folia-execution-engine.md`](docs/ai/folia-execution-engine.md) | Folia edit engine: commands off the region threads, chunk snapshots, batched per-tick writes, config, test plan |
| [`docs/ai/upstream-contributions.md`](docs/ai/upstream-contributions.md) | Reference only: the maintainer does not contribute to EngineHub upstream; do not prepare EngineHub PRs |

---

## 1. Repositories and branches

- **This repo** — a **private** GitHub repository (not a GitHub fork), single maintainer.
  - `origin` = `https://github.com/rb98t/worldedit` (private; default branch `fork/7.4.x`)
  - `upstream` = `https://github.com/enginehub/worldedit` (read-only for us; never push there)
  - `version/7.4.x` — **pure mirror** of `upstream/version/7.4.x`. Do not commit fork work here.
  - `fork/7.4.x` — the fork's working branch: upstream + small `[Fork]` commits on top, **kept rebased** onto
    `version/7.4.x` (it is force-pushed with `--force-with-lease` after each sync). Feature branches start from it.
  - See [`docs/ai/upstream-sync.md`](docs/ai/upstream-sync.md) for the full model.
- **Commit identity:** `user.name=rb98t`, `user.email=20648448+rb98t@users.noreply.github.com` (repo-local git
  config). Never commit with a personal e-mail address; check `git config user.email` before the first commit.
- Keep secrets, tokens and personal data out of the repo even though it is private; refer to other checkouts as
  sibling directories (`../Folia`, `../Paper`), not absolute paths.
- Fork commit hashes change on every rebase: in docs, refer to fork commits by their `[Fork]` title, not by hash
  (upstream hashes are stable and fine to cite).
- **Sibling checkouts** — the maintainer's own forks, each with its own `AGENTS.md`; never modify, branch, or commit in
  them from a WorldEdit task:
  - `../Folia` — rb98t's private Folia fork (branch `ver/26.3.x`, MC 26.3). A runnable test server lives in
    `../Folia/run` (`folia.jar`, git-ignored).
  - `../Paper` — rb98t's private Paper fork (`upstream` = PaperMC/Paper, `main` mirror, `fork/main` work branch).
- **Never push** (`git push`, releases) without the user's explicit OK in the current conversation. The regular sync
  (see `upstream-sync.md`) includes pushing once the user has asked for it. No issues or PRs to EngineHub — see
  [`docs/ai/upstream-contributions.md`](docs/ai/upstream-contributions.md).

## 2. Project / module map

| Module | What it is |
| :--- | :--- |
| `worldedit-core` | Platform-independent API and engine: `EditSession`, extents, regions, masks/patterns, commands (`command/`), clipboard & schematic formats, history, sessions, registries (`world/block/BlockTypes.java` etc.), `internal/Constants.java` (DataVersions). Lang strings in `src/main/resources/lang/strings.json`. |
| `worldedit-core-mc` | Mojmap Minecraft implementation shared by the mod platforms (Fabric, NeoForge). Built with Fabric Loom. **Not used by Bukkit.** |
| `worldedit-bukkit` | Bukkit/Paper/Folia plugin. Compiles against the *oldest* supported Paper API (`paperApi` in `gradle/libs.versions.toml`). `plugin.yml` has `folia-supported: true`. |
| `worldedit-bukkit/adapters/adapter-<mc>` | One NMS adapter per supported Minecraft version (paperweight-userdev dev bundles). Loaded at runtime by `BukkitImplLoader`. |
| `worldedit-fabric` | Fabric mod. |
| `worldedit-neoforge` | NeoForge mod. |
| `worldedit-mod` | Merges Fabric + NeoForge jars into one distribution jar. |
| `worldedit-sponge` | Sponge plugin. |
| `worldedit-cli` | Standalone command-line WorldEdit (edits world files offline). |
| `worldedit-libs` | Shaded/relocated third-party libraries per platform (`worldedit-libs/<platform>`), plus `core/ap` annotation processor. |
| `worldedit-core/doctools` | Generates command/permission documentation. |
| `verification` | japicmp API-compatibility checks against the previous release. |
| `build-logic` | Included Gradle build with convention plugins (`buildlogic.*.gradle.kts`): Java/Checkstyle/license via EngineHub *Crankcase*, adapter conventions, platform shading. |
| `config/checkstyle` | Only the suppression file; the checkstyle rules themselves come from Crankcase. |

### Where the Bukkit / Paper / Folia code lives

- Plugin entry point & Folia detection: `worldedit-bukkit/src/main/java/com/sk89q/worldedit/bukkit/WorldEditPlugin.java`
  (`isFolia()`, adapter loading, event/CUI registration, `FoliaExtentListener` registration).
- Platform glue: `BukkitServerInterface` (scheduler, commands, worlds), `BukkitWorld`, `BukkitPlayer`,
  `BukkitEntity`, `BukkitBlockCommandSender`, `BukkitAdapter`, `WorldEditListener`, `CUIChannelListener`.
- Folia-only code: `worldedit-bukkit/src/main/java/com/sk89q/worldedit/bukkit/folia/`.
- Version-specific NMS code: `worldedit-bukkit/adapters/adapter-<mc>/src/main/java/com/sk89q/worldedit/bukkit/adapter/impl/v<mc>/`
  - `PaperweightAdapter` (block/entity/biome access, regen, features, watchdog),
    `PaperweightWorldNativeAccess` (fast block setting + side effects), `PaperweightDataConverters`
    (DataFixer for old schematics), `StaticRefraction` (reflected names, Mojang + obfuscated).
  - Adapter list: `settings.gradle.kts` (`include("worldedit-bukkit:adapters:adapter-…")`); reobf adapters
    (≤ 1.21.11) are listed again in `worldedit-bukkit/build.gradle.kts`.
  - Dev bundle version: `worldedit-bukkit/adapters/adapter-<mc>/build.gradle.kts` (`paperDevBundle(...)`).

## 3. Build, test, checks (Windows)

Always use the wrapper (`gradlew.bat`), never a system Gradle. JDK: Java 25 (`primaryJavaRelease` in
`gradle/libs.versions.toml`); Gradle toolchains (foojay) download it if needed. The first build downloads
Minecraft/Paper dev bundles for every adapter and takes a long time — run it in the background.

```powershell
.\gradlew.bat build                       # everything: compile, tests, checkstyle, license check, shadow jars
.\gradlew.bat :worldedit-bukkit:build     # Bukkit plugin + all adapters only (fastest way to get a Folia jar)
.\gradlew.bat :worldedit-core:test        # core unit tests
.\gradlew.bat :worldedit-bukkit:adapters:adapter-26.3:compileJava   # one adapter
.\gradlew.bat checkstyleMain checkstyleTest
.\gradlew.bat build -s --continue         # show stack traces and keep going after the first failure
```

- Plugin jar for servers: `worldedit-bukkit/build/libs/worldedit-bukkit-<version>-dist.jar` (use the `-dist` jar).
- License headers are enforced by the level-headered plugin (`buildlogic.common.gradle.kts`); see
  `.\gradlew.bat tasks --all` for the check/format task names on the current Crankcase version.
- Known baseline issue (2026-10-14): the full `build` fails in `:worldedit-neoforge:neoFormPatchUserDev` (upstream
  NeoForge 26.3 toolchain); everything else, including Bukkit and all adapters, builds. For Bukkit/Folia work use
  `.\gradlew.bat :worldedit-bukkit:build :worldedit-core:test`.
- CI (`.github/workflows/gradle.yml`) runs `./gradlew build -s` with Temurin 25 on Ubuntu and Windows.

## 4. Code conventions

Follow `CONTRIBUTING.md`; the essentials:

- Every Java source file starts with the GPLv3 header from `HEADER.txt` as a `/* … */` block comment.
  Copy it verbatim from a neighbouring file; do **not** add your own copyright lines.
- 4-space indentation, no tabs, 120-column soft limit, `@Override` everywhere it applies,
  complete Javadoc for public methods (non-empty `@param`/`@return`), no `@author` tags.
- Checkstyle (Crankcase rules + `config/checkstyle/checkstyle-suppression.xml`) and ErrorProne run in the build;
  warnings like unused variables fail it. Use `_` for intentionally unused variables (`var _ = …`, `catch (Exception _)`),
  as the existing code does.
- Match surrounding style: Guava/`checkNotNull`, `LazyReference`, `TranslatableComponent` for user-facing text.
  New user-facing strings go into `worldedit-core/src/main/resources/lang/strings.json`.
- Keep platform code out of `worldedit-core`. Bukkit-only behaviour goes in `worldedit-bukkit`; NMS goes in adapters.
- Line endings: LF (enforced by `.gitattributes`), `.bat` files CRLF.
- Commits: summary < 70 chars. **Fork-specific commits are prefixed `[Fork]`** (add the platform too,
  e.g. `[Fork][Folia] Warn when edits are clipped to the current region`) so they are easy to find
  when merging upstream. Keep them small and single-purpose.

## 5. Folia threading rules (for any code that runs on Bukkit)

Folia has **no main thread**. Chunks are grouped into regions, each ticked on its own thread; global state
(world time, weather, console commands, …) is ticked on the *global region* thread. Code that touches world,
chunk, block or entity state must run on the thread that owns that state, otherwise Folia throws
(`TickThread.ensureTickThread` → "… off owning region's thread", "Cannot asynchronously load chunks").

- Detect Folia only through `WorldEditPlugin.getInstance().isFolia()`; never re-implement detection.
- **Never** use `Bukkit.getScheduler()` / `BukkitRunnable` on Folia (throws `UnsupportedOperationException`).
  Use, depending on what the task touches:
  - block/chunk at a location → `Bukkit.getRegionScheduler().run/execute(plugin, location | world+chunkX+chunkZ, …)`
  - an entity (incl. players) → `entity.getScheduler().run(plugin, task, retiredCallback)` (follows the entity across regions)
  - global/world-agnostic state → `Bukkit.getGlobalRegionScheduler()`
  - I/O and pure computation → `Bukkit.getAsyncScheduler()` or WorldEdit's `WorldEdit.getInstance().getExecutorService()`
- Check ownership before touching state synchronously: `Bukkit.isOwnedByCurrentRegion(location | block | entity | world, chunkX, chunkZ)`.
  `Bukkit.isPrimaryThread()` only means "some tick thread" on Folia, not "the owning thread" — don't use it for ownership.
- Teleports: always `teleportAsync(...)` on Folia (`BukkitPlayer`, `BukkitEntity` already do this); synchronous
  `teleport` across regions fails.
- Do not create/unload worlds, load chunks off-region, or block a region thread waiting for another region
  (deadlock risk). Long-running work must not run on a region thread (the Folia watchdog dumps the thread every 5 s).
- Commands: a player's command runs on that player's region thread; console commands run on the global region
  thread; command blocks run on the block's region thread. WorldEdit executes commands synchronously on that thread.
- Always keep the non-Folia path working (Paper/Spigot): branch on `isFolia()` and leave the original code intact.
- Current Folia limitations and the plan to lift them: [`docs/ai/folia-support-status.md`](docs/ai/folia-support-status.md).

## 6. Testing on a local Folia server

1. `.\gradlew.bat :worldedit-bukkit:build`
2. Copy `worldedit-bukkit\build\libs\worldedit-bukkit-*-dist.jar` to `../Folia/run/plugins/`
   (the `run` folder is git-ignored scratch space; build `folia.jar` there per `../Folia/AGENTS.md` if missing).
   If another session runs that test server, let it swap the jar instead.
3. Start the server (see the Folia AGENTS.md smoke-test script) and check the log for
   `Using com.sk89q.worldedit.bukkit.adapter.impl.v26_3.PaperweightAdapter as the Bukkit adapter` and no stack traces.
4. Exercise the changed feature in-game or from the console; then `stop` the server cleanly.

## 7. Working agreements for agents

- Read this file and the relevant `docs/ai/` page before changing code.
- Prefer small, reviewable commits; never mix upstream-mergeable fixes and fork-only hacks in one commit.
- If a fix is generic (not fork-specific), write it so it could be upstreamed as-is.
- Do not commit build outputs, `run/` directories, server jars or worlds.
- Update `docs/ai/folia-support-status.md` when a Folia gap is closed or a new one is found.
