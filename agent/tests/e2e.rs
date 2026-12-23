use heylink::{
    config::PeerStore,
    crypto::Identity,
    handshake::{handshake_initiator, handshake_responder},
    transfer::{self, ReceiveContext},
    util,
    wire::Connection,
};
use std::{
    fs,
    net::{TcpListener, TcpStream},
    sync::mpsc,
    thread,
};

#[test]
fn pair_encrypt_and_transfer() -> anyhow::Result<()> {
    let listener = TcpListener::bind("127.0.0.1:0")?;
    let addr = listener.local_addr()?;
    let base = std::env::temp_dir().join(format!("heylink-test-{}", util::random_hex(4)));
    let dest = base.join("dest");
    let parts = base.join("parts");
    fs::create_dir_all(&dest)?;
    fs::create_dir_all(&parts)?;

    let dest_thread = dest.clone();
    let parts_thread = parts.clone();

    let responder = thread::spawn(move || -> anyhow::Result<()> {
        let (stream, _) = listener.accept()?;
        let mut conn = Connection::new(stream)?;
        let identity = Identity::generate("responder")?;
        let mut store = PeerStore::default();
        let mut confirm = |_pin: &str| true;
        handshake_responder(
            &mut conn,
            &identity,
            "responder",
            &mut store,
            true,
            &mut confirm,
            None,
        )?;
        assert_eq!(store.peers.len(), 1);

        let (mut reader, mut writer) = conn.split();
        let (tx, rx) = mpsc::channel();
        let writer_thread = thread::spawn(move || -> anyhow::Result<()> {
            while let Ok(value) = rx.recv() {
                writer.write_json(&value)?;
            }
            Ok(())
        });

        let frame = reader.read_frame()?;
        let offer: serde_json::Value = serde_json::from_slice(&frame.payload)?;
        let ctx = ReceiveContext {
            dest_dir: dest_thread,
            parts_dir: parts_thread,
        };
        transfer::receive_file(&mut reader, &tx, &offer, &ctx)?;
        drop(tx);
        writer_thread.join().unwrap()?;
        Ok(())
    });

    let identity = Identity::generate("initiator")?;
    let mut conn = Connection::new(TcpStream::connect(addr)?)?;
    let store = PeerStore::default();
    let mut confirm = |_pin: &str| true;
    handshake_initiator(&mut conn, &identity, "initiator", &store, &mut confirm, None)?;

    let source = base.join("hello.txt");
    fs::write(&source, b"hello heylink")?;
    let (mut reader, mut writer) = conn.split();
    transfer::send_file(&mut writer, &mut reader, &source, "hello.txt")?;

    responder.join().unwrap()?;
    assert_eq!(fs::read(dest.join("hello.txt"))?, b"hello heylink");
    fs::remove_dir_all(&base).ok();
    Ok(())
}

#[test]
fn qr_token_pairs_without_pin() -> anyhow::Result<()> {
    let listener = TcpListener::bind("127.0.0.1:0")?;
    let addr = listener.local_addr()?;
    let token = "0123456789abcdef0123456789abcdef".to_string();
    let token_for_thread = token.clone();

    let responder = thread::spawn(move || -> anyhow::Result<()> {
        let (stream, _) = listener.accept()?;
        let mut conn = Connection::new(stream)?;
        let identity = Identity::generate("responder")?;
        let mut store = PeerStore::default();
        let mut confirm = |_pin: &str| panic!("PIN prompt must not appear for QR pairing");
        handshake_responder(
            &mut conn,
            &identity,
            "responder",
            &mut store,
            true,
            &mut confirm,
            Some(&token_for_thread),
        )?;
        assert_eq!(store.peers.len(), 1);
        Ok(())
    });

    let identity = Identity::generate("initiator")?;
    let mut conn = Connection::new(TcpStream::connect(addr)?)?;
    let store = PeerStore::default();
    let mut confirm = |_pin: &str| panic!("PIN prompt must not appear for QR pairing");
    handshake_initiator(
        &mut conn,
        &identity,
        "initiator",
        &store,
        &mut confirm,
        Some(&token),
    )?;
    responder.join().unwrap()?;
    Ok(())
}

#[test]
fn qr_token_mismatch_is_rejected() -> anyhow::Result<()> {
    let listener = TcpListener::bind("127.0.0.1:0")?;
    let addr = listener.local_addr()?;
    let good = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".to_string();

    let responder = thread::spawn(move || -> bool {
        let (stream, _) = listener.accept().unwrap();
        let mut conn = Connection::new(stream).unwrap();
        let identity = Identity::generate("responder").unwrap();
        let mut store = PeerStore::default();
        let mut confirm = |_pin: &str| panic!("PIN prompt must not appear for QR pairing");
        handshake_responder(
            &mut conn,
            &identity,
            "responder",
            &mut store,
            true,
            &mut confirm,
            Some(&good),
        )
        .is_ok()
    });

    let identity = Identity::generate("initiator")?;
    let mut conn = Connection::new(TcpStream::connect(addr)?)?;
    let store = PeerStore::default();
    let mut confirm = |_pin: &str| true;
    let result = handshake_initiator(
        &mut conn,
        &identity,
        "initiator",
        &store,
        &mut confirm,
        Some("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),
    );
    assert!(result.is_err());
    assert!(!responder.join().unwrap());
    Ok(())
}
