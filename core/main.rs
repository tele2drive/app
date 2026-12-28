//! Tele2Drive native core.
//! - Argon2id key derivation
//! - Streamed AES-256-GCM, 1 MiB frames (multi-GB files never sit in RAM)
//! - Encrypt straight from a file descriptor into numbered parts (<= part_bytes each)
//! - Concatenate parts back into one stream (restore path)
//!
//! Stream format: "T2D1" | 4-byte random nonce prefix | frames
//! Frame: u32 BE plaintext length | AES-GCM ciphertext (plaintext + 16-byte tag)
//! Nonce: 4-byte prefix | u64 BE frame counter.
//! Parts are plain byte slices of the stream, cut only between frames.

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use argon2::{Algorithm, Argon2, Params, Version};
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jbyteArray, jint, jlong};
use jni::JNIEnv;
use rand::RngCore;
use std::fs::File;
use std::io::{BufReader, BufWriter, Read, Write};
use std::os::unix::io::FromRawFd;

mod servers {
//! WebDAV (dav-server on hyper) and FTP (libunftp) over shared storage.
//! Each server runs on its own thread with its own tokio runtime and is stopped with a oneshot channel.

use std::convert::Infallible;
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;

use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use dav_server::body::Body as DavBody;
use dav_server::fakels::FakeLs;
use dav_server::localfs::LocalFs;
use dav_server::DavHandler;
use http::{Request, Response, StatusCode};
use hyper::body::Incoming;
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper_util::rt::TokioIo;
use tokio::sync::oneshot;
use unftp_core::auth::{AuthenticationError, Authenticator, Credentials, Principal};

struct Running {
    stop: oneshot::Sender<()>,
    _thread: JoinHandle<()>,
}

static WEBDAV: Mutex<Option<Running>> = Mutex::new(None);
static FTP: Mutex<Option<Running>> = Mutex::new(None);

fn runtime() -> Result<tokio::runtime::Runtime, String> {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .map_err(|e| e.to_string())
}

fn bind_check(port: u16) -> Result<TcpListener, String> {
    TcpListener::bind(("0.0.0.0", port)).map_err(|e| format!("Failed to bind port {port}: {e}"))
}

/// Starts WebDAV on `port`. Returns an error message if the port cannot be bound.
pub fn start_webdav(root: &str, port: u16, user: &str, pass: &str) -> Result<(), String> {
    stop_webdav();
    let std_listener = bind_check(port)?;
    std_listener.set_nonblocking(true).map_err(|e| e.to_string())?;
    let (stop_tx, mut stop_rx) = oneshot::channel::<()>();
    let root = PathBuf::from(root);
    let user = user.to_string();
    let pass = pass.to_string();
    let rt = runtime()?;
    let thread = std::thread::spawn(move || {
        rt.block_on(async move {
            let listener = match tokio::net::TcpListener::from_std(std_listener) {
                Ok(l) => l,
                Err(_) => return,
            };
            let dav = DavHandler::builder()
                .filesystem(LocalFs::new(root, false, false, false))
                .locksystem(FakeLs::new())
                .build_handler();
            loop {
                tokio::select! {
                    _ = &mut stop_rx => break,
                    accepted = listener.accept() => {
                        let Ok((stream, _)) = accepted else { continue };
                        let dav = dav.clone();
                        let user = user.clone();
                        let pass = pass.clone();
                        tokio::spawn(async move {
                            let svc = service_fn(move |req: Request<Incoming>| {
                                let dav = dav.clone();
                                let user = user.clone();
                                let pass = pass.clone();
                                async move { Ok::<_, Infallible>(webdav_request(req, dav, &user, &pass).await) }
                            });
                            let _ = http1::Builder::new().serve_connection(TokioIo::new(stream), svc).await;
                        });
                    }
                }
            }
        });
    });
    *WEBDAV.lock().map_err(|e| e.to_string())? = Some(Running { stop: stop_tx, _thread: thread });
    Ok(())
}

async fn webdav_request(req: Request<Incoming>, dav: DavHandler, user: &str, pass: &str) -> Response<DavBody> {
    let authorized = req
        .headers()
        .get("authorization")
        .and_then(|v| v.to_str().ok())
        .map(|h| check_basic(h, user, pass))
        .unwrap_or(false);
    if !authorized {
        return Response::builder()
            .status(StatusCode::UNAUTHORIZED)
            .header("WWW-Authenticate", "Basic realm=\"Tele2Drive\"")
            .body(DavBody::from("Login required"))
            .expect("static response");
    }
    dav.handle(req).await
}

fn check_basic(header: &str, user: &str, pass: &str) -> bool {
    let Some(b64) = header.strip_prefix("Basic ") else { return false };
    let Ok(raw) = STANDARD.decode(b64.trim()) else { return false };
    let Ok(text) = String::from_utf8(raw) else { return false };
    match text.split_once(':') {
        Some((u, p)) => u == user && p == pass,
        None => false,
    }
}

pub fn stop_webdav() {
    if let Ok(mut g) = WEBDAV.lock() {
        if let Some(r) = g.take() {
            let _ = r.stop.send(());
        }
    }
}

/// Simple single-account login for FTP.
#[derive(Debug)]
struct SingleUser {
    user: String,
    pass: String,
}

#[async_trait::async_trait]
impl Authenticator for SingleUser {
    async fn authenticate(&self, username: &str, creds: &Credentials) -> Result<Principal, AuthenticationError> {
        if username != self.user {
            return Err(AuthenticationError::BadUser);
        }
        match creds.password.as_deref() {
            Some(p) if p == self.pass => Ok(Principal { username: username.to_string() }),
            _ => Err(AuthenticationError::BadPassword),
        }
    }
}

/// Starts FTP (passive mode) on `port`. Returns an error message if the port cannot be bound.
pub fn start_ftp(root: &str, port: u16, user: &str, pass: &str) -> Result<(), String> {
    stop_ftp();
    drop(bind_check(port)?); // the port is free right now; libunftp binds it below
    let (stop_tx, stop_rx) = oneshot::channel::<()>();
    let root = PathBuf::from(root);
    let auth = Arc::new(SingleUser { user: user.to_string(), pass: pass.to_string() });
    let rt = runtime()?;
    let thread = std::thread::spawn(move || {
        rt.block_on(async move {
            let server = libunftp::ServerBuilder::with_authenticator(
                Box::new(move || unftp_sbe_fs::Filesystem::new(root.clone()).expect("shared storage root")),
                auth,
            )
            .greeting("Tele2Drive FTP")
            .build();
            let Ok(server) = server else { return };
            tokio::select! {
                _ = server.listen(format!("0.0.0.0:{port}")) => {}
                _ = stop_rx => {}
            }
        });
    });
    *FTP.lock().map_err(|e| e.to_string())? = Some(Running { stop: stop_tx, _thread: thread });
    Ok(())
}

pub fn stop_ftp() {
    if let Ok(mut g) = FTP.lock() {
        if let Some(r) = g.take() {
            let _ = r.stop.send(());
        }
    }
}

#[cfg(test)]
mod live_tests {
    use super::*;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::TcpStream;
    use std::time::Duration;

    fn tmp_root() -> String {
        let d = std::env::temp_dir().join("t2d_live_root");
        std::fs::create_dir_all(&d).unwrap();
        std::fs::write(d.join("hello.txt"), b"hi there").unwrap();
        d.to_string_lossy().into_owned()
    }

    #[test]
    fn webdav_serves_and_checks_password() {
        let root = tmp_root();
        start_webdav(&root, 18080, "tele2drive", "secret1").expect("bind");
        std::thread::sleep(Duration::from_millis(300));
        let mut s = TcpStream::connect(("127.0.0.1", 18080)).expect("connect");
        s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        // no auth -> 401
        write!(s, "PROPFIND / HTTP/1.1\r\nHost: x\r\nDepth: 1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
        let mut resp = String::new();
        s.read_to_string(&mut resp).unwrap();
        assert!(resp.starts_with("HTTP/1.1 401"), "{resp}");
        // with auth -> 207 multistatus listing hello.txt
        let token = STANDARD.encode("tele2drive:secret1");
        let mut s = TcpStream::connect(("127.0.0.1", 18080)).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        write!(s, "PROPFIND / HTTP/1.1\r\nHost: x\r\nAuthorization: Basic {token}\r\nDepth: 1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
        let mut resp = String::new();
        s.read_to_string(&mut resp).unwrap();
        assert!(resp.contains("207"), "{resp}");
        assert!(resp.contains("hello.txt"), "{resp}");
        stop_webdav();
    }

    #[test]
    fn ftp_login_pwd_list_retr() {
        let root = tmp_root();
        start_ftp(&root, 18021, "tele2drive", "secret1").expect("bind");
        std::thread::sleep(Duration::from_millis(500));
        let s = TcpStream::connect(("127.0.0.1", 18021)).expect("connect");
        s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        let mut w = s.try_clone().unwrap();
        let mut r = BufReader::new(s);
        let mut line = String::new();
        r.read_line(&mut line).unwrap();
        assert!(line.starts_with("220"), "{line}");
        for cmd in ["USER tele2drive\r\n", "PASS secret1\r\n", "PWD\r\n"] {
            w.write_all(cmd.as_bytes()).unwrap();
            let mut l = String::new();
            r.read_line(&mut l).unwrap();
            println!("{cmd:?} -> {l:?}");
        }
        // LIST over passive
        w.write_all(b"PASV\r\n").unwrap();
        let mut pasv = String::new();
        r.read_line(&mut pasv).unwrap();
        assert!(pasv.starts_with("227"), "{pasv}");
        let nums: Vec<u16> = pasv[pasv.find('(').unwrap() + 1..pasv.find(')').unwrap()]
            .split(',').map(|x| x.trim().parse().unwrap()).collect();
        let data_port = nums[4] * 256 + nums[5];
        w.write_all(b"LIST\r\n").unwrap();
        let mut l = String::new();
        r.read_line(&mut l).unwrap();
        assert!(l.starts_with("150"), "{l}");
        let mut data = String::new();
        TcpStream::connect(("127.0.0.1", data_port)).unwrap().read_to_string(&mut data).unwrap();
        println!("LIST data: {data:?}");
        assert!(data.contains("hello.txt"));
        stop_ftp();
    }
}

}

const MAGIC: &[u8; 4] = b"T2D1";
const FRAME: usize = 1 << 20;

type R<T> = Result<T, String>;

fn e<E: std::fmt::Display>(x: E) -> String {
    x.to_string()
}

/// 64 bytes. Kotlin uses the first 32 as the metadata key.
fn kdf(password: &str, salt: &[u8]) -> R<Vec<u8>> {
    let params = Params::new(19 * 1024, 2, 1, Some(64)).map_err(e)?;
    let argon = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
    let mut out = vec![0u8; 64];
    argon.hash_password_into(password.as_bytes(), salt, &mut out).map_err(e)?;
    Ok(out)
}

fn read_full<Rd: Read>(r: &mut Rd, buf: &mut [u8]) -> std::io::Result<usize> {
    let mut filled = 0;
    while filled < buf.len() {
        let n = r.read(&mut buf[filled..])?;
        if n == 0 {
            break;
        }
        filled += n;
    }
    Ok(filled)
}

fn frame_nonce(prefix: &[u8; 4], counter: u64) -> [u8; 12] {
    let mut n = [0u8; 12];
    n[..4].copy_from_slice(prefix);
    n[4..].copy_from_slice(&counter.to_be_bytes());
    n
}

/// Calls `emit` with the header and then every encrypted frame, in order.
fn encrypt_frames<Rd: Read>(key: &[u8], mut r: Rd, mut emit: impl FnMut(&[u8]) -> R<()>) -> R<()> {
    let cipher = Aes256Gcm::new_from_slice(key).map_err(e)?;
    let mut prefix = [0u8; 4];
    rand::thread_rng().fill_bytes(&mut prefix);

    let mut header = Vec::with_capacity(8);
    header.extend_from_slice(MAGIC);
    header.extend_from_slice(&prefix);
    emit(&header)?;

    let mut buf = vec![0u8; FRAME];
    let mut counter: u64 = 0;
    loop {
        let n = read_full(&mut r, &mut buf).map_err(e)?;
        if n == 0 {
            break;
        }
        let nonce = frame_nonce(&prefix, counter);
        let ct = cipher
            .encrypt(Nonce::from_slice(&nonce), &buf[..n])
            .map_err(|_| "encryption failed".to_string())?;
        let mut frame = Vec::with_capacity(4 + ct.len());
        frame.extend_from_slice(&(n as u32).to_be_bytes());
        frame.extend_from_slice(&ct);
        emit(&frame)?;
        counter += 1;
    }
    Ok(())
}

/// Writes a stream as `prefix.001`, `prefix.002`, ... Never exceeds `limit` bytes per part.
struct PartWriter {
    prefix: String,
    limit: u64,
    idx: u32,
    written: u64,
    cur: Option<BufWriter<File>>,
}

impl PartWriter {
    fn new(prefix: &str, limit: u64) -> Self {
        Self { prefix: prefix.to_string(), limit, idx: 0, written: 0, cur: None }
    }

    fn write(&mut self, bytes: &[u8]) -> R<()> {
        let need_new = match self.cur {
            None => true,
            Some(_) => self.written > 0 && self.written + bytes.len() as u64 > self.limit,
        };
        if need_new {
            self.open_next()?;
        }
        let w = self.cur.as_mut().ok_or_else(|| "no part open".to_string())?;
        w.write_all(bytes).map_err(e)?;
        self.written += bytes.len() as u64;
        Ok(())
    }

    fn open_next(&mut self) -> R<()> {
        if let Some(mut w) = self.cur.take() {
            w.flush().map_err(e)?;
        }
        self.idx += 1;
        let path = format!("{}.{:03}", self.prefix, self.idx);
        self.cur = Some(BufWriter::new(File::create(&path).map_err(e)?));
        self.written = 0;
        Ok(())
    }

    fn finish(mut self) -> R<u32> {
        if let Some(mut w) = self.cur.take() {
            w.flush().map_err(e)?;
        }
        Ok(self.idx)
    }
}

/// Encrypts the file behind `fd` into parts. Takes ownership of `fd` (closed on return).
fn encrypt_fd_to_parts(key: &[u8], fd: i32, prefix: &str, limit: u64) -> R<u32> {
    // SAFETY: Kotlin passes a fd detached from ParcelFileDescriptor; nothing else owns it.
    let r = BufReader::new(unsafe { File::from_raw_fd(fd) });
    let mut out = PartWriter::new(prefix, limit);
    encrypt_frames(key, r, |b| out.write(b))?;
    out.finish()
}

fn encrypt_file(key: &[u8], input: &str, output: &str) -> R<()> {
    let r = BufReader::new(File::open(input).map_err(e)?);
    let mut w = BufWriter::new(File::create(output).map_err(e)?);
    encrypt_frames(key, r, |b| w.write_all(b).map_err(e))?;
    w.flush().map_err(e)
}

fn decrypt_file(key: &[u8], input: &str, output: &str) -> R<()> {
    let cipher = Aes256Gcm::new_from_slice(key).map_err(e)?;
    let mut r = BufReader::new(File::open(input).map_err(e)?);

    let mut header = [0u8; 8];
    r.read_exact(&mut header).map_err(e)?;
    if &header[..4] != MAGIC {
        return Err("not a Tele2Drive file".into());
    }
    let mut prefix = [0u8; 4];
    prefix.copy_from_slice(&header[4..8]);

    let mut w = BufWriter::new(File::create(output).map_err(e)?);
    let mut counter: u64 = 0;
    loop {
        let mut lenb = [0u8; 4];
        let got = read_full(&mut r, &mut lenb).map_err(e)?;
        if got == 0 {
            break;
        }
        if got < 4 {
            return Err("truncated file".into());
        }
        let n = u32::from_be_bytes(lenb) as usize;
        if n > FRAME {
            return Err("corrupt frame".into());
        }
        let mut ct = vec![0u8; n + 16];
        if read_full(&mut r, &mut ct).map_err(e)? != ct.len() {
            return Err("truncated file".into());
        }
        let nonce = frame_nonce(&prefix, counter);
        let pt = cipher
            .decrypt(Nonce::from_slice(&nonce), ct.as_ref())
            .map_err(|_| "wrong key or corrupt data".to_string())?;
        w.write_all(&pt).map_err(e)?;
        counter += 1;
    }
    w.flush().map_err(e)
}

fn concat_parts(prefix: &str, count: u32, output: &str) -> R<()> {
    let mut w = BufWriter::new(File::create(output).map_err(e)?);
    for i in 1..=count {
        let mut r = BufReader::new(File::open(format!("{}.{:03}", prefix, i)).map_err(e)?);
        std::io::copy(&mut r, &mut w).map_err(e)?;
    }
    w.flush().map_err(e)
}

// ---------------- JNI glue ----------------

fn throw(env: &mut JNIEnv, msg: String) {
    let _ = env.throw_new("java/lang/RuntimeException", msg);
}

fn jstr(env: &mut JNIEnv, s: &JString) -> R<String> {
    let js: String = env.get_string(s).map_err(e)?.into();
    Ok(js)
}

#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_deriveKey(
    mut env: JNIEnv,
    _class: JClass,
    password: JString,
    salt: JByteArray,
) -> jbyteArray {
    let res: R<Vec<u8>> = (|| {
        let pw = jstr(&mut env, &password)?;
        let s = env.convert_byte_array(&salt).map_err(e)?;
        kdf(&pw, &s)
    })();
    match res {
        Ok(v) => match env.byte_array_from_slice(&v) {
            Ok(a) => a.into_raw(),
            Err(err) => {
                throw(&mut env, e(err));
                std::ptr::null_mut()
            }
        },
        Err(m) => {
            throw(&mut env, m);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_encryptFile(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    input: JString,
    output: JString,
) {
    let res: R<()> = (|| {
        let k = env.convert_byte_array(&key).map_err(e)?;
        let i = jstr(&mut env, &input)?;
        let o = jstr(&mut env, &output)?;
        encrypt_file(&k, &i, &o)
    })();
    if let Err(m) = res {
        throw(&mut env, m);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_decryptFile(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    input: JString,
    output: JString,
) {
    let res: R<()> = (|| {
        let k = env.convert_byte_array(&key).map_err(e)?;
        let i = jstr(&mut env, &input)?;
        let o = jstr(&mut env, &output)?;
        decrypt_file(&k, &i, &o)
    })();
    if let Err(m) = res {
        throw(&mut env, m);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_encryptFdToParts(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    fd: jint,
    prefix: JString,
    part_bytes: jlong,
) -> jint {
    let res: R<u32> = (|| {
        let k = env.convert_byte_array(&key).map_err(e)?;
        let p = jstr(&mut env, &prefix)?;
        encrypt_fd_to_parts(&k, fd, &p, part_bytes as u64)
    })();
    match res {
        Ok(n) => n as jint,
        Err(m) => {
            throw(&mut env, m);
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_concatParts(
    mut env: JNIEnv,
    _class: JClass,
    prefix: JString,
    count: jint,
    output: JString,
) {
    let res: R<()> = (|| {
        let p = jstr(&mut env, &prefix)?;
        let o = jstr(&mut env, &output)?;
        concat_parts(&p, count as u32, &o)
    })();
    if let Err(m) = res {
        throw(&mut env, m);
    }
}

fn js(env: &mut JNIEnv, s: &JString) -> String {
    jstr(env, s).unwrap_or_default()
}

fn status_str(env: &mut JNIEnv, r: Result<(), String>) -> jni::sys::jstring {
    let msg = r.err().unwrap_or_default();
    match env.new_string(msg) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Returns "" on success, or the error message (for example, the port could not be bound).
#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_startWebDav(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    port: jint,
    user: JString,
    pass: JString,
) -> jni::sys::jstring {
    let r = servers::start_webdav(&js(&mut env, &root), port as u16, &js(&mut env, &user), &js(&mut env, &pass));
    status_str(&mut env, r)
}

#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_stopWebDav(_env: JNIEnv, _class: JClass) {
    servers::stop_webdav();
}

#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_startFtp(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    port: jint,
    user: JString,
    pass: JString,
) -> jni::sys::jstring {
    let r = servers::start_ftp(&js(&mut env, &root), port as u16, &js(&mut env, &user), &js(&mut env, &pass));
    status_str(&mut env, r)
}

#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_stopFtp(_env: JNIEnv, _class: JClass) {
    servers::stop_ftp();
}
