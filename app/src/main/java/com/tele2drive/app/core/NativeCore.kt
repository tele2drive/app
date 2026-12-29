package com.tele2drive.app.core

/** JNI bridge to the Rust core (core/main.rs). Rust errors arrive as RuntimeException. */
object NativeCore {
    init { System.loadLibrary("t2dcore") }

    /** Argon2id. 64 bytes; the first 32 are the metadata key. */
    @JvmStatic external fun deriveKey(password: String, salt: ByteArray): ByteArray
    @JvmStatic external fun encryptFile(key: ByteArray, input: String, output: String)
    @JvmStatic external fun decryptFile(key: ByteArray, input: String, output: String)
    /** Consumes [fd] (detached ParcelFileDescriptor). Writes prefix.001, prefix.002, ... Returns count. */
    /** Called from native code once a part is complete. Uploads it (blocking) and deletes it. */
    /** Returns "" on success. Never throws: an exception here would reach native code and abort the app. */
    @JvmStatic fun onPart(handle: Long, path: String): String =
        try {
            com.tele2drive.app.T2DEngine.vm.uploadPartBlocking(handle, path)
            ""
        } catch (e: Throwable) {
            e.message ?: "part upload failed"
        }

    @JvmStatic external fun encryptFdToParts(key: ByteArray, fd: Int, prefix: String, partBytes: Long, handle: Long): Int
    @JvmStatic external fun concatParts(prefix: String, count: Int, output: String)

    /** Starts WebDAV over [root]. Returns "" on success, otherwise the error (for example, the port is taken). */
    @JvmStatic external fun startWebDav(scratch: String, port: Int, user: String, pass: String): String
    @JvmStatic external fun stopWebDav()
    /** Starts FTP (passive mode) over [root]. Returns "" on success, otherwise the error. */
    @JvmStatic external fun startFtp(scratch: String, port: Int, user: String, pass: String): String
    @JvmStatic external fun stopFtp()
}

/** Called from the Rust FTP server (core/main.rs) on its own thread. Keep these names. */
object FtpBridge {
    /** One line per archived file: name, size, modified seconds * 1000. */
    @JvmStatic fun list(): String = try { com.tele2drive.app.T2DEngine.vm.ftpList() } catch (e: Throwable) { "" }
    /** Decrypts an archived file into a cache file and returns its path ("" if missing). */
    @JvmStatic fun fetch(name: String): String = try { com.tele2drive.app.T2DEngine.vm.ftpFetch(name) } catch (e: Throwable) { "error: ${e.message ?: e.javaClass.simpleName}" }
    /** Encrypts [path] and backs it up as [name]. Returns "" or the error message. */
    @JvmStatic fun store(name: String, path: String): String = try { com.tele2drive.app.T2DEngine.vm.ftpStore(name, path) } catch (e: Throwable) { "error: ${e.message ?: e.javaClass.simpleName}" }
    /** Deletes [name] from the archive. Returns "" or the error message. */
    @JvmStatic fun delete(name: String): String = try { com.tele2drive.app.T2DEngine.vm.ftpDelete(name) } catch (e: Throwable) { "error: ${e.message ?: e.javaClass.simpleName}" }
    @JvmStatic fun rename(from: String, to: String): String = try { com.tele2drive.app.T2DEngine.vm.ftpRename(from, to) } catch (e: Throwable) { "error: ${e.message ?: e.javaClass.simpleName}" }
    @JvmStatic fun mkdir(path: String): String = try { com.tele2drive.app.T2DEngine.vm.ftpMkdir(path) } catch (e: Throwable) { "error: ${e.message ?: e.javaClass.simpleName}" }
    @JvmStatic fun rmdir(path: String): String = try { com.tele2drive.app.T2DEngine.vm.ftpRmdir(path) } catch (e: Throwable) { "error: ${e.message ?: e.javaClass.simpleName}" }
}
