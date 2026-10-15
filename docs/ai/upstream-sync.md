# Upstream sync & new-version support

How this fork (`rb98t/worldedit`) tracks EngineHub upstream and how to support a new
Minecraft / Paper / Folia version before upstream does. Read [`../../AGENTS.md`](../../AGENTS.md) first.

Remotes: `origin` = private repository `rb98t/worldedit` (default branch `fork/7.4.x`), `upstream` = EngineHub.
Commit only with the noreply identity (`20648448+rb98t@users.noreply.github.com`).

## 1. Branch model

```
upstream/version/7.4.x ──●──●──●──●──●                        (EngineHub, read-only)
                                     │ fast-forward
version/7.4.x          ──●──●──●──●──●                        (pure mirror)
                                      \
fork/7.4.x                             [Fork]─[Fork]─[Fork]    (rebased onto the mirror on every sync)
```

- `version/7.4.x` is only ever **fast-forwarded** to `upstream/version/7.4.x`. Never commit on it.
- `fork/7.4.x` = `version/7.4.x` + a linear stack of small `[Fork]` commits. All fork work lands here (directly or via
  short feature branches like `fork/folia-region-warning`, rebased onto `fork/7.4.x` before landing).
- When upstream opens a new line (e.g. `version/7.5.x` or `master` becomes the release line), create
  `fork/7.5.x` from it and rebase / cherry-pick the still-needed `[Fork]` commits onto it (see §3).
- History before 2026-10-15 contains one "Merge upstream version/7.4.x into fork/7.4.x" commit from the earlier
  merge-based routine; the first rebase linearises it away.

### Commit hygiene that keeps rebases cheap

- Prefix every fork-only commit with `[Fork]` plus the platform tag upstream uses
  (`[Fork][Folia] …`, `[Fork][Bukkit] …`). `git log --oneline --grep '^\[Fork\]' version/7.4.x..fork/7.4.x`
  then lists exactly what the fork carries.
- One concern per commit. Do not reformat or reorder upstream code you are not changing.
- Prefer **adding** files/classes (e.g. under `worldedit-bukkit/.../bukkit/folia/`) over editing hot upstream files;
  where an upstream file must change, keep the diff to a few lines that call into fork code.
- Generic bug fixes that upstream would accept: write them upstream-style (no `[Fork]` prefix in the
  code, normal message) and keep them in their own commit so they can be offered upstream and later dropped
  when upstream merges them.
- Docs for AI tools (`AGENTS.md`, `docs/ai/`) are fork-only files; upstream never touches them, so they never conflict.

## 2. Pulling upstream changes (regular sync checklist)

Run this whenever upstream has new commits (`git log --oneline version/7.4.x..upstream/version/7.4.x` is non-empty).
Pushing both branches to `origin` is part of the routine once the user has asked for a sync.

1. **Clean start:** `git status` must be clean, `git config user.email` must be the noreply address. Note the heads
   and keep a safety ref:
   ```powershell
   git rev-parse version/7.4.x fork/7.4.x upstream/version/7.4.x
   git branch -f backup/fork-7.4.x-before-sync fork/7.4.x      # local only, delete after a successful sync
   ```
2. **Fetch and fast-forward the mirror:**
   ```powershell
   git fetch upstream; git fetch origin
   git log --oneline version/7.4.x..upstream/version/7.4.x   # what is new
   git switch version/7.4.x
   git merge --ff-only upstream/version/7.4.x               # must succeed; if not, someone committed on the mirror
   git push origin version/7.4.x
   ```
   `version/7.4.x` must equal `upstream/version/7.4.x` afterwards.
3. **Rebase the fork branch onto the mirror:**
   ```powershell
   git switch fork/7.4.x
   git log --oneline version/7.4.x..fork/7.4.x               # the fork stack that will be replayed
   git rebase version/7.4.x
   ```
   Fork commits whose changes upstream already contains become empty and are dropped by git automatically.
4. **Resolve conflicts commit by commit** (`git status`, fix, `git add <files>`, `git rebase --continue`;
   `git rebase --abort` returns to the starting point). Hot spots, most likely first:
   - `gradle.properties` (`version=` — the fork uses upstream's version as-is, no suffix; take upstream's value),
     `gradle/libs.versions.toml`, `worldedit-bukkit/adapters/adapter-*/build.gradle.kts` (`paperDevBundle`) — take upstream.
   - `worldedit-core/src/main/resources/lang/strings.json` — keep both sides' keys; fork keys are the
     `worldedit.bukkit.folia.*` and `worldedit.error.selection-not-accessible` entries. Validate the JSON afterwards.
   - `PlatformCommandManager` (selection injection, `CommandSelectionEvent`), `BukkitWorld` (Folia guards in
     `getBlock`/`getFullBlock`/`getBiome`/`setBlock`/`applySideEffects`/`regenerate`), `WorldEditPlugin` (listener
     registration), `bukkit/folia/*` — re-apply the fork logic on top of upstream's new code.
   - A new adapter (`adapter-<new>`): check whether Folia-relevant behaviour (side effects, chunk access) changed.
   Each replayed commit should still compile on its own; at least the last one must build (step 5).
5. **Build and test:**
   ```powershell
   .\gradlew.bat :worldedit-bukkit:build :worldedit-core:test :worldedit-bukkit:adapters:adapter-26.3:checkstyleMain
   ```
   (Full `build` currently fails only in NeoForge, see `AGENTS.md`.) The `-dist` jar ends up in
   `worldedit-bukkit/build/libs/`.
6. **Push the rewritten fork branch** — only with a lease, never a plain `--force`:
   ```powershell
   git push --force-with-lease=fork/7.4.x:<old origin/fork/7.4.x hash> origin fork/7.4.x
   ```
   (Use the hash noted in step 1, so the push fails if someone pushed to `origin` in between.)
7. **Side branches** (e.g. the parked `fork/folia-regen-detached`): rebase them onto the new `fork/7.4.x` when they are
   next needed (`git rebase --onto fork/7.4.x <old fork/7.4.x> <side-branch>`); leave unpublished ones local.
8. **Smoke test on Folia:** the session that runs the Folia test server (the Folia repo's harness, see
   `../Folia/AGENTS.md`) swaps in the new `-dist` jar and runs the regression scenarios from
   `folia-support-status.md` §5 (single-player basics, isolated far area, two-region `//stack 250 east`).
   WorldEdit sessions don't start/stop that server themselves.
9. **Drop fork commits upstream made unnecessary:** compare
   `git log --oneline --grep '^\[Fork\]' version/7.4.x..fork/7.4.x` with the new upstream commits / `CHANGELOG.txt`.
   Interactive rebase isn't available to agents; drop a commit with `git rebase --onto <commit>^ <commit> fork/7.4.x`
   (then build and push as in steps 5–6).
10. **Log it** in §6 below, then delete `backup/fork-7.4.x-before-sync`.

### Rebase vs. merge

**Rebase** is the default for `fork/7.4.x` (maintainer's choice, 2026-10-15):
- the repository is private and has a single maintainer, so rewriting `fork/7.4.x` breaks nobody else's checkout;
  agents in other sessions must `git fetch` and reset/rebase their local copies after a sync;
- the fork stays a readable, linear stack of `[Fork]` commits on top of upstream — easy to review, to drop commits
  upstream made redundant, and to move to a new upstream line;
- fork commits are small and labelled, so replaying them is usually conflict-free or touches a few known files.

**Merge** (`git merge --no-ff version/7.4.x`) is still the better tool when:
- upstream jumps a long way with heavy refactors and many fork commits would conflict one by one (resolve once in a
  merge, then linearise later when things are calm), or
- someone else has started building on the pushed `fork/7.4.x` (a rewrite would break their work), or
- the fork stack has grown long and old commits keep conflicting — consider squashing related `[Fork]` commits first.

Never rewrite `version/7.4.x`; never force-push without `--force-with-lease`.

## 3. Moving the fork to a new upstream branch

```powershell
git fetch upstream
git switch -c fork/7.5.x upstream/version/7.5.x
git log --reverse --format=%H --grep '^\[Fork\]' version/7.4.x..fork/7.4.x   # candidate commits
git cherry-pick <hash> ...                                                     # oldest first, skip obsolete ones
```

## 4. Supporting a new Minecraft / Paper / Folia version ahead of upstream

Reference implementation: upstream commit `fbedee788` "Minecraft 26.3 (#3014)" — `git show --stat fbedee788`
shows every file a version bump touches. For the Bukkit/Folia side only:

### 4.1 Core data (needed by every platform)

1. `worldedit-core/src/main/java/com/sk89q/worldedit/internal/Constants.java` — add
   `DATA_VERSION_MC_<ver>` (the new `SharedConstants` data version; read it from the server jar's `version.json`
   or the dev bundle).
2. Registry constants generated by EngineHub's MCUtils tool: `world/block/BlockTypes.java`, `BlockCategories.java`,
   `world/item/ItemTypes.java`, `ItemCategories.java`, `world/entity/EntityTypes.java`, `world/biome/BiomeTypes.java`,
   `BiomeCategories.java`, `world/generation/ConfiguredFeatureType.java`, and the JSON in
   `worldedit-core/src/main/resources/com/sk89q/worldedit/world/registry/` (`blocks.json`, `items.json`).
   Missing constants only matter for code that references them; Bukkit registers the real registries at runtime
   from the server, so an outdated list is not fatal — add entries for new content when needed.
3. If Mojang changed block material properties, update `world/registry/BlockMaterial.java` and its implementations.

### 4.2 Bukkit adapter

1. Copy the newest adapter: `worldedit-bukkit/adapters/adapter-26.3` → `adapter-<new>`;
   rename the package `…impl.v26_3` → `…impl.v<new>` in every file.
2. `adapter-<new>/build.gradle.kts`: set `paperDevBundle("<new>.build.<n>-<channel>")`
   (list: https://artifactory.papermc.io/ui/native/universe/io/papermc/paper/dev-bundle/).
3. `settings.gradle.kts`: add `"<new>"` to the adapter list. (Mojang-mapped adapters since 26.1 need no entry in
   `worldedit-bukkit/build.gradle.kts`; only reobf adapters ≤ 1.21.11 are listed there.)
4. In `PaperweightAdapter` constructor: update the data-version guard to `Constants.DATA_VERSION_MC_<new>` and the
   "force prevent loading on ≤ previous" check; in the *previous* adapter, change its guard so it refuses the new
   version (see how `fbedee788` edited `v26_2/PaperweightAdapter.java`).
5. `.\gradlew.bat :worldedit-bukkit:adapters:adapter-<new>:compileJava` and fix NMS API changes.
   Re-check every name in `StaticRefraction` (reflected fields/methods) — compile success does not prove them.
6. `PaperweightDataConverters`: add new DataFixer types/versions if Mojang added data-fixers that affect
   blocks/entities/items in schematics.
7. `gradle/libs.versions.toml` usually needs no Paper change (the plugin compiles against the oldest supported
   `paperApi`); bump `paperweight` if the new dev bundle requires a newer userdev plugin.

### 4.3 Folia ahead of Paper dev bundles

Folia is a patch set on top of Paper, so the Paper dev bundle for the same MC version is normally binary
compatible for the NMS that WorldEdit uses. The Folia fork (`../Folia`, `gradle.properties` → `mcVersion`,
`paperRef`) may be built from a Paper commit newer/older than the dev bundle WorldEdit pins:

- Pick a dev bundle whose build is as close as possible to Folia's `paperRef`
  (`git -C ../Paper log --oneline -1 <paperRef>` shows the commit; Paper build numbers map to commits on
  the PaperMC downloads page).
- If no Paper dev bundle exists yet, a local one can be produced from Folia (paperweight-patcher's
  `generateDevelopmentBundle` / publish-to-maven-local tasks) and referenced from `mavenLocal()` in the adapter —
  keep that as a `[Fork]` commit and revert it once an official Paper bundle exists.
- Folia-specific NMS differences (e.g. `ServerChunkCache.getChunkFuture` throws, per-region world data) must be
  handled behind `isFolia()` in Bukkit code or in the adapter, never by breaking Paper.

### 4.4 Other platforms

The fork's focus is Bukkit/Folia. When bumping only the Bukkit side you can still keep the whole build green by
leaving Fabric/NeoForge/Sponge on their current versions; if they block the build, build just
`:worldedit-bukkit:build` and note it in the commit message.

## 5. Build & smoke test on local Folia

```powershell
.\gradlew.bat :worldedit-bukkit:build
Copy-Item worldedit-bukkit\build\libs\worldedit-bukkit-*-dist.jar ..\Folia\run\plugins\ -Force
```

Then start `../Folia/run/folia.jar` (build it with `createPaperclipJar` per `../Folia/AGENTS.md`
if it is stale — that repo is a read-only reference for WorldEdit tasks, so only build/run it, don't edit it).

Checklist (console + one player):

- [ ] Log shows `Using com.sk89q.worldedit.bukkit.adapter.impl.v<ver>.PaperweightAdapter as the Bukkit adapter`
      and no `WRONG_VERSION` warning, no stack traces at enable.
- [ ] `/version WorldEdit`, `//wand`, select with wand (CUI if installed), `//set stone` in a small area, `//undo`, `//redo`.
- [ ] `//copy`, `//paste`, `//rotate 90`, `//schem save t`, `//schem load t`, `//paste`.
- [ ] `/jumpto`, `/up 5`, `/thru` (async teleport path).
- [ ] An edit larger than the player's region (see `folia-support-status.md`) — confirm current behaviour.
- [ ] `stop` shuts down cleanly (no hanging WorldEdit tasks).

Remove the WorldEdit jar from `run\plugins` afterwards if the Folia session needs a clean server.

## 6. Sync log

| Date | Upstream `version/7.4.x` | Method | Notes |
| :--- | :--- | :--- | :--- |
| 2026-10-15 | `a642cf0af` → `687fbd50b` (Release 7.4.6, back to 7.4.7-SNAPSHOT; snapshot reading fix for 26.3 #3035; platform dependency bumps incl. Paper dev bundle 26.3.build.190-stable) | merge (old routine) | No conflicts. Mirror pushed. `:worldedit-bukkit:build`, `:worldedit-core:test`, adapter-26.3 checkstyle: OK (1m 43s, incl. new dev bundle). Jar: `worldedit-bukkit-7.4.7-SNAPSHOT-dist.jar`. Folia smoke test: by the Folia session. |
| 2026-10-15 | — (no new upstream commits) | — | Routine switched to rebase + `--force-with-lease`; repository is private again. |
