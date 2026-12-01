#![cfg(windows)]

use std::io::{self, Read};
use std::net::{Ipv4Addr, SocketAddr, TcpStream};
use std::sync::{Arc, Mutex, mpsc};
use std::thread;
use std::time::{Duration, Instant};

use tgproxy_core::ProxyConfig;
use tgproxy_windows::WindowsProxy;

const WAIT: Duration = Duration::from_secs(8);

fn config(port: u16) -> ProxyConfig {
    ProxyConfig::telegram_direct(SocketAddr::from((Ipv4Addr::LOCALHOST, port)), [0x5a; 16]).unwrap()
}

fn local_client(address: SocketAddr) -> TcpStream {
    let client = TcpStream::connect_timeout(&address, WAIT).unwrap();
    client.set_read_timeout(Some(WAIT)).unwrap();
    client
}

fn wait_until(predicate: impl Fn() -> bool) {
    let deadline = Instant::now() + WAIT;
    while !predicate() {
        assert!(Instant::now() < deadline, "worker state did not settle");
        thread::sleep(Duration::from_millis(10));
    }
}

fn assert_closed(mut client: TcpStream) {
    match client.read(&mut [0]) {
        Ok(0) => {}
        Err(error)
            if matches!(
                error.kind(),
                io::ErrorKind::ConnectionReset | io::ErrorKind::ConnectionAborted
            ) => {}
        other => panic!("expected a closed proxy connection, got {other:?}"),
    }
}

#[test]
fn collision_does_not_replace_a_ready_worker_and_port_can_be_restarted() {
    let old = WindowsProxy::start(config(0)).unwrap();
    let address = old.local_addr();
    assert!(old.is_ready());
    assert_eq!(address.ip(), Ipv4Addr::LOCALHOST);
    assert_ne!(address.port(), 0);

    let conflict = WindowsProxy::start(config(address.port()))
        .err()
        .expect("the listener is already bound");
    assert_eq!(conflict.kind(), io::ErrorKind::AddrInUse);
    assert!(old.is_ready());

    let client = local_client(address);
    wait_until(|| old.snapshot().active == 1);
    old.stop().unwrap();
    old.stop().unwrap();
    assert!(!old.is_ready());
    assert_eq!(old.snapshot().active, 0);
    assert_closed(client);

    let current = WindowsProxy::start(config(address.port())).unwrap();
    assert_eq!(current.local_addr(), address);
    let client = local_client(current.local_addr());
    wait_until(|| current.snapshot().active == 1);
    assert!(!old.network_changed());
    old.stop().unwrap();
    assert!(current.is_ready());
    current.stop().unwrap();
    assert_closed(client);
}

#[test]
fn network_change_retires_sessions_without_rebinding_and_drop_disconnects() {
    let proxy = WindowsProxy::start(config(0)).unwrap();
    let address = proxy.local_addr();
    let prior = local_client(address);
    wait_until(|| proxy.snapshot().active == 1);

    assert!(proxy.network_changed());
    assert_closed(prior);
    wait_until(|| proxy.snapshot().active == 0);
    assert!(proxy.is_ready());

    let accepted = local_client(address);
    wait_until(|| proxy.snapshot().accepted == 2 && proxy.snapshot().active == 1);
    drop(proxy);
    assert_closed(accepted);
}

#[test]
fn concurrent_stop_is_bounded_even_while_an_owner_lookup_is_running() {
    let (release, gate) = mpsc::channel::<()>();
    let (entered, observed) = mpsc::sync_channel(1);
    let (exited, returned) = mpsc::sync_channel(1);
    let gate = Mutex::new(gate);
    let cfg = config(0).with_client_policy(move |_, _| {
        let _ = entered.try_send(());
        let _ = gate.lock().unwrap().recv_timeout(WAIT);
        let _ = exited.try_send(());
        false
    });
    let proxy = Arc::new(WindowsProxy::start(cfg).unwrap());
    let client = local_client(proxy.local_addr());
    observed.recv_timeout(WAIT).unwrap();

    let another = Arc::clone(&proxy);
    let started = Instant::now();
    let stop = thread::spawn(move || another.stop());
    proxy.stop().unwrap();
    stop.join().unwrap().unwrap();
    assert!(started.elapsed() < Duration::from_secs(6));
    assert!(!proxy.is_ready());
    assert_eq!(proxy.snapshot().active, 0);
    assert_closed(client);

    assert!(matches!(
        returned.try_recv(),
        Err(mpsc::TryRecvError::Empty)
    ));
    release.send(()).unwrap();
    returned.recv_timeout(WAIT).unwrap();
}
