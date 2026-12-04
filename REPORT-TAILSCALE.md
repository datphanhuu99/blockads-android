# Embedded Tailscale implementation report

Branch: `feat/tailscale-dataplane`. Approved specification: `docs/superpowers/specs/2026-11-22-tailscale-design.md`.

## Implementation

BlockAds remains the sole owner of the Android VpnService/TUN. Its existing gVisor stack terminates app TCP/UDP flows; selected destinations are relayed through the official `tailscale.com` userspace engine and netstack. The production Manager no longer uses the handwritten control client.

Pinned upstream: **tailscale.com v1.94.2**. v1.96.5 was evaluated and failed compilation because its UDP forwarder requires a newer gVisor callback API. v1.94.2 builds with the repository's existing gVisor replacement, avoiding changes to the working BlockAds stack. Reference source: https://github.com/tailscale/tailscale/tree/v1.94.2.

- Route `100.64.0.0/10`, `fd7a:115c:a1e0::/48`, and nondefault primary advertised subnet routes into Tailscale before Internet proxies/MITM. Both IPv4 and IPv6 are captured by Android. LAN route exclusions are disabled while Tailscale is enabled so later subnet changes need no VPN rebuild.
- Internet connections retain the existing direct/proxy/filtering paths. Tailnet flows retain IP blocking and connection logging. DNS retains app firewall and explicit custom block rules.
- Call upstream netstack TCP/UDP dial callbacks through `Server.Sys().Dialer`, rather than `Server.Dial`: upstream UserDial can otherwise fall back to a system connection when a peer route disappears. Missing routes/disconnection fail closed while enabled. UDP preserves each datagram, including empty datagrams, with 60-second read/write deadlines and a five-minute maximum flow lifetime.
- Install upstream Android `netns.SetAndroidProtectFunc` before starting the node. Control, DERP, discovery, and WireGuard sockets using upstream netns are protected with VpnService.protect; failure rejects socket creation. Only one Manager may own the process-global hook; shutdown leaves a rejecting hook for late sockets. Authentication requires the active VPN adapter, never a separate unprotected engine.
- Shared DNS split recognizes short names, `*.ts.net`, and the controller's current custom MagicDNS suffix. Short names expand to that suffix. Queries use upstream LocalAPI QueryDNS before public cache/IP-family preference. Unknown foreign ts.net names return NXDOMAIN; disconnected queries return SERVFAIL. Queries cannot fall through to public DNS after selection. Other names retain BlockAds filtering/upstream behavior. Upstream may return NODATA for AAAA according to tailnet capabilities.
- Upstream StateStore is in memory and exported as opaque JSON through the existing Go API; Kotlin persists updates every second through DataStore encrypted with Android Keystore AES-GCM. Legacy plaintext handwritten storage is discarded, including any embedded auth key, because those identities cannot authenticate official tsnet; reauthentication is required. Existing encrypted official state is retained. Auth keys are memory-only and omitted from exported state. Known accepted subnets and custom MagicDNS suffix persist for fail-closed disconnect/restart classification. Logout atomically disables persistence and clears stored identity. Unreadable restored ciphertext clears for reauthentication.
- Auth/status/session APIs remain compatible. Two gomobile-safe methods prepare protected sockets and the private tsnet runtime directory. CONNECTED comes only from upstream Running state. Auth URLs are delivered to the UI without logging. Both `NoLogsNoSupport` and `logtail.Disable()` explicitly disable upstream telemetry/log buffering and uploads.
- Root and WireGuard routing modes are rejected with a clear message because their packet paths are outside this full-tunnel integration. Compatible direct/Shadowsocks/proxy full-tunnel modes remain available.
- Exit nodes remain outside scope: default routes are excluded, unsupported selection is shown explicitly, and no active exit node is falsely reported.

## Changed files

`.gitignore` excludes locally delivered `dist/` debug binaries from source control.

Go:

- `tunnel/internal/tailscale/manager.go`: official engine, lifecycle/status, routing, DNS, socket ownership, opaque state export.
- `tunnel/internal/tailscale/protect_android.go`, `protect_other.go`: platform socket-hook bridge.
- `tunnel/internal/tailscale/keys.go`: opaque upstream state/accepted-route envelope; legacy helper types remain for compatibility/tests and do not drive production sessions.
- `tunnel/engine_tailscale.go`, `engine.go`: retained Android API, safe setup, private runtime path.
- `tunnel/fulltunnel.go`, `tailnet_flow.go`: TCP/UDP packet-path integration and bounded datagram relay.
- `tunnel/engine_dns_query.go`, `engine_dns_server.go`, `tailnet_dns.go`: shared split with firewall/custom-rule preservation.
- `tunnel/go.mod`, `go.sum`: pinned upstream and transitive dependencies.
- `tunnel/internal/tailscale/manager_test.go`, `tailnet_integration_test.go`, `tailnet_dns_policy_test.go`, `testdata/api.golden`: routing, DNS, lifecycle/security policy and JNI surface verification.

Android:

- `data/datastore/prefs/TailscalePreferences.kt`, new `TailscaleStateCipher.kt`: encrypted persistence/migration/logout.
- `service/GoTunnelAdapter.kt`: protected engine preparation.
- `service/vpn/VpnEngineCoordinator.kt`, `VpnTunnelBuilder.kt`, new `TailscaleRoutingPolicy.kt`: state polling, full capture, incompatible-mode guard.
- `ui/tailscale/TailscaleContract.kt`, `TailscaleScreen.kt`, `TailscaleViewModel.kt`: VPN permission flow, protected authentication, status/auth URL handling and exit-node messaging.
- New `app/src/test/java/app/pwhs/blockads/data/datastore/prefs/TailscalePreferencesTest.kt` and routing-policy tests.

No filter preset change: the built-in F-Droid catalog already contains AdGuard DNS filter (`adg_adguard_dns_filter`). The downloader expects compiled Bloom/trie artifacts; raw Base/Mobile cosmetic/scriptlet lists are not DNS-compatible presets. Adding those URLs would produce unusable entries, outside the requested small change.

## Verification commands and results

All Go/JDK/Android tools ran in Docker; none were installed on the host. Existing images `golang:1.25.3` and `termux-app-master-builder:latest` were reused. `GOTOOLCHAIN=auto` downloaded Go 1.26.1 into the mounted temporary cache because the repository already requires it.

Common Go invocation, from repository root:

```sh
docker run --rm -v "$PWD:/workspace" -v /tmp/blockads-ts:/cache \
  -w /workspace/tunnel -e GOPATH=/cache/go -e GOCACHE=/cache/build \
  -e GOTOOLCHAIN=auto golang:1.25.3 <command>
```

Commands inside that container:

| Command | Result |
| --- | --- |
| `go test ./...` before implementation | PASS, baseline suite |
| `go test ./internal/tailscale -run TestOfficial` before Manager implementation | FAIL, new routing/DNS methods absent (expected red) |
| `go test ./...` with Tailscale v1.96.5 | FAIL, upstream UDP forwarder/gVisor API incompatibility |
| `go test ./...` with v1.94.2 during integration | FAIL, StableNodeID conversion, then intended API golden change; corrected |
| `go test ./internal/tailscale -run TestSubnetState` | FAIL before route persistence, PASS after fix |
| `go test ./internal/tailscale -run TestCustomMagic` | FAIL before custom suffix classification, PASS after fix |
| `go test ./internal/tailscale -run TestCustomSuffix` | FAIL before disconnect/restart suffix persistence, PASS after fix |
| `go test -run TestExportedAPI -update .` | PASS; reviewed two new Engine methods |
| `go test . -run TestTailnet` | PASS, includes real UDP bidirectional datagram/empty-packet/cleanup tests |
| `go test . -run 'TestTailnetDNSPolicyBeforeSplit|TestDNSPathParity$' -count=1` | PASS, real public upstream query counts, app firewall/custom rules, disabled/disconnected and IPv6 preference cases |
| `go test ./...` final source verification | PASS, all packages |
| `go test -race ./internal/tailscale . -run 'TestOfficial|TestTailnet|TestDNSName|TestSubnetState|TestStateOmits|TestCustom'` | PASS |
| `git diff --check` | PASS |

One concurrent suite attempt failed because gomobile temporarily generates `tunnel/build/*/libgojni` packages which ordinary Go tests discover. Rerunning after gomobile cleanup passed; these are staging packages, not source failures.

## Android build and APK

Docker image `blockads-tailscale-builder:20261122` was built from existing `termux-app-master-builder:latest`, copying Go from existing `golang:1.25.3`. SDK package `platforms;android-37.0`, build-tools 36.0.0 and NDK 26.1.10909125 were installed only inside this image. An initial SDK package name `platforms;android-37` was unavailable; the published `37.0` package resolved it.

`scripts/build_tunnel.sh` **PASS**: generated `build/tunnel/tunnel.aar`, all four Android ABIs with the existing 16KB page-alignment link flags. Initial `gomobile bind` reported missing gobind; `gomobile init` inside Docker resolved it. The subsequent Gradle local-source build also completed `:buildGoTunnel` using the final Go source.

The initial full `./gradlew --no-daemon --max-workers=4 -Ptunnel.source=local assembleDebug` **PASS** (9m59s, 168 tasks), covering phone/TV F-Droid and store variants. Main Kotlin compilation passed with existing deprecation/compiler-flag warnings.

Focused Android tests **PASS** (2m2s, five tests, zero failures/errors):

```sh
./gradlew --no-daemon --max-workers=4 -Ptunnel.source=local \
  :app:testFdroidDebugUnitTest \
  --tests '*TailscalePreferencesTest' --tests '*TailscaleRoutingPolicyTest'
```

The test run rebuilt the AAR containing the final custom-suffix reconnect fix. It used the builder's JDK17 for Gradle and a Docker-downloaded cached JDK21 for JVM tests (`JAVA_HOME_21_X64=/cache/jdk21`). Final source verification also **PASS**:

```sh
./scripts/build_tunnel.sh
./gradlew --no-daemon --max-workers=4 -Ptunnel.source=local assembleDebug
```

The final packaging run completed in 45 seconds (168 tasks; 16 executed, 152 up-to-date). All phone/TV F-Droid/store debug variants built.

**Delivered phone APK:** `/mnt/workspace/datphan/project/extension/blockads-android/dist/blockads-tailscale-debug.apk`

- Universal F-Droid debug APK, 150,223,940 bytes.
- SHA-256: `325c55a6bd2bc3aff2be95d7f4f12a611fee4f69a5de1471f5a51119559f3ea8`.
- APK contains `libgojni.so` for arm64-v8a, armeabi-v7a, x86, x86_64; all byte-match the final AAR.
- Final NDK `llvm-readelf -lW` verification: all 16 LOAD segments across four libraries have alignment `0x4000` (16KB).

Exact final build wrapper:

```sh
docker run --rm --name blockads-tailscale-android-final-20261122 \
  -v /mnt/workspace/datphan/project/extension/blockads-android:/workspace \
  -v /tmp/blockads-ts:/cache -e GRADLE_USER_HOME=/cache/gradle \
  blockads-tailscale-builder:20261122 bash /cache/android-final.sh
```

`android-final.sh` exports `ANDROID_NDK_HOME=/opt/android-sdk/ndk/26.1.10909125`, `ANDROID_NDK_ROOT=$ANDROID_NDK_HOME`, `GOMAXPROCS=4`, changes to `/workspace`, and runs the two final build commands above. The test wrapper uses the same image/mounts with container name `blockads-tailscale-android-tests-20261122` and `bash /cache/android-tests.sh`; it additionally exports `JAVA_HOME_21_X64=/cache/jdk21` and runs the exact test command above.

Created image recipe:

```dockerfile
FROM golang:1.25.3 AS golang
FROM termux-app-master-builder:latest
COPY --from=golang /usr/local/go /usr/local/go
ENV PATH="/usr/local/go/bin:/cache/go/bin:${PATH}" GOPATH=/cache/go GOCACHE=/cache/build GOTOOLCHAIN=auto
RUN yes | sdkmanager --licenses >/dev/null && sdkmanager "platforms;android-37.0" "build-tools;36.0.0" "ndk;26.1.10909125"
ENTRYPOINT []
WORKDIR /workspace
```

Built using `docker build -t blockads-tailscale-builder:20261122 -f /tmp/blockads-ts/android-image/Dockerfile /tmp/blockads-ts/android-image`. Gomobile was installed/initialized in the Docker-mounted cache using `go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.12` and `gomobile init`.

**Cleanup PASS.** `docker rm f0488c95ac2a` removed the failed SDK-install container. All named run containers were removed automatically by `--rm`. The cleanup container ran:

```sh
docker run --rm --name blockads-tailscale-cleanup-20261122 \
  -v /tmp/blockads-ts:/cache blockads-tailscale-builder:20261122 \
  sh -c 'rm -rf /cache/go /cache/build /cache/gradle /cache/jdk21 /cache/jdk21.tar.gz /cache/aar-elf'
docker image rm blockads-tailscale-builder:20261122
```

Image removal succeeded, deleting its own image/layers. No Docker volumes were created. All run containers used `--rm`; existing images/containers were preserved. Disposable Go/Gradle/JDK caches were removed after verification; small build/test logs remain under `/tmp/blockads-ts/`.

## Git delivery limitation

The sandbox mounts `.git` read-only. Git failed with `Unable to create .../.git/index.lock: Read-only file system` for both a restore of formatting-only changes and `git add REPORT-TAILSCALE.md`. Therefore no commits can be created on this checkout, and nothing was pushed. No permission escalation or filesystem bypass was attempted. All source changes remain reviewable in the working tree. Pre-existing `NOTES-TAILSCALE.md` and the approved spec remain preserved.

Intended logical commits, each ending with `Co-Authored-By: Codex`:

1. `feat: embed protected Tailscale userspace dataplane`
2. `feat: route tailnet flows and split MagicDNS resolution`
3. `feat: integrate encrypted Tailscale lifecycle with Android VPN`
4. `docs: record Tailscale verification and phone checklist`

## Known limitations

- No phone/emulator or authenticated tailnet was available. Real peer TCP/UDP, DERP, Android socket protection, Keystore behavior, route acceptance, and handover require the checks below; compilation/unit tests cannot establish connectivity.
- This is an outbound TCP/UDP relay integration. Raw ICMP/ping, other IP protocols, and exposing Android applications as inbound tailnet services are not implemented.
- Explicit disable/logout restores ordinary BlockAds behavior; fail-closed tailnet classification applies while the Manager is configured, including disconnection/reconnect. Disabling Tailscale does not reserve its namespace indefinitely.
- State polling has a one-second persistence window; abrupt process death may lose the most recent upstream state mutation.
- `Server.Sys()` is an explicitly unstable upstream API, so future module upgrades require reviewing netstack dial callbacks and gVisor compatibility.
- Subnet/custom-suffix updates follow upstream status polling (approximately one second). Previously unknown prefixes/suffixes cannot be classified until learned from the controller.
- Single-label DNS is reserved for MagicDNS while enabled. LAN single-label names should use their FQDNs.

## Manual phone checklist

- [ ] Install the debug APK; select Direct VPN mode, enable Tailscale, grant VPN permission, authenticate in browser. Confirm UI reports CONNECTED only after authorization.
- [ ] Restart VPN/app/device; verify the same node identity reconnects without login. Inspect DataStore/backup for encrypted state only and no auth key.
- [ ] Reach peer TCP services and UDP services using IPv4 and IPv6; test direct discovery, then force DERP fallback and repeat.
- [ ] Approve an advertised IPv4 and IPv6 subnet route; verify access even with BlockAds exclude-LAN enabled. Add/remove routes during a session and verify selection updates.
- [ ] Resolve short names and full MagicDNS names with A/AAAA over UDP and TCP DNS. Check mixed case, trailing dot, unknown names, and a custom Headscale suffix if applicable.
- [ ] Block a peer name with a custom rule and an app with the app firewall; confirm DNS blocks persist and no public upstream receives private names.
- [ ] Browse normal Internet sites and known ad domains; verify ad filtering, cached answers, custom allow/block rules, and a compatible Internet proxy still work.
- [ ] Disconnect tailnet/control connectivity; confirm peer/subnet flows fail closed while normal Internet stays available. Restore connectivity and retest.
- [ ] Switch Wi-Fi/mobile, sleep/wake, and revoke/regrant VPN permission; verify no socket routing loop or stale CONNECTED state.
- [ ] Confirm WireGuard/root combinations are rejected clearly; exit-node selection never claims to be active.
- [ ] Logout during authentication/persistence; verify stored identity is removed and cannot reappear. Reenable and verify login is required.


## Crash fix

### Root cause investigation

The real-phone process exit has no logcat/stack trace yet, so its precise cause remains unconfirmed. Kotlin cannot catch an unhandled Go goroutine panic, and Go `recover` cannot intercept runtime fatal errors, `os.Exit`, or panics in another goroutine.

Verified against the downloaded **tailscale.com v1.94.2** module source in `/tmp/blockads-ts/go/pkg/mod/tailscale.com@v1.94.2`:

- `net/netmon/state.go` explicitly documents Android SDK 30's restriction on Go `net.Interfaces` and provides `RegisterInterfaceGetter`. The previous integration did not register one. This is a confirmed Android startup incompatibility; upstream normally returns interface-enumeration failures as errors, so it alone does not prove the process-crash cause. Official tailscale-android registers its Java-backed getter in `libtailscale/tailscale.go` and supplies `netmon.Interface.AltAddrs` through `libtailscale/net.go`.
- `tsnet/tsnet.go` rejects a concrete `*mem.Store` unless `Ephemeral` is true. The previous Manager passed that concrete type while requiring persistent identity. This is a separate confirmed startup error, previously obscured by suppressed logs; it is not proof of a fatal panic.
- The Manager's `MkdirTemp("", ...)` fallback could select Android's unwritable `/data/local/tmp`. Its lifecycle mutex also stayed locked if `Server.Start()` panicked, making subsequent shutdown hang even after adding recovery.
- tsnet's explicit `Dir` avoids `os.UserConfigDir`; logger configuration and filch paths are derived from that directory. Android uses polling netmon and a no-op OS DNS configurator; userspace tsnet owns no Android TUN/DNS settings. Existing `CorpDNS:false`, split DNS, protected sockets, and disabled upstream telemetry remain appropriate. No extra hostinfo hook is required by this startup path; upstream supplies Android host information and tsnet package identification.

### Changes

- Added gomobile-safe `Engine.UpdateTailscaleInterfaces(description, defaultRoute) error`. JSON carries interface name/index/MTU/Go flags and address prefixes from `java.net.NetworkInterface`, including scoped IPv6 normalization. Snapshots are validated before replacing the last good snapshot and protected by a mutex. Android registers the getter once during package initialization, before any tsnet start; updates never race upstream's unsynchronized getter registration.
- Kotlin prepares the snapshot before authentication/session startup and refreshes it on VPN network available/lost and link-property callbacks. VPN/tun interfaces and the BlockAds TUN address are excluded from the underlay. Physical network selection updates Android netmon's default-route hint and injects a link event into a started monitor. Required preparation is conditional on Tailscale being enabled during ordinary VPN setup.
- Retained encrypted Kotlin state persistence through a distinct `persistentStore` wrapper implementing the upstream StateStore interface. This avoids tsnet's concrete ephemeral-memory-store rejection without marking the node ephemeral or persisting plaintext keys to disk.
- Removed implicit temporary-directory fallback: startup requires an absolute app-private directory and creates it with mode 0700. Android supplies the existing app cache directory and sets Go HOME/TMPDIR there before tsnet starts, including downstream temporary-file users. The process-wide directory stays stable across restarts.
- Added panic recovery with ERROR status at exported Engine Tailscale boundaries, Manager startup/status goroutine, protected-socket callback, TCP/UDP relay directions, and UDP lifetime callback. Lifecycle unlocks remain deferred across startup panics. Tailnet selection remains fail-closed after recovered relay panics; panic termination closes the relay and releases its waiter.
- Routed both tsnet Logf/UserLogf into stderr/logcat logging. URLs, auth keys, and serialized private/node/machine keys are redacted before logs or ERROR status. Auth URLs remain available only through the existing UI status/auth return path. Startup errors are now logged and reflected in status.
- Both sign-in browser paths share a guarded Custom Tabs/ACTION_VIEW fallback; missing browser and security exceptions show a snackbar, with button callbacks using a coroutine.
- Added Go regressions for interface snapshots/invalid refresh/scoped IPv6, persistent-store type compatibility, required private directory, redacted panic status, startup panic lifecycle unlock, fail-closed dial panic, and TCP/UDP goroutine panic cleanup. Reviewed and updated the gomobile API golden for the new method.

### Verification and delivery

All Go, gomobile, JDK and Android compilation/test tools run only in Docker. Recreated `blockads-tailscale-builder:crashfix` using `/tmp/blockads-ts/android-image/Dockerfile` (same Go 1.25.3/Termux builder, SDK 37.0, build-tools 36.0.0, NDK 26.1.10909125 recipe above). Installed and initialized `github.com/sagernet/gomobile/cmd/gomobile@v0.1.12` in the mounted disposable cache. Existing base images were present; no new base-image pulls were required.

- Baseline `go test ./internal/tailscale`: PASS.
- Initial `go test ./internal/tailscale -run TestRuntime`: FAIL as expected before implementation (missing interface update/recovery methods).
- Final `go test ./...`: PASS, including new panic/relay regressions.
- `go test -race ./internal/tailscale . -run 'TestRuntime|TestTailnet' -count=1`: PASS.
- `go test -run TestExportedAPI -update .`: PASS; new interface bridge reviewed.
- Code review found a suspend snackbar call in a button callback and overly strict preparation for disabled Tailscale; both corrected before Kotlin compilation. Review also identified TCP copy/half-close errors potentially leaving the reverse direction blocked. Two new regression tests first failed with that timeout; closing both connections on those errors made both pass. The complete Go suite and focused race tests passed again after the fix.
- Interrupted the first Android build during `buildGoTunnel` to include the reviewed TCP fix consistently across all ABIs; removed its generated `tunnel/build` staging directory before rerunning Go tests. Final packaging uses a fresh build container and the final source.

Final Android build **PASS** (4m42s, 85 tasks: 22 executed, 63 up-to-date), including phone and TV F-Droid debug variants:

```sh
docker run --rm --name blockads-ts-crash-build-final \
  -v /mnt/workspace/datphan/project/extension/blockads-android:/workspace \
  -v /tmp/blockads-ts:/cache -e GRADLE_USER_HOME=/cache/gradle \
  blockads-tailscale-builder:crashfix bash -c \
  'bash /cache/crash-build.sh > /cache/crash-android-final.log 2>&1'
```

The script exports `ANDROID_NDK_HOME=/opt/android-sdk/ndk/26.1.10909125`, `ANDROID_NDK_ROOT=$ANDROID_NDK_HOME`, `GOMAXPROCS=4`, then runs `./gradlew --no-daemon --max-workers=4 -Ptunnel.source=local assembleFdroidDebug`. Its `buildGoTunnel` task regenerated all four ABIs with the existing 16KB linker alignment. Docker `go version -m /cache/go/bin/gomobile` confirmed **v0.1.12**. Kotlin compilation passed, with compiler/deprecation warnings including `ConnectivityManager.allNetworks`; the already-stripped Go library produced a harmless Android strip warning.

| Delivered APK | Bytes | SHA-256 |
| --- | ---: | --- |
| `dist/blockads-tailscale-arm64-debug.apk` | 59,913,660 | `b88fec10deb123d2c9239a0d9f45a83592f96cf7a53946835ebaefe52a6b47fb` |
| `dist/blockads-tailscale-debug.apk` (universal) | 150,371,396 | `c738b82ffbfad4f7bf7f4736cbaf3bdadaa4e247dcaed7cb51d06b418154b6df` |

Copied from `app/build/outputs/apk/fdroid/debug/app-fdroid-arm64-v8a-debug.apk` and `app-fdroid-universal-debug.apk`. Docker artifact verification **PASS**: arm64-only APK has one ABI; universal has arm64-v8a, armeabi-v7a, x86, x86_64. Every packaged `libgojni.so` byte-matches the final AAR, and NDK `llvm-readelf -lW` confirms at least 16KB alignment for every LOAD segment.

Small logs and reproduction/build/artifact scripts remain under `/tmp/blockads-ts/crash-*`. Source and delivered binaries stay in the working tree; no commits were requested or created. `git diff --check`: PASS.

**Phone verification remains required:** install the new arm64 APK, repeat browser sign-in, and switch Wi-Fi/mobile. If the process still exits, capture logcat including `Tailscale`, `BlockAds/Go`, `panic`, `fatal error`, and `AndroidRuntime`. These changes address verified startup incompatibilities and recoverable owned-code panics; a successful Docker build cannot establish the original phone crash is resolved.

**Cleanup PASS.** Removed disposable `/tmp/blockads-ts/go`, `/tmp/blockads-ts/build`, and `/tmp/blockads-ts/gradle` caches using a `--rm` cleanup container, then removed `blockads-tailscale-builder:crashfix` and its created intermediate layers with `docker image rm`. All run containers used `--rm`, including the intentionally stopped first build; no crash-fix containers or builder image remain. No base images were pulled and no Docker volumes were created. Pre-existing Go/Termux base images and unrelated containers/images were preserved.


## Independent toggles + SSH fix

### Behavior and implementation

- Added persisted `adBlockingEnabled` (default true) through `VpnSecurityPreferences` and `AppPreferences`. The single VpnService stays up while ad blocking OR Tailscale is enabled. Its persisted `vpnEnabled` continues to describe the actual session for reconnect/boot. Boot/sticky recovery preserves the filtering preference.
- Added atomic, gomobile-safe `Engine.SetFilteringEnabled(bool)` / `IsFilteringEnabled()`. Turning filtering off keeps the resolver, engine, TUN and Tailscale manager alive. It bypasses custom/domain/security lists, DNS firewall, SafeSearch/YouTube restrictions, ruleset domain/resolved-IP/connection rejects, DoH/DoT/WebRTC/QUIC filtering, cosmetic/scriptlet injection and HTTPS filtering. New Internet flows also bypass configured proxies in this state, so Tailscale-only Internet is direct. Re-enabling restores configured policies without loading a second VPN.
- MagicDNS splitting runs while filtering is off, including a toggle occurring inside custom-rule/firewall evaluation. Block helpers re-enter the shared DNS pipeline on such a transition instead of forwarding a private name publicly. Public upstream zero-address responses are forwarded without counting/logging them as blocks while filtering is off.
- New HTTPS flows use direct passthrough while off. Existing intercepted TLS sessions retain their established transport, while subsequent request/response policy decisions skip rewriting/injection. Already injected pages/scripts and transformations already underway cannot be undone; reload a page after toggling when needed. Synthetic DNS addresses are always rejected on non-DNS ports, while public DoT works when filtering is off.
- Home has separate Ad blocking and Tailscale switches with connection status and sign-in support. Main power, ad Quick Settings tile, widget, notification ad action and pause/resume control ad blocking. Pause schedules one-hour resume and leaves Tailscale running; explicit ad start/stop cancels pending resume work. Notifications have an independent Tailscale action, and the manifest registers a separate Tailscale Quick Settings tile. New copy exists in English and Vietnamese resources.
- Disabling Tailscale stops its manager while leaving filtering/VPN active. The first enable can rebuild capture routes once. Routes remain installed after disabling; re-enable starts the manager live when that session still captures tailnet routes. Enabling during startup cancels the old startup before rebuilding. Root/WireGuard transitions are rejected before preferences or services change while Tailscale is enabled.

### SSH investigation and confirmed defects

The original phone failure has no peer address, SSH error or logcat, so it cannot be assigned conclusively to a single cause. Two concrete problems were fixed:

1. Manager previously required the once-per-second UI status snapshot's `Peer.AllowedIPs` before dialing. Real two-tsnet tests reproduce rejection of a valid live peer when that optional field is missing. Dialing now checks upstream's live `UseNetstackForIP` route decision and calls forced `NetstackDialTCP`/`NetstackDialUDP`. Unknown/removed peer routes still fail closed with no public socket fallback. Failed relays log the numeric destination, transport and error without marking the entire manager disconnected.
2. BlockAds assigned TUN `100.64.100.2` and synthetic DNS `100.64.100.1` inside Tailscale's `100.64.0.0/10`. They are now `198.18.0.2` and `198.18.0.1` (benchmark-reserved range), consistently in builders/planners, synthetic-IP guards, underlay interface exclusion, system DNS exclusion and fixtures. Tailscale can now own its entire CGNAT range without those local endpoint collisions.

Pinned upstream v1.94.2's tsnet callbacks explicitly bind the source family from the node's Tailscale addresses. Ordinary peer TCP does not require accept-routes; advertised subnet routes do, and production already requests RouteAll. Tests cover peer IPv4 and IPv6. MatchIP reserves both tailnet address ranges independently of partial status, preventing public fallback while connected or reconnecting.

App whitelist semantics remain Android-level VPN exclusion. An excluded SSH application never reaches the relay and cannot use tailnet routes; remove that app from the app whitelist. The Tailscale screen now explains this. A peer must still have a listening SSH server and permit access through its tailnet ACL/SSH policy.

### Integration tests and review

`TestTailnetTCPPeerRelay` uses upstream `tstest/integration/testcontrol`, local DERP/STUN, a real tsnet peer listener and production Manager. It verifies bidirectional SSH-banner exchange through `Engine.relayTailnet -> Manager.Dial -> tsnet netstack -> peer` for both IPv4 and IPv6, including relay cleanup. `TestDialPeerWithPartialStatus` reproduces the missing-AllowedIPs defect with two real engines and checks an unknown peer fails closed. These are ordinary Go tests, require no external tailnet account, and disable upstream telemetry for both nodes. Added module dependencies are for upstream integration test helpers.

Filtering regressions cover TUN/socket DNS, disable/re-enable, block counters/logs, MagicDNS no-public-leak transitions, synthetic versus public DoT, and filtering changes on existing MITM keepalive/local-asset sessions. Android regressions cover persisted preference default/recreation/reset, independent service lifetime, retained-route live re-enable, boot preservation, cancellation of obsolete startup, notification action separation and updated synthetic endpoints. Review caught and corrected the mid-query DNS leak, synthetic DoT probe stall and incompatible mode entry points before final delivery.

### Docker verification and delivery

Recreated `blockads-tailscale-builder:toggles` from `/tmp/blockads-ts/android-image/Dockerfile`, preserving existing Go/Termux base images. Installed and initialized `github.com/sagernet/gomobile/cmd/gomobile@v0.1.12` inside Docker; `go version -m` confirmed v0.1.12. All Go, gomobile, Java/Gradle, SDK/NDK builds/tests run only in Docker, with `/tmp/blockads-ts` as disposable cache. No host toolchain was installed.

- Final `go test ./...`: PASS, all packages (root 4.655s, tailscale 2.244s); log `/tmp/blockads-ts/toggles-go-final.log`.
- Final focused `go test -race ./internal/tailscale ./internal/mitm . -run 'TestFiltering|TestRelayFiltering|TestDisabledLocalFilteringAssets|TestDialPeerWithPartialStatus|TestTailnetTCPPeerRelay' -count=1`: PASS, all three packages (1.887s / 1.030s / 2.425s); log `toggles-race-final.log`.
- First `assembleFdroidDebug`: PASS (6m6s, 85 tasks), followed by a final source rebuild to include reviewed changes consistently across ABIs. Final packaging, Android test counts, APK hashes and cleanup results are recorded below after verification.


Final `assembleFdroidDebug` **PASS** (1m23s, 85 tasks: 19 executed, 66 up-to-date). `:buildGoTunnel` ran again and rebuilt all four ABIs from final source; phone and TV F-Droid variants packaged successfully. The final wrapper was:

```sh
docker run --rm --name blockads-toggle-android-final \
  -v /mnt/workspace/datphan/project/extension/blockads-android:/workspace \
  -v /tmp/blockads-ts:/cache -e GRADLE_USER_HOME=/cache/gradle \
  blockads-tailscale-builder:toggles bash -c \
  'bash /cache/crash-build.sh > /cache/toggles-android-final.log 2>&1'
```

The reused `crash-build.sh` exports NDK 26.1.10909125 and GOMAXPROCS=4, runs `./gradlew --no-daemon --max-workers=4 -Ptunnel.source=local assembleFdroidDebug`, and copies the phone outputs under the existing delivery names. Kotlin compilation passed; existing compiler-option/deprecation and already-stripped-library warnings remain.

| Delivered APK | Bytes | SHA-256 |
| --- | ---: | --- |
| `dist/blockads-tailscale-arm64-debug.apk` | 59,953,088 | `7163e6710446c42bdd82fd50f53ade17757d472ff42af94232188cd1e13ec065` |
| `dist/blockads-tailscale-debug.apk` (universal) | 150,443,592 | `16d163b88b4e08bdbcdb66d31d53cf774773d3c41cd67a4305b7dbea286188ae` |

Docker artifact verification **PASS** using `/cache/crash-artifacts.py`: arm64 APK contains only arm64-v8a; universal contains all four ABIs; every packaged library byte-matches `build/tunnel/tunnel.aar`; every ELF LOAD segment has alignment at least 16KB.


Initial focused Android execution found six failures, all in existing `VpnTunnelBuilderTest`: its strict AppPreferences mock did not provide the Tailscale preference introduced by the earlier uncommitted work, so builder setup caught a MockK exception before routes were constructed. Updated that fixture to explicitly model disabled/enabled Tailscale and added a real builder regression verifying dual-family capture, LAN inclusion, relocated endpoint and captured-route state. The new preference/controller/session/notification tests already passed on that first run. The final rerun result follows below.

Phone checks still required: install the arm64 APK, connect to a real peer by IPv4, IPv6 and MagicDNS, turn ad blocking off/on during SSH and verify it stays connected; disable/re-enable Tailscale while ad blocking stays on; verify Tailscale-only Internet is direct; pause/resume filtering with Tailscale on; and test both-off shutdown. These Docker tests establish Linux tsnet relay behavior and compiled Android wiring, not real Android socket protection, capture, a peer's SSH permissions or the original unspecified phone failure. Existing in-app browser controls remain separate from the VPN filtering controls.


Final focused Android tests **PASS** (1m10s): **68 discovered, 62 passed, 6 existing skips, zero failures/errors**, across AdBlockingPreferencesTest, TailscalePreferencesTest, TailscaleRoutingPolicyTest, VpnFeatureControllerTest, VpnSessionControllerTest, VpnNotificationManagerTest, VpnTunnelBuilderTest and TunnelPlannerTest. Command: `./gradlew --no-daemon --max-workers=4 -Ptunnel.source=local :app:testFdroidDebugUnitTest` with those eight `--tests` filters. Docker wrapper: `blockads-toggle-android-tests-final`, script `/tmp/blockads-ts/toggles-tests.sh`, log `toggles-android-tests-final.log`; JVM tests used Docker-downloaded JDK21 through `JAVA_HOME_21_X64=/cache/jdk21`. The six skips are pre-existing ignored tests in the builder/session/planner suites. No production code changed after the final APK build; only the builder test fixture/regression changed for this rerun.

Final source review and `git diff --check` **PASS**. Existing uncommitted Tailscale changes, notes and specification remain preserved; no commits or pushes were requested or made.


**Cleanup PASS.** A `--rm` cleanup container removed `/tmp/blockads-ts/go`, `build`, `gradle`, `jdk21` and `jdk21.tar.gz`. `docker image rm blockads-tailscale-builder:toggles` succeeded and deleted the task image/intermediate layers. All task run containers used `--rm`; final `docker ps --filter name=blockads-toggle` returned none. No Docker volumes were created. Existing base images/unrelated containers were preserved. Only small logs/scripts/review reports remain in `/tmp/blockads-ts`; source, AAR, test results and delivered APKs remain available in the workspace.
