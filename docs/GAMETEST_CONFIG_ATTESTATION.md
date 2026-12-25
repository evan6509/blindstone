> **Historical report.** See [current launch instructions and validation](PRIVATE_ALPHA_VALIDATION.md) for the guarded GameTests and disposable server runs.

# Disposable GameTest config remediation — Java remains quarantined

This phase is code-only under the default **workspace-write** sandbox, approval
policy **never**, with no escalation or approval bypass. Only Python fixture
and source-contract tests ran. No network request, listener/socket, Java/Javap, Gradle, Minecraft,
GameTest, CI, sudo, second Codex process/subagent, fetch, commit, push, release
or deployment occurred. No Git mutation command was issued. Temporary fixtures
and evidence are under repository `build/guard-tests/`, never `/tmp`.

An earlier phase recorded the preceding report at
`/home/evan/.hermes/cache/scratch/blindstone-unix-boundary-20261109T194433Z/FINAL_REPORT.md`.
Its standalone AF_UNIX evidence is historical; it does not establish Minecraft
acceptance. The prior **25/25** Python fixture result is retained evidence,
not proof of repository scope, race immunity or Gradle integration. This review
remediation supersedes those stronger interpretations of the earlier document.
No earlier product/performance sample, deadline, population or gate was changed.

## Exact source scope for this remediation

* `scripts/gametest_config.py`
* `tests/test_gametest_config.py`
* `tests/test_gametest_boundary.py`
* `docs/GAMETEST_CONFIG_ATTESTATION.md`

No helper was added. Both unconditional quarantines remain byte/mtime-identical:
`gradle/gametest-quarantine.gradle` and `.github/workflows/ci.yml`.
`scripts/gametest_java_boundary.py`, `build.gradle` and
`gradle/gametest-attestation.gradle` were only read. Boundary refusal propagation
was already explicit and is now additionally tested. The adapter and build
wiring from the preceding phase were not modified or executed.

## Installed helper identity and disposable target

The root is derived only from the installed helper's absolute
`<checkout>/scripts/gametest_config.py` location. There is no checkout path pin
and no CLI, environment or cwd repository-root override. The location must be
canonical before `Path` can normalize it; relative, dot, doubled-separator and
wrong helper-location inputs refuse. No `resolve()` follows a helper symlink.
An unmodified legitimate checkout can therefore relocate, including to a GitHub
Actions checkout path, subject to the same marker and permission checks.

The only writable target is that Blindstone checkout's disposable, ignored
`build/gametest/server.properties`, with cwd exactly its containing directory.
The helper requires a standalone Blindstone project-name assignment in
`settings.gradle` (a commented assignment alone does not qualify), the
`blindstone` mod identity and main entrypoint in `src/main/resources/fabric.mod.json`,
and the exact checked-in `.gitignore` including its `build/` rule. Changes to
that ignore file fail closed until reviewed. These are identity checks on trusted
source, not authentication against someone who can modify the helper itself.

Root, ancestor, relative, traversal, noncanonical string and wrong-property
inputs refuse. Every directory component is opened relative to a held parent
fd, starting at `/`, using `O_DIRECTORY | O_NOFOLLOW`. Directory-entry identities
are compared to those opened descriptors; pathname `resolve()`/`stat()` checks
are no longer used as authority around directory-fd operations. Symlink aliases,
symlink config files, nonregular files and hardlinked files refuse.

Fixtures copy unmodified source and project markers under `build/guard-tests`.
In-process fixtures patch the installed `__file__` location and model safe external
ancestor modes by inode; subprocess fixtures supply the same metadata model
through a Python bootstrap. No actual permission is changed. The endpoint's
actual shebang is also tested for wrong-cwd refusal. No fixture root override
exists in production. An unrelated
project with a copied helper refuses when its project name, ignore rule, mod ID
or main entrypoint is wrong. Copying all trusted identity markers is equivalent
to a relocated checkout for these checks: they are not cryptographic repository
authentication and cannot distinguish a hostile source clone. No fixture
prepares or attests the real GameTest directory.

## Enforced policy and supported race model

The checkout root, its `build` and `build/gametest` directories, marker/source
subdirectories, and every opened marker/source/config file must belong to the
**effective UID** and **effective primary GID**. Foreign owner/group, group/other
write, symlinks, nonregular files and regular files with more than one link refuse.
Group/other-writable paths always refuse, regardless of membership or group
passwords; no account database (including `/etc/gshadow`) or NSS is consulted.
The current repo/build/gametest directories are group-writable, so production
must refuse this actual path until a separately authorized permission change.
Permissions are checked, never repaired. The advisory lock serializes cooperating
writers only; malicious same-UID, privileged and mount races remain out of scope.
No real attestation or preparation was attempted.

Every ancestor from the held `/` fd is checked, including ancestors above the
checkout. An effective-user ancestor follows the same UID/GID/mode policy.
System ancestors must have the owner/group pair of `/` or `(0, 0)` and no
group/world write bits. The root pair is the deployment trust anchor, allowing
mapped filesystem-root IDs in a container; that anchor must be trusted by the
deployment environment. A foreign ancestor owner, foreign group or writable
system ancestor refuses. Every descent and subsequent
identity recheck uses held directory fds and refuses symlink components.

Each operation takes a nonblocking exclusive `flock(LOCK_EX | LOCK_NB)` on the
opened **run-directory inode** before reading configuration. This is the per-run
lock; no lock file is created or unlinked. A busy lock or any locking error
refuses. All supported concurrent writers must cooperate with this lock and must
not rename/replace the run tree. The CLI holds it through flushed JSON output.
The child endpoint holds it through its attestation output and unconditional
startup-refusal decision/message. The context API
`locked_attestation_current_directory()` owns that lifetime. Plain `attest()`,
`attest_current_directory()` and `prepare()` return snapshots and release the
lock on return; their returned dictionaries cannot attest a later launch.

`_read()` compares opened-file metadata before/after reading and also compares
the directory entry to that same inode. Its stable fields include device, inode,
UID/GID, mode, link count, size, mtime and ctime. Preparation records the original
entry identity, rereads bytes, and verifies both bytes and identity immediately
before replacement. Identical-byte inode replacement is therefore detected at
that check. The private 0600 temporary fd stays open through rename; its entry
must still identify the prepared inode. After replacement, the destination entry
is compared to that held fd again (using post-rename metadata). Substitution
observed before replacement refuses before replacing the config. The additional
post-replacement check can refuse after replacement has occurred. Cleanup removes
only a temporary entry still naming the helper's inode. A substituted entry is
left alone. Fsync/replace failures before replacement preserve the original; an
error after successful replacement is a refusal, not a promise of rollback.

**Limits:** `flock` is advisory, and the checks plus `os.replace()` are not an
atomic compare-and-swap. The exclusive lock only serializes cooperating writers.
Malicious same-UID writers, privileged writers,
hostile mount changes and privileged changes to host account data remain outside
the supported model. Ancestor ownership/modes are now checked as described above;
this does not make a mutable namespace immune to hostile same-UID replacement.
There is no claim of immunity to every component swap, ABA replacement, in-place
edit or entry swap after the last check. The
regressions prove the specified injection points, not universal race freedom.
No writable-tree layout is accepted as protection against a hostile same UID.

A future launcher must keep the cooperative lock across any real handoff and
address the interval until Minecraft reads the configuration. This phase has
no such handoff: the endpoint cannot execute Java. None of this is a complete
network sandbox, final JVM argv/environment attestation or Minecraft acceptance.

## Data and output contract

The six protected settings retain their exact existing format:

| Property | Required value |
| --- | --- |
| online-mode | false |
| server-ip | 127.0.0.1 |
| server-port | 25467 |
| use-native-transport | false |
| enable-query | false |
| enable-rcon | false |

Unknown records, comments, secret values and physical line endings are retained
as bytes without being printed. A missing final terminator receives a separator
before protected records are appended. Escaped keys/values, Unicode escapes,
continuations, duplicate protected records, CR/LF and form-feed whitespace retain
the prior tested behavior. Malformed Unicode, NULs, unterminated continuations,
duplicate attested protected keys, missing/mismatched values and files/prepared
output exceeding 1 MiB refuse. An unchanged result is not rewritten.

Successful config output contains only `run_directory`, `properties_path`,
`sha256` and the six allowlisted `settings`. Errors contain no untrusted path,
key, value, argument or OS message; CLI refusal is the fixed redacted message
and status **125**. Neither helper reads or writes an EULA. The writer remains
available only for a later separately authorized guarded procedure; no Gradle
caller invokes it and it was used only in fixtures here.

The `sha256` digest omits plaintext but fingerprints the complete
`server.properties` byte stream, including unknown secret values. It is not a
confidentiality mechanism: it may reveal equality or change, or help verify
guesses. Protect captured stdout, stderr and logs with the same care as the
config.

The child checks its actual `Path.cwd()` and propagates attestation refusal by
returning **125**, with no JSON or success/handoff message on validation refusal.
On successful attestation it emits only the allowed JSON and the fixed Java
quarantine message, still exits **125**, and never execs Java or another program.
JVM-shaped arguments are neither interpreted nor printed. The fixture subprocess
runs the unmodified Python endpoint in correct/wrong final directories and under
a busy lock, with safe external ancestor modes modeled by the fixture bootstrap.
A separate subprocess tests the actual shebang for wrong-cwd refusal. This proves
Python child cwd/output behavior only.

## Prior strict TDD (39-test baseline)

The exact test command throughout was:

```sh
python3 -B -m unittest discover -s tests -p 'test_gametest_*.py' -v
```

All logs are under `build/guard-tests/`.

| Stage | Observed result | Log |
| --- | --- | --- |
| New review regressions before implementation | RED: exit 1, 38 methods, 38 assertion failures including subcases | `config-review-red.log` |
| Implementation with private fixture umask | GREEN: exit 0, 38/38, no skips | `config-review-green.log` |
| Added temporary-fsync cleanup regression before its fix | RED: exit 1, 39 methods, 1 failure | `config-review-cleanup-red.log` |
| Minimal cleanup fix, final source | GREEN: exit 0, 39/39, no skips | `config-review-final-green.log` |

An initial implementation attempt also had 5 failures and 7 errors among 38
methods because fixture-created files inherited the host's group-writable umask.
Fixtures now set/restore umask 077. Explicit unsafe-mode/owner tests still refuse;
no security assertion or existing test was removed or weakened. The first rough
RED run was refined to retain the displaced inode with nlink=1, so the final RED
read-entry regression specifically exercises the missing entry check rather
than merely unlink detection.

That baseline coverage includes copied/foreign roots and markers, malformed and
ancestor paths, all target-tree owner/mode cases, busy/error locks, entry swaps
after open and between reread/rename, temporary substitution, cleanup on fsync
failure, lock lifetime through output/refusal, actual final child cwd, explicit
child validation refusal, unknown-byte preservation and both quarantine hashes.
Foreign ownership is deterministically injected through `fstat`; no chown or
privilege change is used. Busy locks use real independent directory descriptors,
including a separate Python child. Only the two focused Python modules ran;
no launch-quarantine Java/Groovy, full-suite, native or network tests ran.

## Portable-root/group-policy strict TDD follow-up (historical)

The verified-group-write acceptance recorded in this section is **superseded**
by the final group-policy follow-up below. That historical exception has been
removed; every group/other write bit now causes refusal.

New focused regressions were written before production changes. The fixture root
repinning/source rewriting was removed so the portability regression exercises
the unmodified installed helper. The same allowed command above produced:

| Stage | Observed result | Log |
| --- | --- | --- |
| New tests, original production helper | RED: exit 1, 48 methods, 11 assertion failures (including subcases), 13 errors | `config-portability-red.log` |
| Small helper change | GREEN: exit 0, 48/48, no skips | `config-portability-green.log` |

Under that historical policy, the RED run exposed rejection of verified group
write and effective UID, acceptance of a foreign GID in metadata checks, and
refusal of an unmodified relocated checkout. Other existing race regressions
stopped early at the old root pin. GREEN exercises those injection points after valid identity checks,
including an additional substitution immediately after replacement. Coverage
retains real independent-fd/child lock contention, identical-byte entry
replacement during preparation, temporary-entry swaps, foreign project markers
and root, unknown/other-account group membership and untrusted ancestors.

The boundary already used `return refuse()` on attestation failure. An additional
regression verifies that the return value propagates, without success JSON or a
handoff message. Success remains exit 125. No Java path was introduced.
In-memory Python syntax checks compile the two helper and two focused test
sources without creating bytecode. No real Gradle task, Java/Groovy test, CI,
Minecraft or network test was run. Temporary account/config data is synthetic;
no unknown real config value is logged.

## Final group-policy strict TDD follow-up

All group-write acceptance has been removed. Every checked path rejects any
group/other write bit, regardless of group membership or passwords. The
checkout/run tree still requires the effective UID and effective primary GID;
the ancestor rules above remain in force. No account database or NSS is
consulted. The final manifest records the repo root, `build` and
`build/gametest` at **0775**, so the actual path **must refuse**. No actual config
preparation/write or attestation, or permission/ownership change, was performed.

The latest recorded focused Python TDD results cover **50 tests**, using the
command above. Logs are under `build/guard-tests/`:

| Stage | Observed result | Log |
| --- | --- | --- |
| Initial regressions before the policy change | RED: exit 1, 50 tests, 31 assertion failures including subtests, 0 errors | `config-group-policy-red.log` |
| Refined regressions before the policy change | RED: exit 1, 50 tests, 53 assertion failures including subtests, 0 errors | `config-group-policy-red-final.log` |
| Final group-policy implementation | GREEN: exit 0, 50/50, no skips, failures or errors | `config-group-policy-green.log` |

The recorded in-memory syntax checks compiled both helpers and both focused
test sources with `python3 -B`, without writing bytecode. These are prior run
results; this documentation-only correction ran no tests or syntax checks.
No actual config/EULA write, real attestation or permission change occurred.
The Gradle/runtime and AF_UNIX scope/architecture limitations remain unchanged;
these Python results establish no Java handoff or Minecraft acceptance.

## Unverified Gradle blocker

The existing `JavaLauncher` Groovy adapter remains **uncompiled**. Its Gradle
interface compatibility, task/provider realization, executable/toolchain
validation and delivery of the Python endpoint have not been observed. There
is no dynamically verified post-preparation hook or Gradle final-cwd handoff.
These remain blockers; the Python child tests do not resolve them.

Historical offline inspection of cached Loom/Gradle bytecode suggests that Loom
assigns cwd inside `exec()` after ordinary task actions, and Gradle selects its
launcher executable before starting the child with the effective directory.
That supports the intended design conditionally; it does not prove that this
adapter is accepted or that it occupies the final process boundary. Earlier
retained inspection files remain `build/guard-tests/launch-bytecode.json` and
`launch-bytecode.txt`. Their interpretation is static evidence, not runtime
configuration attestation. No new Java/Javap/Gradle inspection was run here.

The global JavaExec task-graph quarantine and unconditional CI refusal remain
unchanged. No accepted game-JVM handoff exists. The GameTest-only Authlib redirect
below now exists as source but remains uncompiled/unexecuted. Optional
metadata/update suppression, final argv/environment/guard validation and
JVM-attributed network acceptance remain unimplemented or unverified as recorded
in the prior report. No launch authorization follows from these Python tests.

## GameTest-only Authlib redirect — static evidence

Before implementation, Python stdlib `zipfile`/`struct` inspection independently
reread cached Authlib **10.0.77**, without executing bytecode. Class
`com/mojang/authlib/services/MinecraftServicesDiscoveryService` declares both
`create(Proxy)` and `createOffline(Proxy)` as **public static**, with descriptor:

```text
(Ljava/net/Proxy;)Lcom/mojang/authlib/services/MinecraftServicesDiscoveryService;
```

The cached JAR SHA-256 is
`521672866582633a412c82171d3cfa416ecaccdf05a43baf809c16f9aec07068`.
Cached Minecraft 26.3 `Main.main([Ljava/lang/String;)V` invokes ordinary
`create(Proxy)` via `invokestatic` at offset **412**, before Fabric GameTest's
later suppression of ordinary startup at the `ServerPacksSource.createPackRepository`
call (offset **625**). This confirms static call order only. The inspection
script, class/JAR hashes, method tables and decoded calls are retained in
`build/guard-tests/authlib-offline-redirect/{inspect_cached_classes.py,cached-signatures.json,cached-signatures.log}`.

The initial redirect slice changed only these five source/document paths:

* `src/gametest/java/com/evanchubbuck/blindstone/gametest/mixin/OfflineServicesDiscoveryMixin.java`
* `src/gametest/resources/blindstone-gametest.mixins.json`
* `src/gametest/resources/fabric.mod.json`
* `tests/test_gametest_offline_discovery.py`
* `docs/GAMETEST_CONFIG_ATTESTATION.md`

The test mod now registers a required Mixin configuration. Its redirect pins
the exact `Main.main` method and Authlib owner/method/descriptor above, uses
`require = 1` and `allow = 1` so the target must match exactly once, and passes
the same proxy to `createOffline`. A missing/changed target or an additional
matching invocation is configured to fail Mixin application. No production `src/main`
source or metadata registers this hook. Both JavaExec/CI quarantines remain
unconditional; the Gradle adapter and all earlier caveats remain unresolved.

Initial redirect strict TDD used the same unchanged contract for RED and GREEN:

```sh
python3 -B -m unittest discover -s tests -p 'test_gametest_offline_discovery.py' -v
```

RED: **4 tests, 3 expected assertion failures, exit 1** before implementation.
GREEN: **4/4, exit 0**, no errors or skips. Logs and command/test-hash records
are `red.log`, `red-result.json`, `green.log` and `green-result.json` in that
evidence directory. Assertions parse JSON and individual Java source structures;
they do not compare a whole source file as one string.

The exactly-once follow-up first extended the parsed `@Redirect` contract to
assert both invocation-count bounds. The same Python command observed **RED:
4 tests, 1 expected assertion failure for missing `allow = 1`, exit 1**; adding
only `allow = 1` to the Mixin then produced **GREEN: 4/4, exit 0**, with no
errors or skips. This follow-up changes only the Mixin source, its Python test
and this document; existing build-tree evidence remains unchanged.

Python stdlib `zipfile`/`struct` inspection of cached
`net.fabricmc:sponge-mixin:0.17.4+mixin.0.8.7` confirmed that
`org/spongepowered/asm/mixin/injection/Redirect.class` exposes public abstract
`require()`, `expect()` and `allow()`, each with descriptor `()I`. The JAR SHA-256
is `1f0ae44db7295f8626f33b1dc0ad7f043d8954a8d6847247875fcc5dfcecc934`.
This inspected annotation declarations without executing bytecode.

This is source/harness wiring evidence only. The hook remains **uncompiled and
unexecuted**; compilation, Mixin application, Authlib behavior, runtime acceptance
and traffic/network suppression are **unverified**. No Java/Javap, Gradle,
Minecraft/GameTest, CI, network, sudo or Git publication ran. The actual
`/home/evan/minecraft-mods`, checkout, `build` and `build/gametest` directories
remain **0775**, with group-writable descendants in the run tree; the unchanged
config helper must continue refusing. No run-tree/config/EULA or permission
mutation is authorized by this slice, and EULA consent was not exercised.

## Real-state preservation

The preceding phase recorded startup state in
`build/guard-tests/config-review-baseline.json` and
`config-review-preservation.json`. The historical portability follow-up records
SHA-256, size, owner, group, mode and mtime in
`config-portability-baseline.json`, with the final
comparison in `config-portability-preservation.json` (same evidence directory).
These snapshots include Git metadata and all source files, both quarantines,
all six candidate files, real config/EULA and the
Blindstone config JSON. Reading for integrity does not copy or print unknown
property values. The four authorized docs/scripts/test paths for these code
follow-ups are
`scripts/gametest_config.py`,
`tests/test_gametest_config.py`, `tests/test_gametest_boundary.py` and this
document. The boundary source, build wiring, all other source/config files,
product/performance metrics and Git files retain their startup state, subject to
the final manifest's directory-mtime qualification below.

The independently recorded final manifest,
`build/guard-tests/config-group-policy-preservation-final.json`, reports all
**226 Git files unchanged** (bytes, mode, owner/group and mtime), all **10 protected
files preserved**, no file changes outside the four authorized paths above
(`unexpected_file_changes=[]`), and no permission/ownership changes
(`permission_or_ownership_changes=[]`). The protected files include both
quarantines, all six candidates and the real config/EULA; their hashes and
mtimes remain preserved.

Directory mtimes are a separate result: the `.git` directory mtime was **not
preserved** (`git_root_directory_mtime_preserved=false`). The root and
sandbox-injected `.agents`, `.aws` and `.codex` directory mtimes also varied
between invocations. The cause is unknown, and no restoration was attempted.
The manifest does not establish that all Git metadata, including directories,
stayed identical.

| Unmodified real file | SHA-256 | mtime_ns |
| --- | --- | --- |
| `build/gametest/server.properties` | `29934ff3e3a33e8ea5afb27f91a5ecdeb269acfd602935d140cbc0f9946d87e2` | 1792842823029634020 |
| `build/gametest/eula.txt` | `12c2e22544bce7d14a357c486eac57424d9f555995cf7c2e9469eff61d52d1b4` | 1792842823034633987 |
| `gradle/gametest-quarantine.gradle` | `8283143fd0cc4b5ede06fe2bb785c46dcdaa7771e3dea99eb5ad19ccfd770899` | 1794249760089641525 |
| `.github/workflows/ci.yml` | `ea53186832b5bf1fbad549b27dfad12328c19d1e5b0b48862e428e4248748ac3` | 1794249760124641305 |

The six candidates are `docs/COLD_CACHE_GATE_INVESTIGATION.md`,
`docs/cold-cache-gate-metrics.json`,
`src/gametest/java/com/evanchubbuck/blindstone/VisibilityGameTests.java`,
`src/gametest/java/com/evanchubbuck/blindstone/network/FilteredLightGameTests.java`,
`src/main/java/com/evanchubbuck/blindstone/network/FilteredLight.java`, and
`src/main/java/com/evanchubbuck/blindstone/visibility/VisibilityEvaluator.java`.
All retain their startup bytes and mtimes; prior failed product/CI results
remain failed and unmodified.

Update, 2026-12-24: after this check, `docs/cold-cache-gate-metrics.json` was
condensed to a summary, and links in `docs/COLD_CACHE_GATE_INVESTIGATION.md` were
updated. The unchanged original is in
`docs/evidence/cold-cache-gate-metrics.json.xz`. The statement above describes the
files at the time of the check.

The real EULA remains unchanged. Evan's conditional agreement applies only to
that single disposable file if a future separately authorized guarded run
actually requires it; the consent was not exercised here. No real config/EULA
write, permission change or touch was performed.
