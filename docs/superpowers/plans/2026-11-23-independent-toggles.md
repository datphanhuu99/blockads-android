# Independent toggles and SSH implementation plan

**Goal:** Keep ad filtering and Tailscale independently controllable in the existing single VPN.
**Authority:** User-approved design in the current request; implement directly in this checkout, preserving prior Tailscale changes.

1. Go filtering: add atomic `Engine.SetFilteringEnabled(bool)`, default true. Bypass DNS policy, ruleset rejects, MITM/cosmetic processing and suppression when disabled, preserving resolution and MagicDNS. Cover disable/re-enable and block statistics with tests.
2. SSH: inspect Manager/netstack route eligibility and relay handling; eliminate internal CGNAT overlap and test real peer TCP using upstream testcontrol if feasible. Keep fail-closed selection and diagnose excluded apps.
3. Android lifecycle: persist adBlockingEnabled, use OR semantics for service lifetime, apply filtering live, and reconcile Tailscale changes without stopping an otherwise needed VPN. Main power/pause/tile operate on ad filtering. Add independent Home switches/status and Tailscale notification/tile controls.
4. Verify: Docker only, recreate the documented builder and gomobile v0.1.12. Run Go suite, Android focused tests and assembleFdroidDebug. Deliver arm64/universal APKs under existing dist names. Review changes and append results/limitations to REPORT-TAILSCALE.md. Remove task-created containers, image and caches.

Review focus: both toggles off; pause/resume with Tailscale active; persisted disabled filtering on restart; partial peer status and IPv4/IPv6; app exclusions; existing MITM connections when filtering changes.


Completed: Go feature and SSH tasks, Android lifecycle/controls, scoped independent reviews and fixes, Docker Go/race/Android tests, final F-Droid packaging and APK verification. See REPORT-TAILSCALE.md, section "Independent toggles + SSH fix", for commands, hashes and device-only limitations.
