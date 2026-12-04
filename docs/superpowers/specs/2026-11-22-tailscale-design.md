# Embedded Tailscale design (proposed)

## Intent and constraints

One Android VpnService must retain BlockAds local filtering and direct Internet access while reaching tailnet peers, advertised subnets, and MagicDNS. Keep the existing gomobile package and Kotlin API where practical. Build and test exclusively in Docker; publish no credentials and push no commits. Exit node expansion is outside this change.

## Approaches

Recommended: official tailscale.com/tsnet with its userspace netstack, behind the existing Go manager API. BlockAds already terminates TCP and UDP flows with gVisor. Route selected flows through tsnet Dial and preserve the existing return path to the Android TUN. This avoids a second TUN owner and delegates WireGuard, DERP, discovery, and control protocol to upstream.

Alternative: embed wgengine and inject raw packets using a virtual TUN. This would support more IP protocols, but requires additional packet ownership, return-path plumbing, and backend configuration. Prefer it only if the pinned upstream tsnet version cannot support protected Android sockets or subnet dialing.

The handwritten control client is not a viable data plane and will no longer drive the production session.

## Data path

Select Tailscale before Internet proxy selection, MITM, and direct socket dialing for 100.64.0.0/10, fd7a:115c:a1e0::/48, and accepted advertised subnet prefixes. Exclude default routes from subnet classification. TCP and UDP use the upstream netstack and preserve datagram boundaries and bounded flow lifetimes. A selected tailnet destination must never fall back to direct Internet dialing on error.

Keep BlockAds as sole owner of the Android TUN and existing gVisor stack. Add explicit tailnet capture routes and IPv6 support to the VpnService builder. Ensure LAN exclusions cannot bypass advertised subnet routes. Route changes must update capture configuration when required.

All upstream underlay sockets, including control, DERP, discovery, and UDP transport, must use VpnService.protect before network I/O. Verify the official socket hook for the chosen pinned module; fail closed on protection failure. Establish its lifecycle before starting the engine and clear it safely at shutdown.

## DNS

Both TCP and UDP DNS entry points share split logic. Send ts.net names and MagicDNS short names through Tailscale resolution, returning appropriate A/AAAA answers and negative responses without leaking these queries to public resolvers. Preserve BlockAds filtering and upstream resolution for other names. Prevent stale public cache results from overriding tailnet names. Explicitly test case, trailing dots, IPv6, unknown names, and disabled Tailscale behavior.

## Identity and Android integration

Adapt ConfigureTailscale, StartAuth, session, status JSON, and shutdown to official node lifecycle. Report CONNECTED only when the backend is running. Handle reconnects and stop/reconfigure races. Existing handwritten node keys are not assumed compatible with official state; require reauthentication when necessary.

Use an upstream state-store adapter serialized through the existing DataStore path. Encrypt persisted node state with Android Keystore authenticated encryption, migrate existing values, avoid persisting one-time auth keys, and never log credentials or auth URLs. Persist state updates during operation rather than only at initial configuration. Clear persisted identity on explicit logout.

Keep exit-node APIs compatible and avoid silently claiming an exit node is active. Do not broaden routing to default routes as part of subnet support.

## Small filter addition

Inspect existing presets and parser capabilities. Add AdGuard DNS-compatible sources only when supported; do not treat cosmetic or scriptlet lists as DNS lists.

## Verification and delivery

Pin the official module after checking its source and Android compatibility, including interaction with the existing gVisor replacement. Add routing and DNS split unit tests before implementation. Run baseline and changed Go tests using Docker. Build gomobile using Docker with Go, JDK17+, Android SDK and NDK, then run scripts/build_tunnel.sh and ./gradlew -Ptunnel.source=local assembleDebug. Copy the APK into dist/.

Track created Docker resources and remove only those resources after use. Make logical Conventional Commits with the requested Co-Authored-By trailer, without pushing. Preserve the pre-existing untracked NOTES-TAILSCALE.md. Write REPORT-TAILSCALE.md with exact commands and outcomes, implementation details, APK location, limitations, and phone tests.

Phone checks: browser authentication; restart without reauthentication; peer TCP/UDP over direct and DERP paths; IPv4/IPv6; advertised subnet access; MagicDNS short/FQDN A/AAAA; ad filtering and ordinary Internet; disabled/disconnected tailnet failure behavior; Wi-Fi/mobile handover; sleep/reconnect; logout and state removal.

## Open validation points

Socket protection coverage, tsnet subnet/UDP APIs, upstream gVisor compatibility, and Android build dependencies must be checked against the chosen upstream source. These are implementation checks, not claims of working behavior. No device connectivity has yet been tested.
