//! Backwards-compatible ASR2 UDP registration extension integration test.
use std::time::Duration;

use ash_core::capture::SourceSelection;
use ash_core::protocol::{self, Encoding, Frame, FrameType};
use ash_core::server::{ServerConfig, ServerHandle};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpStream, UdpSocket};

async fn read_frame(stream: &mut TcpStream) -> Frame {
    let mut header = [0u8; Frame::HEADER_LEN];
    stream.read_exact(&mut header).await.unwrap();
    let len = u32::from_le_bytes(header[8..12].try_into().unwrap()) as usize;
    assert!(len < 4096);
    let mut buf = header.to_vec();
    buf.resize(Frame::HEADER_LEN + len, 0);
    stream
        .read_exact(&mut buf[Frame::HEADER_LEN..])
        .await
        .unwrap();
    Frame::decode(&buf).unwrap().0
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn rejects_short_registration_for_enhanced_client() {
    let mut server = ServerHandle::start(ServerConfig {
        host: "127.0.0.1".parse().unwrap(),
        port: 0,
        source: SourceSelection::Sine {
            sample_rate: 48000,
            channels: 2,
        },
        encoding: Encoding::S16Le,
        block_ms: 20,
        name: "cookie-test".into(),
        mdns: false,
    })
    .await
    .unwrap();
    let port = server.stats().port;
    let mut tcp = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    assert_eq!(read_frame(&mut tcp).await.ftype, FrameType::Hello);
    tcp.write_all(&protocol::start_frame_extended(false).encode())
        .await
        .unwrap();
    let started = read_frame(&mut tcp).await;
    assert_eq!(started.ftype, FrameType::Started);
    let (session, cookie) = protocol::parse_started_session(&started.payload).unwrap();
    assert!(cookie.is_some());

    let udp = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    udp.send_to(&session.to_le_bytes(), ("127.0.0.1", port))
        .await
        .unwrap();
    let mut buf = [0u8; 2048];
    assert!(
        tokio::time::timeout(Duration::from_millis(250), udp.recv_from(&mut buf))
            .await
            .is_err(),
        "unprotected 4-byte registration was accepted for an enhanced peer"
    );
    let token = protocol::udp_registration_payload(session, cookie.as_ref());
    let mut received = false;
    for _ in 0..10 {
        udp.send_to(&token, ("127.0.0.1", port)).await.unwrap();
        if let Ok(Ok((n, _))) =
            tokio::time::timeout(Duration::from_millis(200), udp.recv_from(&mut buf)).await
        {
            let (sid, _seq, pcm) = protocol::parse_udp_audio(&buf[..n]).unwrap();
            assert_eq!(sid, session);
            assert!(!pcm.is_empty());
            received = true;
            break;
        }
    }
    assert!(
        received,
        "registration was not accepted with the correct cookie"
    );
    server.stop().await;
}
