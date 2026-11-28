# ASR2 protocol — compatible reliability extension (2.1)

**Status:** implemented by this upgrade package, not a wire-version increment. The `ASR2` magic and the `u16=2` version remain unchanged; legacy clients remain supported. Read `docs/PROTOCOL.md` for the original envelope.

## Design goals

1. LAN audio should play in order, with bounded waiting when UDP reorders or loses packets.
2. A random 32-bit session number alone should not authorize new UDP receiver registrations on modern clients.
3. Old receivers should still connect and work. New receivers should degrade gracefully when talking to older servers.
4. Protocol changes must be measurable, testable, and fail closed on malformed messages.

## Handshake

TCP framing remains unchanged: `"ASR2" | version=2:u16le | type:u8 | flags:u8 | len:u32le | payload`.

- Server sends `Hello` as before.
- Client sends `Start` with flags `0x01` for TCP audio and/or `0x02` for **extended UDP registration**.
- When the server sees flag `0x02`, it sends `Started` carrying `session_id:u32le | registration_cookie:12 bytes` (16 bytes total). The cookie is sampled from a cryptographically secure OS-backed RNG through Rust `rand`.
- A legacy `Started` always contains exactly `session_id:u32le` (4 bytes).
- Extended client sends `session_id | registration_cookie` every second over UDP for registration/refresh. Legacy client sends 4-byte session ID. A modern server checks the length and the exact cookie when present.
- An ASR2 server that does not understand flag `0x02` ignores it and sends the original 4-byte response. The new Rust and Android clients accept this.
- A server only accepts UDP registration from the **same source IP** as the TCP control session (it may have a different UDP port).

The audio datagram format remains `session_id:u32le | sequence:u32le | PCM payload`. TCP `Audio` messages remain `sequence:u32le | PCM`. No changes to existing encoded audio.

## Reordering and latency

Both Rust and Android use an 8-packet holding window, and attempt to resolve a gap within roughly 20ms. If a missing packet does not arrive in time, playback continues with the earliest available packet. Missing packets are counted as *loss only when the gap is skipped*, not when it is first seen. Late or duplicate packets are discarded; sequence arithmetic is unsigned and wrap-safe. The window has a hard bound, so a burst of reordering cannot grow without limit.

This scheme does **not** do packet-loss concealment, forward error correction, adaptive clock drift correction, or synchronized multiroom playback. A missing sample can still cause an audible click. Reliable TCP mode remains available if UDP delivery is poor.

## Security model (important)

The 96-bit registration cookie helps prevent **blind UDP session hijacking/redirection**, but it is sent in plaintext and only protects UDP registration, not audio contents. It is **not encryption or authenticated streaming**. On-path observers and anyone who can sniff the local network may still see audio and metadata. The 32-bit session ID remains visible on audio datagrams. Never forward this raw service directly onto the internet, especially on untrusted networks. Run behind a trusted LAN or VPN until an authenticated encrypted transport with pairing is implemented and independently reviewed.

Existing unextended peers use the 4-byte legacy token, so that mode has weaker registration protections. The listener cannot safely remove it while retaining compatibility.

## Interoperability matrix

| Client | Server | Result |
|---|---|---|
| New Rust or Android | New Rust | 16-byte extended registration (preferred) |
| New Rust or Android | Old ASR2 | 4-byte legacy fallback |
| Old ASR2 | New Rust | 4-byte legacy registration |
| TCP audio (old or new) | Old or new ASR2 | No UDP registration required |

## Next incompatible major protocol version (design, not implemented)

To match leading modern streaming products, plan a separate v3 protocol with:
- Mutual authentication from out-of-band device pairing, authenticated key exchange, and end-to-end AEAD encryption;
- Feature negotiation with mandatory/optional capability bits;
- Opus or LC3 codec selection for low bandwidth plus loss recovery and FEC;
- Audio timestamps and clock synchronization (required for multi-room playback);
- Channel layout negotiation, sample format descriptions and stable audio device IDs;
- Rate adaptation, latency targets and buffer telemetry;
- Explicit anti-replay, retransmission/FEC strategy, and congestion control;
- Complete migration and downgrade-attack protections.

**Do not** market those planned features as implemented.

## Tests

`cargo test -p ash-core` validates frame compatibility, packet ordering, duplicate rejection, sequence wrap, TCP/UDP loopback, and rejection of 4-byte registrations for extended sessions. `cd android && gradle testDebugUnitTest` exercises the Kotlin packet-reordering logic. The UI/OS audio code still needs hands-on testing on Linux, Windows, macOS and Android hardware.
