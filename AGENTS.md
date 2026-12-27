# cordn KMP

cordn (MLS group messaging whose delivery service is an MCP server reached over Nostr, rather than
relays) as a Kotlin Multiplatform library for JVM, Android, iOS, macOS, Linux and the web (Wasm), published as
`com.vitorpamplona.cordn:cordn` on Nostr + Blossom through [Magpie](https://github.com/vitorpamplona/magpie)
(Maven Central up to 1.2.1). It is built on [Quartz](https://github.com/vitorpamplona/quartz)
(events, signers, NIP-44 and `contextvm`, MCP over Nostr) and the RFC 9420 engine
[mls-kmp](https://github.com/vitorpamplona/mls-kmp), and is used by
[Amethyst](https://github.com/vitorpamplona/amethyst), its desktop app and the `amy` CLI.

The code was the `com.vitorpamplona.quartz.cordn` package of Quartz, plus the headless group client
from Amethyst's `commons` (`CordnGroupManager` and friends). It moved here so clients that do not speak
cordn don't carry an MLS engine. Marmot, the other MLS binding, is
[marmot-kmp](https://github.com/vitorpamplona/marmot-kmp); the two never import each other.

The spec and reference implementation are `Cordn-msg/cordn` on GitHub; `cordn/src/commonMain/kotlin/com/vitorpamplona/cordn/README.md`
names the commit this follows and every place the implementation wins over the prose. Interop is
checked against ts-mls through Staircase fixtures (`src/commonTest/resources/tsmls/`) and
`cordn/interop/verify-with-ts-mls.sh`.

## Layout

- `cordn/`: the library module, `cordn/src/<sourceSet>/kotlin/com/vitorpamplona/cordn/…`.
  - `spec00Coordinator/` … `spec03Payloads/`: one package per spec document; `app*/` for the
    application documents (group refs, encrypted media, multi-device); `groups/` for the MLS
    binding (`CordnCredential`, `CordnGroupPolicy`); `sync/` for cursors and ingestion; `tlv/`.
  - `fixture/`: `CordnFixtureCoordinator`, an in-memory coordinator that records who made each call.
  - `client/`: the headless client a front end drives: `CordnGroupManager`, `CordnKeyPackages`,
    `CordnSyncLoop`, `CordnCoordinatorRegistry` (invitations, coverage, the handoff guard),
    `CordnLinks` (the coordinator transport), the store interfaces with in-memory versions,
    `CordnLocalState` (what a backup and a handoff carry), `CordnBackup`, `CordnHandoffState`,
    `CordnTipBlobStore` (the migration blob rules over an app's HTTP).
  - Tests: `commonTest`, `jvmAndroidTest` (JUnit, ts-mls interop), `jvmTest` (`appMultiDevice`
    and the `client/` suites).
  - `cordn/tools/cordn-vector-gen`: Node generator for `coordinator-contracts.json`.
    `cordn/interop/`: the reverse interop check. `cordn/plans/`: design docs.
- `gradle/kmp-purity.gradle.kts`: the `verifyKmpPurity` task, the same file as Quartz's.
- `tools/ci/quartz-args.sh`: points the build at a Quartz checkout while the pinned Quartz release is
  not out yet (CI and the pre-push hook call it). `tools/ci/mls-kmp-args.sh` does the same for
  mls-kmp. Both count a GitHub tag as released; the release gate does not (`verifyDependenciesPublished`
  resolves the pinned versions through Magpie).
- Quartz, mls-kmp, crypto-kmp, negentropy-kmp, libschnorr256k1-kotlin and this library are
  released on Nostr + Blossom: the Magpie settings plugin (`settings.gradle.kts`) serves their
  groups, and `gradle/magpie.lock` pins their release key and files. Commit the lock's changes;
  a lock failure means a key or a release changed, so ask before editing it.

## Rules

- **Protocol and headless client only.** No UI, no Compose UI, no app singletons. Platform storage,
  keystores, the relay pool and UI state belong to the app; the library defines the interfaces
  (`CordnGroupStore`, `CordnBlobCipher`, `CordnCoordinatorLinkFactory`, …).
- **Never depend on marmot-kmp**, and never let Quartz depend on this library. Tests that compare the
  two bindings live in Amethyst, the one place that has both.
- **What stays in Amethyst:** the store implementations that encrypt files at rest with a platform
  keystore, the account wiring (which relays, which signer, the coordinator list), chatroom models,
  UI and the `amy` verbs. Protocol decisions shared by every front end belong here, not there: a
  test, bench or vector that exercises only this library lives here too.
- **What members send inside a group is cordn's, MLS state or not.** The kinds, tags and rules of
  the application messages (`spec02Envelopes/`: `CordnMessageKinds`, `CordnAnnotationIndex`,
  `CordnMessageReferences`, mentions, media tags) live here, as do the transport assembly and
  discovery rules every client applies. The test: if another cordn client (cordn-web, `amy`, a bot)
  would need the code to agree with us, it belongs here, not in an app.
- Persisted formats are API: a store's bytes, a backup file, a TLV. Changing one breaks every device
  that already wrote it.
- `commonMain` and `commonTest` stay free of JVM-only APIs; `verifyKmpPurity` and the metadata
  compiles catch most of it on Linux, CI's `test-apple` job the rest. The web target (`wasmJs`) has
  one thread that can't block: no `runBlocking` or `Dispatchers.IO` there either. Use `kotlin.concurrent.Volatile`
  and Quartz's `PlatformLock`/`ConcurrentMap`.
- JVM target is 21, Quartz's: a library can't target a lower JVM than its dependencies. Releases follow semantic versioning; Amethyst pins a version.
- Compiler warnings are errors in every compilation (tests too); `-PwarningsAsErrors=false` turns that
  off locally while iterating, never in the pre-push hook or CI.
- Commits: conventional commits (`feat:`, `fix:`, …). Never `--no-verify`.

## Verify, don't guess

Don't assert a diagnosis you haven't reproduced. If a claim is checkable in under a minute, check
it before stating it: write the failing case first, watch it fail, then explain.

## Build and test

```bash
./gradlew installGitHook                        # pre-commit (spotless) and pre-push (checks + tests)
./gradlew spotlessApply
./gradlew :cordn:jvmTest                       # also `./gradlew test`
./gradlew :cordn:verifyKmpPurity :cordn:compileCommonMainKotlinMetadata :cordn:compileAppleMainKotlinMetadata
./gradlew :cordn:linuxX64Test                  # the whole suite on Linux Native
./gradlew :cordn:wasmJsNodeTest                # commonTest on Node, for the web target
./gradlew :cordn:iosSimulatorArm64Test         # macOS only
```

Until the Quartz version in `gradle/libs.versions.toml` is released, add
`-PquartzDir=../quartz` (a checkout beside this repo); `-PmlsKmpDir` and `-PcryptoKmpDir` work the
same way. To try a change in Amethyst, build Amethyst with `-PcordnKmpDir=../cordn-kmp`.

## Dependency licensing

Before adding a third-party dependency, read its actual `LICENSE`/`COPYING` file or published
POM, not your memory. This library is MIT and ships inside apps.

- Permissive (MIT, Apache-2.0, BSD, ISC, MPL-2.0, zlib, …): OK.
- LGPL, or GPL/EPL with a linking or Classpath exception: WARN. Acceptable, but say so in your
  summary, and confirm the exception exists in the license text.
- Anything stricter (GPL/AGPL without a linking exception, SSPL, proprietary): STOP. Don't add it;
  surface it and require an explicit call-out in the PR description for a maintainer to decide.

## Kotlin style

- **Log through Quartz's `Log`** (`com.vitorpamplona.quartz.utils.Log`), never `android.util.Log`.
  Interpolated messages use the lambda overload (`Log.d(TAG) { "…$x" }`); in a catch block pass the
  throwable (`Log.w(TAG, "…", e)`).
- **Never write fully-qualified class names inline in function bodies**: import the class (use
  `import … as Alias` for a real collision). Comments, KDoc and string literals are exempt.
- **Never put raw invisible or bidirectional Unicode characters in source files**: write them as
  `\uXXXX` escapes, even in test data. The one exception is U+200D inside a real emoji ZWJ sequence.

## Agent configuration (Claude Code + Codex)

Laid out like Quartz's: this file holds the rules, `.claude/CLAUDE.md` imports it with
`@../AGENTS.md`, skills (`ngit-pr`) live in `.claude/skills/<name>/` with an `.agents/skills/<name>`
symlink, and the shared pre-push checks are in `tools/agent-hooks/` (`agent_config_check.py` runs
in CI too).

## Remotes and pull requests

The repo is on GitHub, `github.com/vitorpamplona/cordn-kmp`, which holds the canonical `main`, and
on nostr as a NIP-34 repository,
`nostr://npub1gcxzte5zlkncx26j68ez60fzkvtkm9e0vrwdcvsjakxf9mu9qewqlfnj5z/relay.ngit.dev/cordn-kmp`:
a push to that remote goes to its GRASP git servers and to GitHub. A PR can go out either way: a
GitHub PR (`gh`), or a nostr proposal (`ngit`, a `pr/…` branch, reviewed on
[gitworkshop.dev](https://gitworkshop.dev/npub1gcxzte5zlkncx26j68ez60fzkvtkm9e0vrwdcvsjakxf9mu9qewqlfnj5z/relay.ngit.dev/cordn-kmp)).
Remote names vary per clone, so identify them by URL. Open a PR only when the human you work for
asks, and before opening, revising or merging one by either path, use the `ngit-pr` skill.

## Releasing

Release Quartz and mls-kmp first if this version needs new ones. Bump `VERSION_NAME` in
`gradle.properties`, then push a `v<version>` tag. `create-release.yml` refuses to publish against
an unreleased Quartz or mls-kmp, runs the Apple tests on macOS, then its `nostr` job runs the
checks, publishes to Nostr + Blossom with Magpie's `publishToNostr` and opens the GitHub release.
Releases are on Nostr + Blossom only. It needs `SIGNING_PRIVATE_KEY`, `SIGNING_PASSWORD` and
`MAGPIE_BUNKER`, a NIP-46 `bunker://` URI for the release key that
`vitorpamplona.com/.well-known/nostr.json` names as `releases`; the signer approves each release,
and a version already on Nostr fails the job.
