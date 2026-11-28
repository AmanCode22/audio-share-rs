# ASR2 — Audio Share Rust wire protocol (v2)

Two channels between host and players, mirroring the original project's
proven split but with self-describing, endian-safe framing. All integers
are **little endian**.

- **TCP** (control; optionally audio): frame stream
- **UDP** (audio): datagrams

## TCP frame

```
offset  size  field
0       4     magic = "ASR2"
4       2     version (u16) = 2
6       1     frame type
7       1     flags
8       4     payload length (u32)
12      n     payload
```

Header is 12 bytes; max payload 4 MiB.

### Frame types

| type | name | direction | payload |
|---|---|---|---|
| 1 | `Hello` | server → client | audio format + block ms + name (below) |
| 2 | `Start` | client → server | empty; bit 0 = TCP audio, bit 1 = extended UDP registration |
| 3 | `Started` | server → client | `session` u32; plus 12-byte cookie when bit 1 requested |
| 4 | `Audio` | server → client (TCP mode) | `seq` u32 + PCM bytes |
| 5 | `Ping` | server → client | server-clock timestamp u64 |
| 6 | `Pong` | client → server | echoed timestamp u64 |
| 7 | `Stats` | client → server, echoed back | client-clock timestamp u64 (echo = RTT probe; also counts as keep-alive) |
| 8 | `Stop` | either | empty (graceful end) |

### `Hello` payload

```
0   2  encoding: 0 = s16le, 1 = f32le
2   2  channels (u16)
4   4  sample rate (u32)
8   2  block_ms (u16)
10  2  name length (u16)
12  n  server name (UTF-8, ≤ 64 bytes)
```

## UDP

Client → server (registration + keep-alive, every 1 s):

```
session u32 [| registration_cookie:12 bytes when extended]
```

Server → client (audio):

```
session u32 | seq u32 | PCM...
```

Audio PCM is segmented into up to 1200-byte chunks to reduce IPv6/VPN
fragmentation and is snapped to
sample-frame boundaries. `seq` counts segments and is used for loss
accounting. The client must send its token from the socket it will receive
on; the server refreshes the endpoint on every datagram.

## Handshake sequence

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Server

    C->>S: TCP connect
    S-->>C: Hello (format, block_ms, name)
    C->>S: Start (flags: tcp_data?, extended-registration?)
    S-->>C: Started (session token)
    par
        loop every 3 s
            S->>C: Ping (timestamp)
            C->>S: Pong (echo)
        end
        and
            C->>S: UDP session token (1 s keep-alive)
            S-->>C: UDP audio datagrams
        end
    opt either side stops
        C->>S: Stop
    end
```

## Semantics

- New clients use a 12-byte random cookie for UDP registration, while
  older ASR2 clients keep using the original 4-byte session ID. See
  [the compatible 2.1 extension](PROTOCOL_V2_1.md). The cookie is **not encryption**.
- The server pings every 3 s and drops a peer after 12 s of silence.
- PCM is always interleaved, little endian, in the negotiated encoding.
- TCP-data mode is byte-equivalent to UDP mode (same seq numbering);
  clients buffer identically, so mode is a pure transport choice.
- The server fills silence while the capture source is quiet, keeping
  client jitter buffers stable across pauses.
