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
    use std::fmt::Debug;
    use std::io::SeekFrom;
    use bytes::Buf;
    use dav_server::davpath::DavPath;
    use dav_server::fs::{
        DavDirEntry, DavFile, DavFileSystem, DavMetaData, FsError, FsFuture, FsResult, FsStream, OpenOptions, ReadDirMeta,
    };
    use futures_util::stream;
    use tokio::io::{AsyncReadExt, AsyncSeekExt};
    use std::path::{Path, PathBuf};
    use std::time::SystemTime;
    use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
    use jni::JavaVM;
    use std::sync::OnceLock;
    use tokio::io::AsyncWriteExt;
    use unftp_core::storage::{Error, ErrorKind, Fileinfo, Metadata, Result as SResult, StorageBackend};
    use unftp_core::auth::UserDetail;

    /// Kotlin side of the T2D archive: com.tele2drive.app.core.FtpBridge (static methods).
    struct Bridge {
        vm: JavaVM,
        class: GlobalRef,
        scratch: PathBuf,
    }
    static BRIDGE: OnceLock<Bridge> = OnceLock::new();

    /// Must run on the JNI thread that calls startFtp, so the app class loader can find FtpBridge.
    pub fn init_bridge(env: &mut jni::JNIEnv, scratch: &str) -> Result<(), String> {
        let cls = env.find_class("com/tele2drive/app/core/FtpBridge").map_err(|e| e.to_string())?;
        let class = env.new_global_ref(&cls).map_err(|e| e.to_string())?;
        let vm = env.get_java_vm().map_err(|e| e.to_string())?;
        let _ = BRIDGE.set(Bridge { vm, class, scratch: PathBuf::from(scratch) });
        Ok(())
    }

    /// Calls a static String-returning method on FtpBridge. Returns the Java string.
    fn call_str(name: &str, sig: &str, args: &[&str]) -> Result<String, String> {
        let b = BRIDGE.get().ok_or_else(|| "FTP bridge not ready".to_string())?;
        let mut env = b.vm.attach_current_thread().map_err(|e| e.to_string())?;
        // SAFETY: BRIDGE holds the global reference for the life of the process.
        let cls = unsafe { JClass::from_raw(b.class.as_obj().as_raw()) };
        let mut objs: Vec<JObject> = Vec::new();
        for a in args {
            let js = env.new_string(a).map_err(|e| e.to_string())?;
            objs.push(JObject::from(js));
        }
        let vals: Vec<JValue> = objs.iter().map(JValue::Object).collect();
        let out = env.call_static_method(&cls, name, sig, &vals).map_err(|e| e.to_string())?;
        let obj = out.l().map_err(|e| e.to_string())?;
        if obj.is_null() {
            return Ok(String::new());
        }
        let js = JString::from(obj);
        let s: String = env.get_string(&js).map_err(|e| e.to_string())?.into();
        Ok(s)
    }

    struct Entry {
        name: String,
        len: u64,
        modified: SystemTime,
        dir: bool,
    }

    #[derive(Debug, Clone)]
    pub struct ArchiveMeta {
        dir: bool,
        len: u64,
        modified: SystemTime,
    }

    impl Metadata for ArchiveMeta {
        fn len(&self) -> u64 { self.len }
        fn is_dir(&self) -> bool { self.dir }
        fn is_file(&self) -> bool { !self.dir }
        fn is_symlink(&self) -> bool { false }
        fn modified(&self) -> SResult<SystemTime> { Ok(self.modified) }
        fn gid(&self) -> u32 { 0 }
        fn uid(&self) -> u32 { 0 }
    }

    fn dir_meta() -> ArchiveMeta {
        ArchiveMeta { dir: true, len: 0, modified: SystemTime::UNIX_EPOCH }
    }

    fn leaf(p: &Path) -> &str {
        p.file_name().and_then(|s| s.to_str()).unwrap_or("")
    }

    fn berr(msg: String) -> Error {
        Error::new(ErrorKind::LocalError, msg)
    }

    fn not_found() -> Error {
        Error::new(ErrorKind::PermanentFileNotAvailable, "No such file in T2D".to_string())
    }

    fn denied(msg: &str) -> Error {
        Error::new(ErrorKind::PermissionDenied, msg.to_string())
    }

    /// Lists the archive: each line is "name<TAB>size<TAB>modifiedMillis".
    async fn archive_entries() -> SResult<Vec<Entry>> {
        let text = tokio::task::spawn_blocking(|| call_str("list", "()Ljava/lang/String;", &[]))
            .await
            .map_err(|e| berr(e.to_string()))?
            .map_err(berr)?;
        let mut out = Vec::new();
        for line in text.lines() {
            let mut parts = line.split('\t');
            let (Some(name), Some(len), Some(ms)) = (parts.next(), parts.next(), parts.next()) else { continue };
            let len: u64 = len.parse().unwrap_or(0);
            let ms: u64 = ms.parse().unwrap_or(0);
            out.push(Entry {
                name: name.to_string(),
                len,
                dir: parts.next() == Some("d"),
                modified: SystemTime::UNIX_EPOCH + std::time::Duration::from_millis(ms),
            });
        }
        Ok(out)
    }

    /// FTP path -> archive key: "" for the root, else e.g. "DCIM/Camera/nice.jpg".
    fn ftp_key(p: &Path) -> String {
        p.to_string_lossy().trim_matches('/').to_string()
    }

    /// The T2D archive as an FTP drive: a folder tree, each file under its original path.
    #[derive(Debug)]
    pub struct ArchiveFs;

    #[async_trait::async_trait]
    impl<U: UserDetail> StorageBackend<U> for ArchiveFs {
        type Metadata = ArchiveMeta;

        async fn metadata<P: AsRef<Path> + Send + Debug>(&self, _user: &U, path: P) -> SResult<ArchiveMeta> {
            let key = ftp_key(path.as_ref());
            if key.is_empty() {
                return Ok(dir_meta());
            }
            let entries = archive_entries().await?;
            if let Some(e) = entries.iter().find(|e| e.name == key) {
                return Ok(ArchiveMeta { dir: e.dir, len: e.len, modified: e.modified });
            }
            let prefix = format!("{key}/");
            if entries.iter().any(|e| e.name.starts_with(prefix.as_str())) {
                return Ok(dir_meta());
            }
            Err(not_found())
        }

        async fn list<P: AsRef<Path> + Send + Debug>(&self, _user: &U, path: P) -> SResult<Vec<Fileinfo<PathBuf, ArchiveMeta>>> {
            let key = ftp_key(path.as_ref());
            let prefix = if key.is_empty() { String::new() } else { format!("{key}/") };
            let entries = archive_entries().await?;
            let mut children: std::collections::BTreeMap<String, ArchiveMeta> = std::collections::BTreeMap::new();
            for e in entries.iter() {
                let Some(rest) = e.name.strip_prefix(prefix.as_str()) else { continue };
                match rest.split_once('/') {
                    Some((dir, _)) => {
                        children.entry(dir.to_string()).or_insert(ArchiveMeta { dir: true, len: 0, modified: e.modified });
                    }
                    None => {
                        children.insert(rest.to_string(), ArchiveMeta { dir: e.dir, len: e.len, modified: e.modified });
                    }
                }
            }
            Ok(children
                .into_iter()
                .map(|(name, metadata)| Fileinfo { path: PathBuf::from(name), metadata })
                .collect())
        }

        async fn get<P: AsRef<Path> + Send + Debug>(&self, _user: &U, path: P, _start_pos: u64) -> SResult<Box<dyn tokio::io::AsyncRead + Send + Sync + Unpin>> {
            let name = ftp_key(path.as_ref());
            if name.is_empty() {
                return Err(not_found());
            }
            // Kotlin decrypts the file into the scratch folder and returns its path ("" if missing).
            let local = tokio::task::spawn_blocking(move || {
                call_str("fetch", "(Ljava/lang/String;)Ljava/lang/String;", &[name.as_str()])
            })
            .await
            .map_err(|e| berr(e.to_string()))?
            .map_err(berr)?;
            if local.is_empty() {
                return Err(not_found());
            }
            let file = tokio::fs::File::open(&local).await.map_err(Error::from)?;
            Ok(Box::new(file))
        }

        async fn put<P: AsRef<Path> + Send + Debug, R: tokio::io::AsyncRead + Send + Sync + Unpin + 'static>(
            &self,
            _user: &U,
            mut input: R,
            path: P,
            _start_pos: u64,
        ) -> SResult<u64> {
            let name = ftp_key(path.as_ref());
            if name.is_empty() {
                return Err(denied("Give the file a name"));
            }
            let scratch = BRIDGE.get().map(|b| b.scratch.clone()).ok_or_else(|| berr("FTP bridge not ready".to_string()))?;
            let tmp = scratch.join(format!("ftp-up-{}", rand::random::<u64>()));
            let mut file = tokio::fs::File::create(&tmp).await.map_err(Error::from)?;
            let n = tokio::io::copy(&mut input, &mut file).await.map_err(Error::from)?;
            file.flush().await.map_err(Error::from)?;
            drop(file);
            let tmp_str = tmp.to_string_lossy().into_owned();
            // Kotlin encrypts the uploaded file and backs it up to the channel.
            let res = tokio::task::spawn_blocking(move || {
                call_str(
                    "store",
                    "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    &[name.as_str(), tmp_str.as_str()],
                )
            })
            .await
            .map_err(|e| berr(e.to_string()))?;
            let _ = tokio::fs::remove_file(&tmp).await;
            match res {
                Ok(e) if e.is_empty() => Ok(n),
                Ok(e) => Err(berr(e)),
                Err(e) => Err(berr(e)),
            }
        }

        async fn del<P: AsRef<Path> + Send + Debug>(&self, _user: &U, path: P) -> SResult<()> {
            let name = ftp_key(path.as_ref());
            if name.is_empty() {
                return Err(denied("Cannot delete the archive root"));
            }
            let res = tokio::task::spawn_blocking(move || {
                call_str("delete", "(Ljava/lang/String;)Ljava/lang/String;", &[name.as_str()])
            })
            .await
            .map_err(|e| berr(e.to_string()))?;
            match res {
                Ok(e) if e.is_empty() => Ok(()),
                Ok(e) => Err(berr(e)),
                Err(e) => Err(berr(e)),
            }
        }

        async fn mkd<P: AsRef<Path> + Send + Debug>(&self, _user: &U, path: P) -> SResult<()> {
            let key = ftp_key(path.as_ref());
            let res = tokio::task::spawn_blocking(move || {
                call_str("mkdir", "(Ljava/lang/String;)Ljava/lang/String;", &[key.as_str()])
            })
            .await
            .map_err(|e| berr(e.to_string()))?;
            match res {
                Ok(e) if e.is_empty() => Ok(()),
                Ok(e) => Err(berr(e)),
                Err(e) => Err(berr(e)),
            }
        }

        async fn rename<P: AsRef<Path> + Send + Debug>(&self, _user: &U, from: P, to: P) -> SResult<()> {
            let from_key = ftp_key(from.as_ref());
            let to_key = ftp_key(to.as_ref());
            let res = tokio::task::spawn_blocking(move || {
                call_str(
                    "rename",
                    "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    &[from_key.as_str(), to_key.as_str()],
                )
            })
            .await
            .map_err(|e| berr(e.to_string()))?;
            match res {
                Ok(e) if e.is_empty() => Ok(()),
                Ok(e) => Err(berr(e)),
                Err(e) => Err(berr(e)),
            }
        }

        async fn rmd<P: AsRef<Path> + Send + Debug>(&self, _user: &U, path: P) -> SResult<()> {
            let key = ftp_key(path.as_ref());
            let res = tokio::task::spawn_blocking(move || {
                call_str("rmdir", "(Ljava/lang/String;)Ljava/lang/String;", &[key.as_str()])
            })
            .await
            .map_err(|e| berr(e.to_string()))?;
            match res {
                Ok(e) if e.is_empty() => Ok(()),
                Ok(e) => Err(berr(e)),
                Err(e) => Err(berr(e)),
            }
        }

        async fn cwd<P: AsRef<Path> + Send + Debug>(&self, _user: &U, path: P) -> SResult<()> {
            // Any folder that exists in the archive can be entered (folder = files under its path, or an empty marker).
            let key = ftp_key(path.as_ref());
            if key.is_empty() {
                return Ok(());
            }
            let entries = archive_entries().await?;
            let prefix = format!("{key}/");
            if entries.iter().any(|e| e.name.starts_with(prefix.as_str()) || (e.name == key && e.dir)) {
                Ok(())
            } else {
                Err(not_found())
            }
        }
    }
use std::convert::Infallible;
use std::net::TcpListener;
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;

use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use dav_server::body::Body as DavBody;
use dav_server::fakels::FakeLs;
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
    thread: JoinHandle<()>,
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
    TcpListener::bind(("127.0.0.1", port)).map_err(|e| format!("Failed to bind port {port}: {e}"))
}

/// Starts WebDAV on `port`. Returns an error message if the port cannot be bound.
pub fn start_webdav(port: u16, user: &str, pass: &str) -> Result<(), String> {
    stop_webdav();
    let std_listener = bind_check(port)?;
    std_listener.set_nonblocking(true).map_err(|e| e.to_string())?;
    let (stop_tx, mut stop_rx) = oneshot::channel::<()>();
    let user = user.to_string();
    let pass = pass.to_string();
    let rt = runtime()?;
    let thread = std::thread::spawn(move || {
        rt.block_on(async move {
            let listener = match tokio::net::TcpListener::from_std(std_listener) {
                Ok(l) => l,
                Err(_) => return,
            };
            let archive = DavHandler::builder()
                .filesystem(Box::new(ArchiveDav))
                .locksystem(FakeLs::new())
                .strip_prefix("/T2D")
                .build_handler();

            loop {
                tokio::select! {
                    _ = &mut stop_rx => break,
                    accepted = listener.accept() => {
                        let Ok((stream, _)) = accepted else { continue };
                        let archive = archive.clone();
                        let user = user.clone();
                        let pass = pass.clone();
                        tokio::spawn(async move {
                            let svc = service_fn(move |req: Request<Incoming>| {
                                let archive = archive.clone();
                                let user = user.clone();
                                let pass = pass.clone();
                                async move { Ok::<_, Infallible>(webdav_request(req, archive, &user, &pass).await) }
                            });
                            let _ = http1::Builder::new().serve_connection(TokioIo::new(stream), svc).await;
                        });
                    }
                }
            }
        });
    });
    *WEBDAV.lock().map_err(|e| e.to_string())? = Some(Running { stop: stop_tx, thread });
    Ok(())
}

/// Metadata for the WebDAV side of the archive.
    #[derive(Debug, Clone)]
    struct DavMeta {
        dir: bool,
        len: u64,
        modified: SystemTime,
    }

    impl DavMetaData for DavMeta {
        fn len(&self) -> u64 { self.len }
        fn modified(&self) -> FsResult<SystemTime> { Ok(self.modified) }
        fn is_dir(&self) -> bool { self.dir }
        fn is_symlink(&self) -> bool { false }
    }

    fn meta_of(e: &Entry) -> DavMeta {
        DavMeta { dir: e.dir, len: e.len, modified: e.modified }
    }

    struct DavEntry {
        name: String,
        meta: DavMeta,
    }

    impl DavDirEntry for DavEntry {
        fn name(&self) -> Vec<u8> { self.name.as_bytes().to_vec() }
        fn metadata(&self) -> FsFuture<'_, Box<dyn DavMetaData>> {
            let m = self.meta.clone();
            Box::pin(async move { Ok(Box::new(m) as Box<dyn DavMetaData>) })
        }
    }

    /// A file opened over WebDAV: reads come from a decrypted cache file, writes are uploaded on flush.
    #[derive(Debug)]
    struct ArchiveFile {
        file: tokio::fs::File,
        tmp: Option<PathBuf>,
        name: String,
        len: u64,
        uploaded: bool,
    }

    impl DavFile for ArchiveFile {
        fn metadata(&mut self) -> FsFuture<'_, Box<dyn DavMetaData>> {
            let m = DavMeta { dir: false, len: self.len, modified: SystemTime::now() };
            Box::pin(async move { Ok(Box::new(m) as Box<dyn DavMetaData>) })
        }

        fn write_buf(&mut self, mut buf: Box<dyn Buf + Send>) -> FsFuture<'_, ()> {
            Box::pin(async move {
                while buf.has_remaining() {
                    let n = self.file.write(buf.chunk()).await.map_err(|_| FsError::GeneralFailure)?;
                    buf.advance(n);
                }
                Ok(())
            })
        }

        fn write_bytes(&mut self, buf: bytes::Bytes) -> FsFuture<'_, ()> {
            Box::pin(async move {
                self.file.write_all(&buf).await.map_err(|_| FsError::GeneralFailure)?;
                Ok(())
            })
        }

        fn read_bytes(&mut self, count: usize) -> FsFuture<'_, bytes::Bytes> {
            Box::pin(async move {
                let mut buf = vec![0u8; count];
                let n = self.file.read(&mut buf).await.map_err(|_| FsError::GeneralFailure)?;
                buf.truncate(n);
                Ok(bytes::Bytes::from(buf))
            })
        }

        fn seek(&mut self, pos: SeekFrom) -> FsFuture<'_, u64> {
            Box::pin(async move { self.file.seek(pos).await.map_err(|_| FsError::GeneralFailure) })
        }

        fn flush(&mut self) -> FsFuture<'_, ()> {
            Box::pin(async move {
                self.file.flush().await.map_err(|_| FsError::GeneralFailure)?;
                if let (Some(tmp), false) = (self.tmp.clone(), self.uploaded) {
                    let name = self.name.clone();
                    let tmp_str = tmp.to_string_lossy().into_owned();
                    let res = tokio::task::spawn_blocking(move || {
                        call_str("store", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", &[name.as_str(), tmp_str.as_str()])
                    })
                    .await
                    .map_err(|_| FsError::GeneralFailure)?
                    .map_err(|_| FsError::GeneralFailure)?;
                    let _ = tokio::fs::remove_file(&tmp).await;
                    if !res.is_empty() {
                        return Err(FsError::GeneralFailure);
                    }
                    self.uploaded = true;
                }
                Ok(())
            })
        }
    }

    /// Calls the Kotlin side to decrypt an archived file. Returns the cache path.
    async fn fetch_path(name: &str) -> FsResult<PathBuf> {
        let name = name.to_string();
        let local = tokio::task::spawn_blocking(move || {
            call_str("fetch", "(Ljava/lang/String;)Ljava/lang/String;", &[name.as_str()])
        })
        .await
        .map_err(|_| FsError::GeneralFailure)?
        .map_err(|_| FsError::GeneralFailure)?;
        if local.is_empty() {
            return Err(FsError::NotFound);
        }
        Ok(PathBuf::from(local))
    }

    fn scratch_path() -> FsResult<PathBuf> {
        BRIDGE.get().map(|b| b.scratch.clone()).ok_or(FsError::GeneralFailure)
    }

    /// Archive key of a WebDAV path: "" for the T2D folder, else e.g. "DCIM/Camera/nice.jpg".
    fn archive_key(path: &DavPath) -> String {
        let p = path.as_pathbuf().to_string_lossy().into_owned();
        let p = p.trim_matches('/');
        p.strip_prefix("T2D").unwrap_or(p).trim_matches('/').to_string()
    }

    /// The T2D archive as a WebDAV tree: each archived file keeps its original path.
    #[derive(Debug, Clone, Copy)]
    pub struct ArchiveDav;

    impl DavFileSystem for ArchiveDav {
        fn open<'a>(&'a self, path: &'a DavPath, options: OpenOptions) -> FsFuture<'a, Box<dyn DavFile>> {
            Box::pin(async move {
                let name = archive_key(path);
                if name.is_empty() {
                    return Err(FsError::Forbidden);
                }
                if options.write || options.create || options.create_new || options.truncate || options.append {
                    let tmp = scratch_path()?.join(format!("dav-up-{}", rand::random::<u64>()));
                    let file = tokio::fs::File::create(&tmp).await.map_err(|_| FsError::GeneralFailure)?;
                    return Ok(Box::new(ArchiveFile { file, tmp: Some(tmp), name, len: 0, uploaded: false }) as Box<dyn DavFile>);
                }
                let local = fetch_path(&name).await?;
                let file = tokio::fs::File::open(&local).await.map_err(|_| FsError::NotFound)?;
                let len = file.metadata().await.map(|m| m.len()).unwrap_or(0);
                Ok(Box::new(ArchiveFile { file, tmp: None, name, len, uploaded: true }) as Box<dyn DavFile>)
            })
        }

        fn read_dir<'a>(&'a self, path: &'a DavPath, _meta: ReadDirMeta) -> FsFuture<'a, FsStream<Box<dyn DavDirEntry>>> {
            Box::pin(async move {
                let key = archive_key(path);
                let prefix = if key.is_empty() { String::new() } else { format!("{key}/") };
                let entries = archive_entries().await.map_err(|_| FsError::GeneralFailure)?;
                // Direct children only: files, and the folders that contain deeper files.
                let mut children: std::collections::BTreeMap<String, DavMeta> = std::collections::BTreeMap::new();
                for e in entries.iter() {
                    let Some(rest) = e.name.strip_prefix(prefix.as_str()) else { continue };
                    match rest.split_once('/') {
                        Some((dir, _)) => {
                            children
                                .entry(dir.to_string())
                                .or_insert(DavMeta { dir: true, len: 0, modified: e.modified });
                        }
                        None => {
                            children.insert(rest.to_string(), meta_of(e));
                        }
                    }
                }
                let items: Vec<FsResult<Box<dyn DavDirEntry>>> = children
                    .into_iter()
                    .map(|(name, meta)| Ok(Box::new(DavEntry { name, meta }) as Box<dyn DavDirEntry>))
                    .collect();
                let s: FsStream<Box<dyn DavDirEntry>> = Box::pin(stream::iter(items));
                Ok(s)
            })
        }

        fn metadata<'a>(&'a self, path: &'a DavPath) -> FsFuture<'a, Box<dyn DavMetaData>> {
            Box::pin(async move {
                let key = archive_key(path);
                if key.is_empty() {
                    return Ok(Box::new(DavMeta { dir: true, len: 0, modified: SystemTime::UNIX_EPOCH }) as Box<dyn DavMetaData>);
                }
                let entries = archive_entries().await.map_err(|_| FsError::GeneralFailure)?;
                if let Some(found) = entries.iter().find(|e| e.name == key) {
                    return Ok(Box::new(meta_of(found)) as Box<dyn DavMetaData>);
                }
                let prefix = format!("{key}/");
                if entries.iter().any(|e| e.name.starts_with(prefix.as_str())) {
                    return Ok(Box::new(DavMeta { dir: true, len: 0, modified: SystemTime::UNIX_EPOCH }) as Box<dyn DavMetaData>);
                }
                Err(FsError::NotFound)
            })
        }

        fn create_dir<'a>(&'a self, path: &'a DavPath) -> FsFuture<'a, ()> {
            Box::pin(async move {
                let key = archive_key(path);
                if key.is_empty() {
                    return Err(FsError::Forbidden);
                }
                let res = tokio::task::spawn_blocking(move || {
                    call_str("mkdir", "(Ljava/lang/String;)Ljava/lang/String;", &[key.as_str()])
                })
                .await
                .map_err(|_| FsError::GeneralFailure)?
                .map_err(|_| FsError::GeneralFailure)?;
                if res.is_empty() { Ok(()) } else { Err(FsError::GeneralFailure) }
            })
        }

        fn remove_dir<'a>(&'a self, path: &'a DavPath) -> FsFuture<'a, ()> {
            Box::pin(async move {
                let key = archive_key(path);
                if key.is_empty() {
                    return Err(FsError::Forbidden);
                }
                let res = tokio::task::spawn_blocking(move || {
                    call_str("rmdir", "(Ljava/lang/String;)Ljava/lang/String;", &[key.as_str()])
                })
                .await
                .map_err(|_| FsError::GeneralFailure)?
                .map_err(|_| FsError::GeneralFailure)?;
                if res.is_empty() { Ok(()) } else { Err(FsError::GeneralFailure) }
            })
        }

        fn symlink_metadata<'a>(&'a self, path: &'a DavPath) -> FsFuture<'a, Box<dyn DavMetaData>> {
            self.metadata(path)
        }

        fn remove_file<'a>(&'a self, path: &'a DavPath) -> FsFuture<'a, ()> {
            Box::pin(async move {
                let name = archive_key(path);
                if name.is_empty() {
                    return Err(FsError::Forbidden);
                }
                let res = tokio::task::spawn_blocking(move || {
                    call_str("delete", "(Ljava/lang/String;)Ljava/lang/String;", &[name.as_str()])
                })
                .await
                .map_err(|_| FsError::GeneralFailure)?
                .map_err(|_| FsError::GeneralFailure)?;
                if res.is_empty() { Ok(()) } else { Err(FsError::GeneralFailure) }
            })
        }
    }

    /// Contents of readme.txt, shown next to the T2D folder.
    const README_TEXT: &str = "Tele2Drive\r\n\r\nThe T2D folder is your Telegram archive. Files are decrypted when you download them and encrypted when you upload them.\r\n";

    fn readme_entry() -> String {
        format!(
            "<D:response><D:href>/readme.txt</D:href><D:propstat><D:prop><D:displayname>readme.txt</D:displayname><D:getcontentlength>{}</D:getcontentlength><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>",
            README_TEXT.len()
        )
    }

    /// Top level: a folder listing with the single "T2D" folder (the archive).
    fn root_listing() -> Response<DavBody> {
        let entry = |href: &str, name: &str| {
            format!(
                "<D:response><D:href>{href}</D:href><D:propstat><D:prop><D:displayname>{name}</D:displayname><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
            )
        };
        let body = format!(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">{}{}{}</D:multistatus>",
            entry("/", ""),
            entry("/T2D/", "T2D"),
            readme_entry(),
        );
        Response::builder()
            .status(StatusCode::from_u16(207).expect("207"))
            .header("Content-Type", "application/xml; charset=utf-8")
            .body(DavBody::from(body))
            .expect("static response")
    }

async fn webdav_request(req: Request<Incoming>, archive: DavHandler, user: &str, pass: &str) -> Response<DavBody> {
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
    let path = req.uri().path().to_string();
    if path == "/readme.txt" {
        return match req.method().as_str() {
            "GET" | "HEAD" => Response::builder()
                .status(StatusCode::OK)
                .header("Content-Type", "text/plain; charset=utf-8")
                .body(DavBody::from(README_TEXT))
                .expect("static response"),
            "PROPFIND" => {
                let body = format!(
                    "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">{}</D:multistatus>",
                    readme_entry()
                );
                Response::builder()
                    .status(StatusCode::from_u16(207).expect("207"))
                    .header("Content-Type", "application/xml; charset=utf-8")
                    .body(DavBody::from(body))
                    .expect("static response")
            }
            _ => Response::builder().status(StatusCode::METHOD_NOT_ALLOWED).body(DavBody::from("Read only")).expect("static response"),
        };
    }
    if path == "/" {
        return if req.method().as_str() == "PROPFIND" {
            root_listing()
        } else {
            Response::builder().status(StatusCode::METHOD_NOT_ALLOWED).body(DavBody::from("Use PROPFIND")).expect("static response")
        };
    }
    if path == "/T2D" || path.starts_with("/T2D/") {
        return archive.handle(req).await;
    }
    Response::builder().status(StatusCode::NOT_FOUND).body(DavBody::from("Not found")).expect("static response")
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
    let taken = WEBDAV.lock().ok().and_then(|mut g| g.take());
    if let Some(r) = taken {
        let _ = r.stop.send(());
        // Wait until the listener is closed, so the port is free for the next start.
        let _ = r.thread.join();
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
pub fn start_ftp(port: u16, user: &str, pass: &str) -> Result<(), String> {
    stop_ftp();
    drop(bind_check(port)?); // the port is free right now; libunftp binds it below
    let (stop_tx, stop_rx) = oneshot::channel::<()>();
    let auth = Arc::new(SingleUser { user: user.to_string(), pass: pass.to_string() });
    let rt = runtime()?;
    let thread = std::thread::spawn(move || {
        rt.block_on(async move {
            let server = libunftp::ServerBuilder::with_authenticator(
                Box::new(move || ArchiveFs),
                auth,
            )
            .greeting("Tele2Drive FTP")
            .build();
            let Ok(server) = server else { return };
            tokio::select! {
                _ = server.listen(format!("127.0.0.1:{port}")) => {}
                _ = stop_rx => {}
            }
        });
    });
    *FTP.lock().map_err(|e| e.to_string())? = Some(Running { stop: stop_tx, thread });
    Ok(())
}

pub fn stop_ftp() {
    let taken = FTP.lock().ok().and_then(|mut g| g.take());
    if let Some(r) = taken {
        let _ = r.stop.send(());
        let _ = r.thread.join();
    }
}

#[cfg(test)]
mod live_tests {
    use super::*;
    use std::io::{Read, Write};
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
        start_webdav(18080, "tele2drive", "secret1").expect("bind");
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
        assert!(resp.contains("207") && resp.contains("/T2D/") && !resp.contains("/Storage/"), "{resp}");
        stop_webdav();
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

    fn write(&mut self, bytes: &[u8], on_part: &mut dyn FnMut(&str) -> R<()>) -> R<()> {
        let need_new = match self.cur {
            None => true,
            Some(_) => self.written > 0 && self.written + bytes.len() as u64 > self.limit,
        };
        if need_new {
            self.open_next(on_part)?;
        }
        let w = self.cur.as_mut().ok_or_else(|| "no part open".to_string())?;
        w.write_all(bytes).map_err(e)?;
        self.written += bytes.len() as u64;
        Ok(())
    }

    /// Closes the current part (if any) and reports it, so it can be uploaded and deleted before the next one grows.
    fn close_current(&mut self, on_part: &mut dyn FnMut(&str) -> R<()>) -> R<()> {
        if let Some(mut w) = self.cur.take() {
            w.flush().map_err(e)?;
            drop(w);
            let path = format!("{}.{:03}", self.prefix, self.idx);
            on_part(&path)?;
        }
        Ok(())
    }

    fn open_next(&mut self, on_part: &mut dyn FnMut(&str) -> R<()>) -> R<()> {
        self.close_current(on_part)?;
        self.idx += 1;
        let path = format!("{}.{:03}", self.prefix, self.idx);
        self.cur = Some(BufWriter::new(File::create(&path).map_err(e)?));
        self.written = 0;
        Ok(())
    }

    fn finish(mut self, on_part: &mut dyn FnMut(&str) -> R<()>) -> R<u32> {
        self.close_current(on_part)?;
        Ok(self.idx)
    }
}

/// Encrypts the file behind `fd` into parts. Takes ownership of `fd` (closed on return).
fn encrypt_fd_to_parts(key: &[u8], fd: i32, prefix: &str, limit: u64, on_part: &mut dyn FnMut(&str) -> R<()>) -> R<u32> {
    // SAFETY: Kotlin passes a fd detached from ParcelFileDescriptor; nothing else owns it.
    let r = BufReader::new(unsafe { File::from_raw_fd(fd) });
    let mut out = PartWriter::new(prefix, limit);
    encrypt_frames(key, r, |b| out.write(b, &mut *on_part))?;
    out.finish(on_part)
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
    class: JClass,
    key: JByteArray,
    fd: jint,
    prefix: JString,
    part_bytes: jlong,
    handle: jlong,
) -> jint {
    let res: R<u32> = (|| {
        let k = env.convert_byte_array(&key).map_err(e)?;
        let p = jstr(&mut env, &prefix)?;
        // Each finished part is handed to Kotlin (NativeCore.onPart), which uploads and deletes it.
        let mut cb = |path: &str| -> R<()> {
            let js = env.new_string(path).map_err(e)?;
            // onPart returns "" on success, or an error message. It never throws into native code.
            let ret = env
                .call_static_method(
                    &class,
                    "onPart",
                    "(JLjava/lang/String;)Ljava/lang/String;",
                    &[jni::objects::JValue::Long(handle), jni::objects::JValue::Object(&js)],
                )
                .map_err(e)?
                .l()
                .map_err(e)?;
            let msg: String = env.get_string(&jni::objects::JString::from(ret)).map_err(e)?.into();
            if msg.is_empty() { Ok(()) } else { Err(msg) }
        };
        encrypt_fd_to_parts(&k, fd, &p, part_bytes as u64, &mut cb)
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
    scratch: JString,
    port: jint,
    user: JString,
    pass: JString,
) -> jni::sys::jstring {
    let scratch_dir = js(&mut env, &scratch);
    let user = js(&mut env, &user);
    let pass = js(&mut env, &pass);
    let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        servers::init_bridge(&mut env, &scratch_dir).and_then(|_| servers::start_webdav(port as u16, &user, &pass))
    }))
    .unwrap_or_else(|_| Err("Native server panicked".to_string()));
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
    scratch: JString,
    port: jint,
    user: JString,
    pass: JString,
) -> jni::sys::jstring {
    let scratch_dir = js(&mut env, &scratch);
    let user = js(&mut env, &user);
    let pass = js(&mut env, &pass);
    let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        servers::init_bridge(&mut env, &scratch_dir).and_then(|_| servers::start_ftp(port as u16, &user, &pass))
    }))
    .unwrap_or_else(|_| Err("Native server panicked".to_string()));
    status_str(&mut env, r)
}

#[no_mangle]
pub extern "system" fn Java_com_tele2drive_app_core_NativeCore_stopFtp(_env: JNIEnv, _class: JClass) {
    servers::stop_ftp();
}
