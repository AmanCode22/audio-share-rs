//! Regression: UDP packets from adjacent capture blocks must not reuse
//! sequence numbers, and port=0 must select a shared TCP/UDP port.
use std::sync::Arc;
use std::time::Duration;

use ash_core::capture::SourceSelection;
use ash_core::protocol::{self, Encoding, Frame, FrameType};
use ash_core::server::{ServerConfig, ServerHandle};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpStream, UdpSocket};

async fn next_frame(stream: &mut TcpStream) -> Frame {
    let mut header = [0u8; Frame::HEADER_LEN];
    stream.read_exact(&mut header).await.unwrap();
    let n = u32::from_le_bytes(header[8..12].try_into().unwrap()) as usize;
    assert!(n < 4096, "unexpected control message size {n}");
    let mut frame = header.to_vec();
    frame.resize(Frame::HEADER_LEN + n, 0);
    stream
        .read_exact(&mut frame[Frame::HEADER_LEN..])
        .await
        .unwrap();
    Frame::decode(&frame).unwrap().0
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn ephemeral_port_and_packet_sequence() {
    let mut server = ServerHandle::start(ServerConfig {
        host: "127.0.0.1".parse().unwrap(),
        port: 0, // BOTH protocols must use the chosen TCP port
        source: SourceSelection::Sine {
            sample_rate: 48_000,
            channels: 2,
        },
        encoding: Encoding::S16Le,
        block_ms: 20,
        name: "sequence-test".into(),
        mdns: false,
    })
    .await
    .expect("start server");
    let port = server.stats().port;
    assert_ne!(port, 0);
    let mut stream = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    assert_eq!(next_frame(&mut stream).await.ftype, FrameType::Hello);
    stream
        .write_all(&protocol::start_frame(false).encode())
        .await
        .unwrap();
    let started = next_frame(&mut stream).await;
    assert_eq!(started.ftype, FrameType::Started);
    let session = u32::from_le_bytes(started.payload[..4].try_into().unwrap());
    let udp = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    // Started is written before the peer becomes visible to the data pump.
    // Registration may race session insertion; a real client retries every
    // second, so exercise the same keep-alive behaviour in the test.
    let registration = Arc::clone(&udp);
    let keepalive = tokio::spawn(async move {
        for _ in 0..35 {
            let _ = registration
                .send_to(&session.to_le_bytes(), ("127.0.0.1", port))
                .await;
            tokio::time::sleep(Duration::from_millis(150)).await;
        }
    });
    let mut buf = [0u8; 2048];
    let mut prev = None;
    for _ in 0..40 {
        let (n, _) = tokio::time::timeout(Duration::from_secs(3), udp.recv_from(&mut buf))
            .await
            .expect("UDP packet timed out")
            .expect("UDP packet receive");
        let (got_session, seq, pcm) = protocol::parse_udp_audio(&buf[..n]).unwrap();
        assert_eq!(got_session, session);
        assert!(!pcm.is_empty());
        if let Some(last) = prev {
            let diff = seq.wrapping_sub(last);
            assert!(
                diff > 0 && diff < 8192,
                "duplicate or reversed sequence {last} -> {seq}"
            );
        }
        prev = Some(seq);
    }
    keepalive.abort();
    server.stop().await;
}
