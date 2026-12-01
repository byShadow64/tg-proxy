use std::{io, net::Ipv4Addr, sync::Arc, time::Duration};

use futures_util::{SinkExt, StreamExt};
use rcgen::generate_simple_self_signed;
use tgproxy_helper::{
    Admission, FramePhase, PrivateToken, read_frame, serve_private_tls, write_frame,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, duplex},
    net::{TcpListener, TcpStream},
    time::timeout,
};
use tokio_rustls::{
    TlsAcceptor, TlsConnector,
    rustls::{
        ClientConfig, RootCertStore, ServerConfig,
        pki_types::{PrivatePkcs8KeyDer, ServerName},
    },
};
use tokio_tungstenite::{
    accept_hdr_async,
    tungstenite::{
        Message,
        handshake::server::{ErrorResponse, Request, Response},
        http::{
            HeaderValue,
            header::{ORIGIN, SEC_WEBSOCKET_PROTOCOL},
        },
    },
};

const TOKEN: &str = "local private TLS integration fixture";
const WAIT: Duration = Duration::from_secs(3);

fn tls() -> (TlsConnector, TlsAcceptor) {
    let cert = generate_simple_self_signed(vec!["localhost".to_owned()]).unwrap();
    let key = PrivatePkcs8KeyDer::from(cert.signing_key.serialize_der()).into();
    let der = cert.cert.der().clone();
    let server = ServerConfig::builder()
        .with_no_client_auth()
        .with_single_cert(vec![der.clone()], key)
        .unwrap();
    let mut trusted = RootCertStore::empty();
    trusted.add(der).unwrap();
    let client = ClientConfig::builder()
        .with_root_certificates(trusted)
        .with_no_client_auth();
    (Arc::new(client).into(), Arc::new(server).into())
}

// Tungstenite fixes the callback's error response type in its public API.
#[expect(clippy::result_large_err)]
fn select_binary(request: &Request, mut response: Response) -> Result<Response, ErrorResponse> {
    assert_eq!(request.uri().path(), "/apiws");
    assert_eq!(request.headers()[ORIGIN], "https://web.telegram.org");
    assert_eq!(request.headers()[SEC_WEBSOCKET_PROTOCOL], "binary");
    response
        .headers_mut()
        .insert(SEC_WEBSOCKET_PROTOCOL, HeaderValue::from_static("binary"));
    Ok(response)
}

#[tokio::test]
async fn authenticated_helper_relays_binary_messages_over_real_tls() {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let endpoint = listener.local_addr().unwrap();
    let (tls_client, tls_server) = tls();
    let server = tokio::spawn(async move {
        let (socket, _) = listener.accept().await.unwrap();
        let (ws_client, ws_server) = duplex(4096);
        let accept_ws = tokio::spawn(async move {
            let mut socket = accept_hdr_async(ws_server, select_binary).await.unwrap();
            let msg = socket.next().await.unwrap().unwrap();
            assert_eq!(msg, Message::Binary(vec![1, 0, 0xff].into()));
            socket
                .send(Message::Binary(vec![9, 0xff, 2].into()))
                .await
                .unwrap();
            socket.close(None).await.unwrap();
        });
        serve_private_tls(
            &Admission::default(),
            socket,
            tls_server,
            Arc::new(PrivateToken::new(TOKEN).unwrap()),
            |route| {
                assert_eq!(route.domain(), "kws2-1.web.telegram.org");
                async { Ok(ws_client) }
            },
        )
        .unwrap()
        .await
        .unwrap();
        accept_ws.await.unwrap();
    });

    timeout(WAIT, async {
        let socket = TcpStream::connect(endpoint).await.unwrap();
        let name = ServerName::try_from("localhost").unwrap();
        let mut client = tls_client.connect(name, socket).await.unwrap();
        write_frame(&mut client, TOKEN.as_bytes(), WAIT)
            .await
            .unwrap();
        write_frame(&mut client, b"KWS2-1.WEB.TELEGRAM.ORG", WAIT)
            .await
            .unwrap();
        let ready = read_frame(&mut client, FramePhase::Data, WAIT)
            .await
            .unwrap();
        assert_eq!(ready, b"OK");
        write_frame(&mut client, &[1, 0, 0xff], WAIT).await.unwrap();
        let reply = read_frame(&mut client, FramePhase::Data, WAIT)
            .await
            .unwrap();
        assert_eq!(reply, [9, 0xff, 2]);
        server.await.unwrap();
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn invalid_token_and_invalid_route_do_not_open_an_upstream() {
    for (token, route, expected) in [
        ("bad token", None, b"NO".as_slice()),
        (TOKEN, Some("kws1.web.telegram.org:443"), b"NO".as_slice()),
        (TOKEN, Some("zws2.web.telegram.org"), b"NO".as_slice()),
        ("TGPAIR1", None, b"PAIR_NO".as_slice()),
    ] {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let endpoint = listener.local_addr().unwrap();
        let (tls_client, tls_server) = tls();
        let server = tokio::spawn(async move {
            let (socket, _) = listener.accept().await.unwrap();
            serve_private_tls(
                &Admission::default(),
                socket,
                tls_server,
                Arc::new(PrivateToken::new(TOKEN).unwrap()),
                |_| -> std::future::Ready<io::Result<tokio::io::DuplexStream>> {
                    panic!("invalid authentication must never invoke upstream dialing");
                },
            )
            .unwrap()
            .await
            .unwrap();
        });
        let socket = TcpStream::connect(endpoint).await.unwrap();
        let name = ServerName::try_from("localhost").unwrap();
        let mut client = timeout(WAIT, tls_client.connect(name, socket))
            .await
            .unwrap()
            .unwrap();
        write_frame(&mut client, token.as_bytes(), WAIT)
            .await
            .unwrap();
        if let Some(route) = route {
            write_frame(&mut client, route.as_bytes(), WAIT)
                .await
                .unwrap();
        }
        let response = read_frame(&mut client, FramePhase::Token, WAIT)
            .await
            .unwrap();
        assert_eq!(response, expected);
        timeout(WAIT, server).await.unwrap().unwrap();
    }
}

#[tokio::test]
async fn redirects_are_rejected_after_one_upstream_handshake() {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let endpoint = listener.local_addr().unwrap();
    let (tls_client, tls_server) = tls();
    let server = tokio::spawn(async move {
        let (socket, _) = listener.accept().await.unwrap();
        let (ws_client, mut ws_server) = duplex(4096);
        let redirect = tokio::spawn(async move {
            let mut request = Vec::new();
            while !request.ends_with(b"\r\n\r\n") {
                assert!(request.len() < 2048);
                request.push(ws_server.read_u8().await.unwrap());
            }
            ws_server
                .write_all(b"HTTP/1.1 302 Found\r\nLocation: https://example.invalid/\r\nContent-Length: 0\r\n\r\n")
                .await
                .unwrap();
        });
        let result = serve_private_tls(
            &Admission::default(),
            socket,
            tls_server,
            Arc::new(PrivateToken::new(TOKEN).unwrap()),
            |_| async { Ok(ws_client) },
        )
        .unwrap()
        .await;
        redirect.await.unwrap();
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::ConnectionAborted);
    });
    let socket = TcpStream::connect(endpoint).await.unwrap();
    let name = ServerName::try_from("localhost").unwrap();
    let mut client = timeout(WAIT, tls_client.connect(name, socket))
        .await
        .unwrap()
        .unwrap();
    write_frame(&mut client, TOKEN.as_bytes(), WAIT)
        .await
        .unwrap();
    write_frame(&mut client, b"kws1.web.telegram.org", WAIT)
        .await
        .unwrap();
    let response = read_frame(&mut client, FramePhase::Token, WAIT)
        .await
        .unwrap_err();
    assert_eq!(response.kind(), io::ErrorKind::UnexpectedEof);
    timeout(WAIT, server).await.unwrap().unwrap();
}

#[tokio::test]
async fn reservations_apply_before_tls_and_release_on_cancellation() {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let endpoint = listener.local_addr().unwrap();
    let admission = Admission::default();
    let (unused_connector, acceptor) = tls();
    drop(unused_connector);
    let token = Arc::new(PrivateToken::new(TOKEN).unwrap());
    let mut pending = Vec::new();
    for _ in 0..32 {
        let client = TcpStream::connect(endpoint).await.unwrap();
        let (server, _) = listener.accept().await.unwrap();
        let session =
            serve_private_tls(&admission, server, acceptor.clone(), token.clone(), |_| {
                std::future::ready(Err::<tokio::io::DuplexStream, _>(
                    io::ErrorKind::Other.into(),
                ))
            });
        pending.push((client, session.unwrap()));
    }
    let _client = TcpStream::connect(endpoint).await.unwrap();
    let (server, _) = listener.accept().await.unwrap();
    let extra = serve_private_tls(&admission, server, acceptor, token, |_| {
        std::future::ready(Err::<tokio::io::DuplexStream, _>(
            io::ErrorKind::Other.into(),
        ))
    });
    assert!(matches!(extra, Err(error) if error.kind() == io::ErrorKind::ConnectionRefused));
    drop(pending.pop());
    assert!(admission.try_acquire(Ipv4Addr::LOCALHOST.into()).is_some());
}
