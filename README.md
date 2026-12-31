# Blindstone

Blindstone is a server-side Fabric **private alpha** that conceals undiscovered Overworld blocks, air pockets, light sources, block entities and non-player entities separately for each viewer. It also hides configured ore targets in the Overworld and Nether. Ordinary clients can join without installing Blindstone. The server keeps its real world; concealed underground data is replaced only in outgoing views.

Normal startup enables filtering after required hooks and configuration validate. `-Dblindstone.development=true` is reserved for isolated automated tests and deliberately denies player admission. Ordinary offline admission and lifecycle now have a real handshake/configuration regression against the installed production JAR. Graphical gameplay, authenticated/proxy admission, adversarial-client acceptance, and representative SMP capacity remain unverified. See [local validation and remaining release checks](docs/PRIVATE_ALPHA_VALIDATION.md) and [mining, travel and tick measurements](docs/PERFORMANCE_FOLLOWUP.md).

## Install

1. Use a dedicated **Minecraft 26.3** server with **Java 25**, **Fabric Loader 0.19.5**, and **Fabric API 0.163.0+26.3**.
2. No [GitHub Release](https://github.com/evan6509/blindstone/releases) is currently published; Minecraft 26.3 support is unreleased development-branch support. [Build locally](#build-and-test) to produce `build/libs/blindstone-0.1.0-alpha.1+mc26.3.jar`, or download the `blindstone` artifact from a successful [Actions run](https://github.com/evan6509/blindstone/actions/workflows/ci.yml) if available (retained for 14 days). Extract the artifact and put only its installable `blindstone-<version>+mc26.3.jar` and the pinned Fabric API JAR in the server's `mods` directory.
3. Start the server normally, without the development JVM flag. The first start creates `config/blindstone.json`.
4. Check `/blindstone status` and `/blindstone verify`. Operators do not receive a viewing bypass.

Use a separate test server or a copy of your world for the alpha's gameplay acceptance checks. Install it server-side only. The exact version pins are intentional; other game versions and optimization stacks require separate compatibility tests.

## Current behavior

- Defaults conceal Overworld interiors up to Y<320, using stone at Y≥0 and deepslate below zero. Below Y=64, every undiscovered cell remains concealed. Above it, a cached geological surface boundary keeps mountain exteriors real while concealing buried rooms, storage, air and ores.
- The public boundary closes narrow shafts and bounded enclosed broad openings without flooding through connected caves. Wooden structures, vegetation, glass and water do not raise the geological boundary. Large openings and unusual terrain require further coverage; see [implementation limits](docs/IMPLEMENTATION.md).
- Sight that reveals protected room geometry starts when accepted eyes are inside protected terrain. Exterior eyes can discover ore targets through separate ore-only sight checks. Shape-aware sight uses the accepted server position and constrained third-person offsets. Knowledge remains per block and per viewer; surface eyes cannot authorize rooms through a shaft. Undiscovered water below Y=64 can appear solid from the surface.
- Opening a wall prioritizes newly visible, opaque, non-emitting ores. The server checks each viewer’s sight again before sending a block update. Other reveals use the ordinary discovery queue.
- A small body and accepted-movement envelope reveals nearby cells immediately. This explicit safety exception can disclose cells just across a wall; it stays fixed under load.
- Full chunks, later updates, bundles and direct vanilla sends are filtered. Distant concealed block edits omit their coordinates. Near interaction range the server can send a replacement to correct client predictions. Section palettes, counts, block entities and heightmaps describe the filtered representation.
- Filtered lighting is reconstructed incrementally and published with matching chunk views. Visible torches illuminate revealed air; concealed sources cannot supply protected light. Safe upper-world light is preserved using a documented attenuation bound.
- Non-player tracking and packet field adapters withhold concealed entities and references. Player entities and ordinary audible activity remain available.
- Work, queues, masks, light jobs and light caches are bounded. Unsafe or unsupported delivery disconnects the affected viewer instead of reverting to real hidden data.
- Unchanged accepted body/vehicle paths reuse bounded safety results. Surface eyes can discover visible targeted ores but cannot authorize interior geometry; they skip room-geometry sight, and skip ore sight when no ore targets are nearby. Stationary completed sight jobs remain cached. Fully concealed sections use a uniform palette without scanning all 4096 blocks.

[Configuration and commands](docs/CONFIGURATION.md), [packet coverage](docs/PACKET_COVERAGE.md), and [implementation details](docs/IMPLEMENTATION.md) describe the current policies and limits. The [specification](docs/Blindstone-Spec.md) defines the current anti-base policy; acceptance limits remain explicit. See [current measurements](docs/PERFORMANCE_FOLLOWUP.md) and [historical benchmarks](docs/PERFORMANCE.md).

## Build and test

| Component | Pin |
| --- | --- |
| Minecraft | 26.3, unobfuscated names |
| Java | 25 |
| Fabric Loader | 0.19.5 |
| Fabric API | 0.163.0+26.3 |
| Fabric Loom | 1.17.14 |
| Gradle | 9.6.1, wrapper distribution SHA-256 verified |

Build with a Java 25 JDK on `JAVA_HOME` and `PATH`. The guarded integration tests also need Linux x86-64, Python 3, a C compiler, `strace` with seccomp support, a private home directory and a free loopback port 25467.

```sh
./gradlew --no-daemon --max-workers=2 build
python3 -B -m unittest discover -s tests
python3 scripts/verify_jar.py
python3 scripts/run_isolated_tests.py --compare-jar
```

The installable JAR is `build/libs/blindstone-0.1.0-alpha.1+mc26.3.jar`. The integration runner copies the source to a temporary private directory, runs GameTests there, checks the XML and compares the installable JAR byte for byte. Evidence goes under `build/isolated/`. Add `--offline` when the Gradle dependencies are already cached. The launcher blocks `runSmoke` and other unverified JavaExec tasks.

The [disposable admission tests](docs/PRIVATE_ALPHA_VALIDATION.md) exercise a separately installed JAR with ordinary headless TCP clients. They require explicit Minecraft EULA acceptance for those test servers. Automatic pushes skip these checks. A manual workflow can enable them with `admission_eula=true`.

To reproduce the lexical packet inventory:

```sh
./gradlew --no-daemon genSources
python3 scripts/inventory_packets.py
```

## Limits

Previously downloaded terrain cannot be erased from a modified client. Player ESP, normal sounds, surface clues, public terrain/biomes, and information shared by other players remain discovery routes. Blindstone provides no seed secrecy, world-generation changes, claims, or anti-cheat.

Mountain/base concealment covers the Overworld; native ore filtering also covers the Nether. The End is unprotected. Sampled sight can cause delayed reveals around small openings; supported movement remains bounded. Post-effect identifiers, resource-pack controls and audited server UI metadata have explicit policies. Protected-PLAY cookies, show-dialog schemas and arbitrary mod payloads remain unsupported. Non-transport PLAY packets sent off-thread disconnect even outside the Overworld. Direct Netty writes and replacement send paths need explicit compatibility work. See the [integration audit](docs/COMPATIBILITY.md). Automated admission does not prove graphical playability, profiler resistance, or SMP performance.

## Build and release automation

Development commits belong on `codex/development`; `main` requires explicit integration approval. One workflow is configured to validate development pushes, pull requests to `main` or `codex/development`, and manual runs. It builds the production JAR, runs release-helper tests and all GameTests, verifies packaging, and records measured in-process workloads. Ordinary admission checks require the manual EULA input. The workflow retains verified downloads as the `blindstone` Actions artifact for 14 days and test evidence as `test-reports` for 7 days; availability depends on a run uploading them. These validation events never publish releases.

No release assets are currently published. The configured release path publishes a GitHub Release only after successful validation of a **push to `main`**, including a merged PR. The workflow checks out the exact triggering SHA and holds a single release queue lock through version selection, build, verification, and publication. Pending releases are retained using GitHub's `queue: max` (up to 100 waiting runs).

The first release uses `mod_version` from `gradle.properties`, currently `0.1.0-alpha.1`. Subsequent releases advance the highest reserved version: `0.1.0-alpha.2`, `0.1.0-alpha.3`, and so on. Tags and all releases, including drafts and prereleases across every API page, reserve numbers. The supported scheme is `MAJOR.MINOR.PATCH`, optionally followed by `-alpha.N`, `-beta.N`, or `-rc.N`. Prerelease counters advance within their channel; stable releases advance the patch. Raising the checked-in baseline above all history starts that new version/channel. Old source versions never reset history.

Combined CI releases include four files. Local Fabric-only packaging omits the plugin.

- `blindstone-<version>+mc26.3.jar`: the platform-independent server mod for Java 25, with matching Fabric/manifest versions and the triggering commit in its manifest.
- `blindstone-server.jar` goes in `plugins/` on Java 25 Spigot, Paper, Purpur or Folia for Minecraft 26.2 or 26.3. This [standalone plugin](server-plugin/README.md) filters nearby non-player entities in Overworld-type worlds only. **Terrain and ores are fully exposed.**
- `CHANGELOG.md`: changes since the previous lower-version published ancestor (or full history for the first release), commit/comparison links, installation requirements, and exact source SHA.
- `SHA256SUMS`: SHA-256 checksums for all included JARs and the changelog.

Fabric Loader and Fabric API remain separate installation requirements. Source/intermediate JARs, test code, server worlds, and credentials are excluded. Alpha/beta/rc releases are marked **Prerelease** and never marked Latest. A stable release can become Latest only when its SHA is still the head of `main` and no higher version is already published. Use the releases listing to find alpha downloads; GitHub's Latest link excludes prereleases.

Publication creates a tag once at the triggering SHA and stages a **draft** release. It uploads the verified assets, downloads them again, checks byte equality, checksums, JAR contents, embedded versions/SHA and notes, and only then publishes. A failed verification leaves the draft unpublished. Retry the failed Actions run to resume a draft or orphan tag for that exact commit. An already published release is downloaded and verified without replacing its assets; tags are never moved. API/authentication failures stop the run clearly.

No custom signing keys or repository secrets are needed. Enable GitHub Actions and allow the workflow's `GITHUB_TOKEN` to receive `contents: write` for version selection (draft visibility) and publication. All other jobs default to `contents: read`; PR validation uses no release secrets. Repository rules must permit that token to create `v*` tags and GitHub Releases. Private-repository downloads require repository access. Redistribution rights remain reserved pending a license decision.

Run the admission commands only if you explicitly accept the Minecraft EULA for disposable test servers. To select a local version without publishing, set `BLINDSTONE_VERSION` and `GITHUB_SHA` for **all** build/verification commands, for example:

```sh
export BLINDSTONE_VERSION=0.1.0-alpha.2
export GITHUB_SHA="$(git rev-parse HEAD)"
export GITHUB_REPOSITORY=evan6509/blindstone
./gradlew --no-daemon clean build prepareAdmission
python3 scripts/run_isolated_tests.py --compare-jar
./gradlew -p server-plugin --no-daemon --max-workers=1 clean build
export INCLUDE_SERVER_PLUGIN=true
python3 scripts/verify_jar.py
python3 scripts/test_admission.py --accept-eula
python3 scripts/test_admission.py --accept-eula --development-denial
python3 scripts/release_assets.py package
python3 scripts/release_assets.py verify build/release
```

`BLINDSTONE_VERSION` overrides only the build version; it does not edit source metadata. Packaging requires an empty output directory (`clean` removes it). Running validation locally does not create remote tags, drafts, or releases.

See [release automation validation](docs/RELEASE_VALIDATION.md) for local evidence, event gates, and the distinction from an actual GitHub Actions release.
