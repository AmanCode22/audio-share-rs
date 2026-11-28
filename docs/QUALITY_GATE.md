# Release quality gate — Audio Share RS

This document is an **acceptance plan**, not a report claiming these benchmarks have already passed.

## Minimum supported flows

| Flow | What must be tested |
|---|---|
| Fedora GNOME and KDE / PipeWire → Android | Real system audio (not microphone); scan, connect, stop, background, screen-off, phone route changes |
| Windows WASAPI loopback → Android | Default and selected endpoint, silent streams, device hot-plug |
| macOS BlackHole → Android | Virtual input, device sample-rate changes |
| Linux → Linux | GTK4 and Tauri, UDP and TCP, multi-client |
| Android → Rust server | App process restart, Quick Settings tile, notification stop, connection loss |
| Old ASR2 ↔ upgraded ASR2 | 4-byte legacy `Started` compatibility in both directions |

## Quality targets to measure (not achieved/verified yet)

- LAN UDP p95 source-to-speaker latency: **≤100 ms** on a quiet 5 GHz Wi-Fi network, excluding Bluetooth speaker latency.
- No sustained audible underrun on the same LAN over a 30-minute session.
- TCP fallback automatically activates when UDP is blocked and audio remains playable.
- End-to-end playback still works through 10-minute Wi-Fi disconnect/reconnect cycles.
- Idle background streaming uses bounded memory, with no growth over a 2-hour soak test.
- Joining/leaving 5 clients does not freeze UI or sound on already connected clients.
- Audio stays in order under simulated 1–5% UDP loss and moderate reordering.
- Accessibility: 48dp minimum Android touch targets, keyboard navigation, screen reader labels, and high-contrast system themes.
- Reproducible Android CI and Linux desktop builds with signed release artifacts.

## Practical verification order

1. On a clean branch run: `cargo fmt --all`, `cargo test --workspace`, `cargo clippy --workspace --all-targets -- -D warnings`.
2. On Android run: `gradle testDebugUnitTest assembleDebug`.
3. On Fedora/Ubuntu install PipeWire Pulse utilities and verify: `pactl get-default-sink` and `parec --version`.
4. Start the Rust host (`ashr serve`); connect from Android over UDP; verify music *and* silence are transmitted correctly.
5. Block UDP only on a test LAN firewall. Verify Android and Rust clients reconnect in TCP mode without a persistent false “Playing” state.
6. Test Android notification stop, reconnection while locked, audio focus loss, Bluetooth routing and app force-stop.
7. Run real device latency/packet-loss measurements before public claims.

## Still outstanding for a flagship release

- Pairing and authenticated end-to-end encryption (raw ASR2 audio is plaintext).
- High-quality Opus low-bitrate codec and codec negotiation; packet loss concealment/FEC.
- Timestamped audio and clock drift compensation for low-latency synchronized multiroom output.
- Capture/playback APIs that can recover robustly after device hot-plug.
- Persisted per-device profiles and Android audio focus handling.
- Code signing, installer UX, crash diagnostics with opt-in privacy controls, and automated network-impairment benchmarking.

A release should not claim the above items until implemented and verified.
