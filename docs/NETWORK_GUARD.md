> **Historical report.** See [current launch instructions and validation](PRIVATE_ALPHA_VALIDATION.md) for the guarded GameTests and disposable server runs.

# Network guard preparation — launch blocked

**Latest code-only phase, 2026-11-09:** a Python configuration writer and
attestor now have fixture coverage, including actual child-cwd checks. A
quarantined `JavaLauncher` adapter targets a configuration-attestation
endpoint that always exits 125 without starting Java. Cached Loom/Gradle
classfiles were inspected offline with Python; the adapter has **not** been
compiled or exercised by Gradle. The real server properties and false EULA,
both unconditional launch quarantines, and all six candidate files remain
unchanged. No complete launch attestation or Authlib offline-provider change
is accepted. See [configuration phase evidence](GAMETEST_CONFIG_ATTESTATION.md).
All earlier failures and reports below remain historical evidence.

**Latest check, 2026-11-09, AF_UNIX follow-up:** a per-process seccomp filter
blocks the JVM's two nscd socket creations before any AF_UNIX connect. The
standalone Java 25 exchange to **127.0.0.1:25467** and the unchanged strict
trace checker pass. This proves the narrow AF_UNIX repair, not a complete
kernel network sandbox or accepted Minecraft launcher. The read-only
configuration preflight fails all four required settings. Configuration and
EULA edits are prohibited in this run, so both launch quarantines remain
unchanged. No Minecraft, CI, commit or push occurred. Details are below.

**Previous check, 2026-11-09, after resolver synthesis:** native tests and 66
retained syscall checks pass, including socket-free IPv4/IPv6 conversion and
an exact-endpoint exchange. The standalone Java 25 probe still makes two
JVM-attributed `AF_UNIX` connects to `/var/run/nscd/socket` without a guard
denial. The resolver change does not establish Java confinement. Minecraft
and CI remain quarantined; no Minecraft test, commit, push or release occurred.
The latest follow-up is below; earlier evidence remains preserved as history.

This working-tree change does **not** authorize or enable Minecraft. The required
allowed TCP exchange cannot run in this invocation: creating the Python listener
with `socket(AF_INET, SOCK_STREAM, 0)` raises
`PermissionError: [Errno 1] Operation not permitted`. The standalone C exchange
probe also encountered `socket: Operation not permitted` before any connect.
This is an unresolved guard acceptance blocker, not a passing test or a skip.

Startup permissions were **workspace-write**, approval policy **never**, with
restricted network access. Startup listed the checkout and `/tmp` as writable
roots; the user's narrower temporary-file rule was followed: all new temporary
files and evidence are inside this checkout's `build/`. No escalation, approval
bypass, second Codex process, public request, or ptrace was attempted.

## Files and behavior

* `scripts/network_guard.c`: Linux/glibc preload interposer. Its mandatory scope
  is one numeric `127.0.0.1` or `::1` address and one port, configured with
  `BLINDSTONE_GUARD_ADDRESS`, `BLINDSTONE_GUARD_PORT`, and an absolute regular-file
  `BLINDSTONE_GUARD_LOG`. Missing/invalid scope or unavailable logging exits 125.
  Connect/bind check the exact tuple and TCP socket type before delegating.
  Other loopback addresses, ports, IPv4-mapped IPv6 and other families fail.
  Datagram/ancillary send entry points are denied. Name, reverse, asynchronous,
  reentrant and raw resolver calls are denied; `getaddrinfo` permits only numeric
  conversion of the exact allowed tuple, forcing numeric host/service flags.
  Denials include operation and PID and fail closed if logging fails.
* `tests/network_probe.c`, `tests/network_witness.c`, and
  `tests/test_network_guard.py`: standalone native probes and regression tests.
  A second preload interposer records delegation and prevents public requests
  even during RED. Denied probes use FD -1 and documentation-only destinations
  `192.0.2.1`, `2001:db8::1`, and `blindstone.invalid`. These exercise the guard's
  decision before libc, without opening a network socket. Rejection tests use
  the fixed allowed scope `127.0.0.1:25467` and private directories under
  `build/guard-tests/`. The allowed exchange chooses an ephemeral listener port
  on numeric `127.0.0.1` before configuring the child guard; that test is blocked
  here at listener socket creation.
* `gradle/gametest-quarantine.gradle`, applied by `build.gradle`: unconditional
  task-graph refusal if **any declared JavaExec** is scheduled. This covers Loom
  runs, renamed/new GameTest tasks, smoke and admission utilities. There is no
  environment/property opt-out. Refusal occurs before graph actions; it makes
  no claim to attest a later configuration. Compile/JAR graphs are permitted.
* `.github/workflows/ci.yml`: removes the direct GameTest/admission invocations
  and adds an unconditional failing shell step before Gradle. CI validation
  deliberately stays unsuccessful, keeping its dependent release job blocked.
  The existing artifact-upload-on-failure behavior remains available.
* `tests/test_launch_quarantine.py`: executes the refusal shell, checks its Bash
  syntax, and evaluates the Groovy graph callback with fake task types using
  cached Java 25/Groovy. This tests callback logic without running Gradle or any
  JavaExec. Real Gradle integration is not claimed. The Groovy-only check skips
  on machines without those cached tools; it ran and passed in this invocation.
* This document records scope, results and the remaining launch barrier.

These are the only nine guard-related files added/edited. The six inherited
modified files, acceptance populations, thresholds and product candidate were
preserved byte-for-byte. The startup EULA bytes were also preserved:
`build/gametest/eula.txt` remains `eula=false`.

## TDD and local evidence

Evidence is local, ignored build output under `build/guard-checks/`.

1. `red-native.log`: two focused tests failed as expected before the guard
   existed. Numeric connect returned the witness's `result=-1 errno=113`
   instead of the required `result=-1 errno=1`; four resolver probes returned
   `blocked=0` instead of `blocked=1`. The witness prevented real DNS/connects.
2. `red-dns-alternates.log`: thirteen alternate resolver cases failed before
   adding their guard wrappers. All stopped in the witness, with no lookup.
3. `red-launch.log`: both launch-interlock tests failed before implementation
   (unguarded CI path and missing task-graph interlock).
4. `green-denials.log`: all six native rejection/configuration test methods
   passed, including the seventeen resolver variants. Each denied operation
   logs `DENY` and leaves the next-libc witness empty.
5. `green-launch.log`: both launch-refusal tests passed. The interpreter used
   cached Temurin 25 and Gradle 9.6.1's Groovy library, not the Gradle launcher.
6. `probe-outputs.log`: direct GREEN outputs:

   ```text
   connect: exit=0 stdout=result=-1 errno=1 next-libc=empty
   READY guard pid=19
   DENY connect pid=19
   dns: exit=0 stdout=blocked=1 next-libc=empty
   READY guard pid=20
   DENY getaddrinfo pid=20
   ```

7. `final-guard-tests.log`: nine guard/interlock tests, eight passing and one
   error at allowed-listener creation (`EPERM`). The overall suite fails;
   there is no complete guard GREEN or fresh GameTest acceptance claim.

All three C files compile with `cc -Wall -Wextra -Werror -O2`; the preload
libraries additionally use `-shared -fPIC -ldl`, and the probe uses `-lresolv`.
PyYAML parsing and checks of the unconditional refusal/release dependency pass.
Bash syntax/refusal checks, Python syntax checks, and `git diff --check` pass.
No Gradle task, `compileJava`, full build, GameTest or admission harness was run.

## Inspected configuration and remaining procedure

The checked-in Loom run declares `build/gametest`, Java 25, the Fabric GameTest
flag, and the development admission-denial flag. Cached Loom bytecode confirms
`RunGameTask` extends `AbstractRunTask`, which extends `JavaExec` and overrides
`exec()`. A `doFirst` assertion would not attest the final launch state.

The inherited actual `build/gametest/server.properties` has `online-mode=true`,
an empty `server-ip`, and `use-native-transport=true`. It is unsuitable for the
required isolation and was left unchanged. Static inspection of cached authlib
9.0.75 finds a services public-key fetcher and the
`minecraft.api.{session,services,profiles}.host` overrides; the parser requires
all three host overrides together. Bytecode inspection is retained in
`authlib-static.txt`. Offline login alone would not prove background metadata
fetches are disabled. No host override, update-disabling property, or offline
provider has been enabled or certified by this change.

Before any future authorized JVM, the full procedure still requires:

1. Pass the real allowed exchange first, with exactly one chosen numeric
   loopback address/port and explicit test directories. Complete the pinned
   dependency/update-fetch review; ambiguous scope must refuse launch.
2. Inject the compiled preload guard into **every** GameTest JavaExec before
   mod initialization. Disable optional metadata fetches, select offline auth
   and providers, and disable native transports that can bypass libc hooks.
3. Implement and test an attestor at the actual process boundary, after Gradle
   actions. Resolve the real cwd to this project's `build/gametest`, attest the
   exact configuration file and all required values/argv/environment, and
   refuse any mismatch. Keep `build/gametest/eula.txt` false. Neither that
   attestor nor an enabled launch wrapper is supplied here.
4. Only in a separately approved run, launch one Minecraft process at a time
   and record exact argv, cwd, exit, complete logs and denials. Attribute network
   syscalls to the Minecraft JVM rather than Gradle. A trace parser must join
   unfinished/resumed records by TID, reject ambiguous/incomplete records, and
   require zero non-loopback IP calls and no unexplained denials. No trace
   parser or JVM/ptrace evidence is supplied here. A preload guard plus strace
   is not a kernel namespace and does not cover arbitrary direct syscalls.

There is no new privilege authorization in this invocation. No Minecraft JVM,
EULA change, Git metadata publication, commit, fetch, push, PR, tag, release or
Minecraft launch occurred. The prior supplied Actions failure
`40120542744` remains a failure on older pushed source: eight-viewer event times
50,743,412 and 51,223,667 ns against `<50,000,000 ns`. It was not re-queried or
reclassified. Earlier six-run candidate evidence remains historical evidence.

## Authorized confinement follow-up — 2026-11-09

This invocation used the already authorized `gpt-6.1-sol` / `xhigh` process,
without subagents, another Codex process, additional elevation, or gate changes.
Host was `evan-desktop`, user `evan`, checkout
`/home/evan/minecraft-mods/blindstone-github`. Branch/HEAD remain
`codex/development` / `83b24a181e19acbf30788895473f446de66ec118`.

Evidence is retained outside cleanable build outputs at
`/home/evan/.hermes/cache/scratch/blindstone-guard-authorized-20261109T185515Z/`.
It includes startup hashes/diff, exact command/result JSON, stdout/stderr,
retained probe binaries, guard/witness logs, launch metadata, static bytecode
inspection, complete raw strace, independent trace analysis, and a command
ledger in `FINAL_REPORT.md`. `build/authorized-guard-evidence.txt` points there.
All new temporary files used the repository build directory or this scratch
directory. No clean ran.

### Native acceptance and JVM trace failure

The unchanged seven native guard tests pass, including the formerly blocked
allowed TCP exchange. All three C sources compile with
`cc -Wall -Wextra -Werror -O2`; the guard/witness additionally use
`-shared -fPIC -ldl`, and the native probe uses `-lresolv`.

Five additional retained native probes use the exact scope
**`127.0.0.1:25467`**. The allowed exchange sends `ping` and receives `pong`
through a local listener; its next-libc witness records exactly one `connect`.
Connects to `192.0.2.1:25467`, `[2001:db8::1]:25467`, and the wrong loopback
port `127.0.0.1:25468`, plus `getaddrinfo("blindstone.invalid", "53", ...)`,
are denied with empty next-libc witnesses. These probes issue no public request.
The complete Python suite passes **41/41**, including both quarantine checks.

`strace -f -e trace=network,process ... /usr/bin/true` exits **0**. Ptrace is
available; it is no longer the blocker. Before any Minecraft attempt, a small
standalone Java socket probe runs with the unchanged compiled guard, the same
fixed endpoint, `-Djava.net.preferIPv4Stack=true`, and Java 25.0.4.1+1. Its
exact argv/cwd/environment are in `jvm-loopback/command.json`; stdout, stderr,
exit **0**, listener receipt of `ping`, and shutdown are retained separately.

The raw trace's successful `execve` installs Java in PID **1919085**. Its
`clone3(... CLONE_THREAD ...) = 1919087` creates the thread responsible for all
27 network records. Nineteen cloned children are attributed to that Java
image. There is no Gradle process in this trace. Lines **18 and 20** show:

```text
connect(5, {sa_family=AF_UNIX, sun_path="/var/run/nscd/socket"}, 110) = -1 ENOENT
```

Line **47** shows the allowed nonblocking connect to `127.0.0.1:25467`, followed
by `SO_ERROR=0`; the independent listener confirms the byte exchange. The
guard log contains only `READY guard pid=1919085`, with **zero DENY records**.
There are zero non-loopback IP connect/bind records, but the two other-family
connects reached the kernel rather than failing in the guard. Their `ENOENT`
results do not satisfy the before-real-connect denial requirement. This does
not demonstrate that a DNS query or public connection occurred, and no libc
call-stack cause is assigned from a syscall-only trace.

The offline strict trace check exits **1**, retaining both offending records.
Its six parser fixtures check split-record reconstruction and refusal of
unmatched TIDs, mismatched syscall names, and unresolved records. The actual
trace contains **zero unfinished/resumed records**. An independent direct
inspection confirms exec/clone attribution and the three connect records.
No previously accepted Blindstone provenance/trace launcher was found in the
repository or existing Blindstone scratch scripts; this offline probe checker
is not presented as a certified Minecraft launch runner. LD_PRELOAD plus
strace remains observational checking, not a kernel network namespace.

### Launch state and preserved evidence

An offline Gradle metadata task (exit **0**, Java 25, two workers) resolves
`:runGametest` to `RunGameTask -> AbstractRunTask -> JavaExec` and its actual
Loom run directory to this checkout's **`build/gametest`**. Loom overwrites
the task's working directory inside `exec()`, after ordinary task actions;
the earlier root working-directory property cannot attest the launch.
No JavaExec was scheduled by this inspection.

The actual task classpath contains **Authlib 10.0.77**, not the 9.0.75 library
reviewed previously. Its property is `minecraft.api.discovery.host`, and it
exposes `MinecraftServicesDiscoveryService.createOffline(Proxy)`. The prior
three-host override review does not certify this task. No offline-provider
change, optional-fetch suppression, final configuration attestor, or guarded
Minecraft launch has been accepted or enabled. The original server properties
remain unsuitable and unchanged. The EULA file remains byte-identical and
`eula=false`.

A read-only `git fetch --no-tags origin codex/development` confirms upstream
`cb7885eadbad55a0f85ff99fdf8fdf47abc754bb` is exactly one README-only commit
ahead. It was inspected but not integrated because local acceptance failed.
The initial inspection of that SHA before fetching returned 128 (object
absent); fetching resolved the diagnostic without changing checkout files.

All six inherited modified candidate files retain their startup SHA-256s.
For each historical `clean-2` through `clean-7` source manifest, all **43 src/**
entries match; 52/54 total entries match, with only the inherited CI/build
quarantines differing. Those historical 151/151 runs are not exact-current-tree
or guarded-launch acceptance and do not establish remote CI acceptance.
All previous thresholds, populations, samples, and failed evidence remain.

The preexisting `build/libs/blindstone-0.1.0-alpha.1+mc26.3.jar` passes
`python3 scripts/verify_jar.py` (exit **0**), SHA-256
`c4c21cac062f26889e5dd05e9028a7840eb38706fc3339463e5259a044ecdc48`.
Its embedded source identity is `Blindstone-Commit: local`; no fresh build or
new source-provenance claim is made. The supplied Actions run **40120542744**
remains failed at **50,743,412 / 51,223,667 ns** against `<50,000,000 ns`.
No new CI run was requested or inspected in this stopped invocation.

**Blocked by observed exact-family confinement failure.** No Minecraft JVM,
commit, push, merge, PR, tag, release, deployment, ordinary admission server,
live server/world access, or EULA change occurred. Both launch quarantines
remain byte-identical. Only this guard document changed in the source tree
during this invocation; all executable scaffolding and six candidate files
are preserved. Graphical gameplay, proxy/authenticated admission,
adversarial-client acceptance, and representative SMP capacity remain unverified.

## Resolver synthesis confinement follow-up — 2026-11-09 19:30 UTC

This is the one additional authorized danger-full-access Codex invocation,
using `gpt-6.1-sol` with `xhigh`, without another Codex process, subagents,
model switching or elevation. Branch/HEAD remain `codex/development` /
`83b24a181e19acbf30788895473f446de66ec118`. No fetch or upstream integration
was attempted because local safety acceptance failed.

Complete evidence and the command ledger are retained at
`/home/evan/.hermes/cache/scratch/blindstone-final-authorized-20261109T193031Z/`,
with a pointer in `build/final-authorized-evidence.txt`. The startup manifest
covers 98 files, including all candidate/scaffolding paths, the EULA and
configuration files. The complete tracked diff is retained. A recursive JSON
comparison finds only the added `ci_gc_followup` object in the inherited
metrics diff; all preexisting metrics remain unchanged.

The checked-in resolver synthesizes the exact configured TCP `addrinfo`
without delegating to libc. All four C files compile with
`-Wall -Wextra -Werror -O2`. The existing native suite passes **7/7**, the
resolver suite **4/4**, and ptrace preflight exits **0**. Prior witnessed
resolver RED/GREEN evidence remains in
`build/resolver-guard-20261109T191111Z/`; this invocation changes no guard or
product code.

The retained native exchange permits exactly **127.0.0.1:25467**. Of **66**
separate `strace -f -s 65535 -e trace=network,process` checks:

* Ten successful resolver probes cover both configured address families,
  five hint/ownership cases each. `::1:25467` is conversion-only, with no
  IPv6 listener or connection. Every trace has zero network syscalls and an
  empty next-libc witness. The executable's socket override is not relied on
  as sufficient evidence.
* Fifty-five rejection probes cover incompatible/null resolver inputs,
  other hosts/services, documentation-only IPv4/IPv6 and DNS destinations,
  wrong loopback tuples, seventeen resolver entry points, bind and three
  datagram/ancillary send functions. Each has its expected denial, an empty
  witness and zero network syscalls.
* One allowed native exchange records exactly one next-libc `connect`, one
  kernel connect to the exact endpoint and listener-confirmed `ping`/`pong`.

Every retained probe includes argv/cwd, selected environment, stdout/stderr,
exit status, guard log, witness result, raw trace and analysis. The six prior
offline split-record parser fixtures also pass. No accepted Blindstone
provenance/trace launcher was discovered; these are standalone proof scripts
and offline checks, not a substitute certified Minecraft launcher.

The first Java listener setup failed with `EADDRINUSE` before any JVM/strace
child started; `/proc/net/tcp` showed the native exchange in `TIME_WAIT`,
with no listener or process left. This setup failure is preserved. After
that TCP record expired, the unchanged endpoint and retained standalone Java
probe were exercised once for confinement evidence. No Minecraft/CI/push
progression followed the setup failure or the subsequent confinement failure.

Java exec PID **1921533** creates thread **1921534**, which owns all **27**
network records; **19** cloned descendants are attributed to the Java image.
There is no Gradle process. Trace lines **18 and 20** again show kernel
`connect` calls to `/var/run/nscd/socket`, both `ENOENT`. The only IP connect
is `127.0.0.1:25467` at line **47**, followed by `SO_ERROR=0` and the listener's
successful exchange. The guard logs only `READY`, with **zero DENY** records.
There are zero non-loopback IP destinations and no DNS send in the retained
network trace. The other-family connects still violate the required boundary;
their failure at the kernel does not establish rejection before libc/kernel.
No call-stack cause or public DNS query is inferred.

The Java process exits **0**, but strict trace acceptance exits **1**. Both
the unchanged prior offline checker and a separate raw-line/parentage check
confirm the two violations. The actual trace has zero unfinished/resumed
records; the parser's fixtures retain paired source line numbers and reject
mismatched TIDs/names or unresolved records. Other capability sockets and the
UNIX socketpair remain visible in the complete trace. LD_PRELOAD plus strace
is not a kernel namespace.

No Gradle or Minecraft was started. The previous actual Loom metadata still
identifies `:runGametest` as `RunGameTask -> AbstractRunTask -> JavaExec`, with
`build/gametest` assigned inside `exec()`. No new final process-boundary config
attestation is implemented or accepted. The original server properties remain
unchanged and unsuitable (`online-mode=true`, empty `server-ip`, port 25565,
`use-native-transport=true`). No offline Authlib provider, optional-fetch
suppression or native-transport change is certified. Authlib 10.0.77's
`minecraft.api.discovery.host` and `createOffline(Proxy)` require further
review; old host overrides are not accepted evidence.

The preexisting JAR audit and diff whitespace check pass; JAR SHA-256 remains
`c4c21cac062f26889e5dd05e9028a7840eb38706fc3339463e5259a044ecdc48`, with
`Blindstone-Commit: local`. No fresh build or current-tree provenance is
claimed. No new CI run was triggered or queried; supplied run **40120542744**
remains failed at **50,743,412 / 51,223,667 ns**, against unchanged
`<50,000,000 ns`. No GC cause is proven for those samples.

All six candidate files, guard/resolver sources and tests, Gradle/CI
quarantines, configuration and `eula=false` are byte-identical to startup.
Only this document changes in the source tree. No clean ran. Final process
checks find no Java/Minecraft/Gradle worker, strace, Xvfb or test listener.
There was no Minecraft test, ordinary admission, commit/push, main merge,
PR, tag, release, deployment or live-server/world access. Product acceptance
and CI remain blocked; graphical gameplay, proxy/authenticated admission,
adversarial-client behavior and representative SMP capacity remain unverified.

## AF_UNIX syscall investigation — 2026-11-09

Evidence and the complete command ledger are retained at
`/home/evan/.hermes/cache/scratch/blindstone-unix-boundary-20261109T194433Z/`,
with a pointer in `build/unix-boundary-evidence.txt`. The earlier 554 evidence
hashes all verify; the earlier 98-file manifest has its expected sole document
difference. This run preserves all six inherited candidate files, prior
failures, thresholds, deadlines, configuration and EULA bytes. No second Codex
process, subagent, model change, sudo, elevation or capability modification
was used.

### Resolved runtime path and narrow kernel repair

The baseline Java exchange succeeds, but `strace -f -k` confirms two actual
AF_UNIX connects at raw lines 244 and 269, both ENOENT. Java PID 1922476 creates
TID 1922477, which owns all 27 network records; all 19 descendants are
attributed. Both stacks resolve through `GetJavaProperties -> getpwuid ->
__new_getpwuid_r -> __nscd_getpwuid_r -> nscd_getpw_r -> open_socket ->
__libc_connect`. The first additionally tries the nscd shared mapping; the
second uses `__nscd_open_socket`. The unwinder stops above libjava, so no more
complete Java stack is claimed. These are passwd/user-properties lookups,
which explains why numeric getaddrinfo synthesis did not remove them. The
internal libc aliases bypass the public preload symbols.

An unprivileged user/network namespace preflight exits 1: writing uid_map is
not permitted. No persistent namespace, firewall or system configuration is changed.
The alternative in `scripts/network_guard.c` installs an x86-64 seccomp BPF
filter with `PR_SET_NO_NEW_PRIVS` and `SECCOMP_FILTER_FLAG_TSYNC` in the preload
constructor. It rejects `socket(AF_UNIX, ...)` with EAFNOSUPPORT, checks the
syscall ABI (including x32), and exits 125 if installation fails. The policy
is inherited by new threads and across exec, even without LD_PRELOAD. It
leaves connected `socketpair(AF_UNIX, SOCK_STREAM, ...)` available for JDK
internal use. It changes only the probe process and descendants.

Direct-syscall tests observe RED before implementation: stream, datagram,
seqpacket, thread and exec cases obtain a UNIX socket rather than the required
failure. The connected socketpair control already passes. After the minimal
filter change, the five final regression methods pass, including an injected
seccomp-installation refusal that exits before probe main. Native guard 7/7
and resolver 4/4 also pass. All C builds use `-Wall -Wextra -Werror -O2`.

The 66 retained native syscall checks pass with the new library: ten numeric
conversions, 55 witnessed rejections without any real resolver/connect, and
one exact fixed-endpoint ping/pong. Six additional raw-syscall traces verify
three UNIX socket types, thread/exec inheritance and connected socketpair
exchange; none attempts connect. No executable socket stub is treated as proof.

The repaired Java exec PID is **1922967**; TID **1922968** owns all **25**
network records, and all **19** descendants are attributed. Seccomp installs
successfully before any clone. The two deliberately rejected UNIX socket
creations return EAFNOSUPPORT at raw lines 28 and 29, with **zero AF_UNIX
connects**. The sole IP connect is **127.0.0.1:25467**, raw line 70, followed
by SO_ERROR=0 and listener-confirmed ping/pong. There are zero nonloopback
destinations, DNS sends or preload DENY records. These two kernel socket
denials are expected and separately asserted; they are not suppressed.

The prior offline checker is copied byte-for-byte and passes its six fixtures
and this actual trace. Five actual unfinished/resumed pairs are reconstructed
by TID, preserving both source lines. A second independent parser also passes
and retains every network record, ancestry edge and split pair. The raw trace
SHA-256 is `303edaaa70368e3c6dfae1534b761a758eb53f11a25d085b249d938d0014edbd`.
No previously accepted Minecraft provenance launcher exists; these remain
standalone evidence scripts, not a substitute certified game launcher.

**Scope limit:** this filter blocks creation of UNIX sockets. IP endpoints
still depend on the existing preload wrappers; direct IP syscalls and inherited
socket descriptors are not established as confined by it. Socketpairs remain
available. LD_PRELOAD plus this narrow seccomp filter and strace is not a
network namespace or a complete network sandbox. No game launch is accepted.

### Configuration gate and stopped acceptance

The read-only configuration preflight exits **1**, with these allowlisted
values at the resolved `build/gametest/server.properties`:

| Key | Actual | Required |
| --- | --- | --- |
| online-mode | true | false |
| server-ip | empty | 127.0.0.1 |
| server-port | 25565 | 25467 |
| use-native-transport | true | false |

Every other configuration value is redacted. All three configuration/EULA
hashes remain those recorded in the preceding report; `eula=false` remains.
This is an early read-only preflight, **not** attestation after Gradle actions
at the final JavaExec boundary. The exact declared task remains `:runGametest`;
previous actual Loom metadata resolves its internal runDirectory to this
checkout's `build/gametest`. Gradle is not started again here.

Actual Authlib **10.0.77** is rechecked against its cached JAR and retained
bytecode. Normal discovery uses `createDiscoverySupplier`/`RetryableFetch`;
`createOffline(Proxy)` supplies offline discovery and disables the services
key set. The property parser uses `minecraft.api.discovery.host`, not the
older three-host scheme. No offline provider injection or complete optional
metadata/update-fetch suppression is implemented or certified. No public
metadata/auth request is attempted by either standalone Java probe.

Configuration edits are expressly prohibited, so the mismatched file is
preserved and no Minecraft/CI/publication progression occurs. Gradle and CI
quarantines are unchanged. There is no final launch attestor or accepted
every-JavaExec integration. The preexisting JAR audit passes, retaining SHA-256
`c4c21cac062f26889e5dd05e9028a7840eb38706fc3339463e5259a044ecdc48`
and `Blindstone-Commit: local`; there is no fresh product build. Branch/HEAD
remain `codex/development` / `83b24a181e19acbf30788895473f446de66ec118`.
No fetch, staging, commit, push, CI trigger, release or deployment occurs.
Supplied CI **40120542744** remains failed at the unchanged
50,743,412 / 51,223,667-ns samples against <50,000,000 ns.

Only this document, the guard implementation, and the two new syscall-regression
files change in this run. All scratch output is under the named scratch
directory or repository build/. No clean runs. Probe children exit, listeners
close and listener threads join; final process/listener checks are retained.
Product readiness and CI acceptance remain blocked. Graphical gameplay,
proxy/authenticated admission, adversarial clients and representative SMP
capacity remain unverified; no release or deployment is claimed.
