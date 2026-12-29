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
    @JvmStatic fun onPart(path: String) = com.tele2drive.app.T2DEngine.vm.uploadPartBlocking(path)

    @JvmStatic external fun encryptFdToParts(key: ByteArray, fd: Int, prefix: String, partBytes: Long): Int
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
    @JvmStatic fun list(): String = com.tele2drive.app.T2DEngine.vm.ftpList()
    /** Decrypts an archived file into a cache file and returns its path ("" if missing). */
    @JvmStatic fun fetch(name: String): String = com.tele2drive.app.T2DEngine.vm.ftpFetch(name)
    /** Encrypts [path] and backs it up as [name]. Returns "" or the error message. */
    @JvmStatic fun store(name: String, path: String): String = com.tele2drive.app.T2DEngine.vm.ftpStore(name, path)
    /** Deletes [name] from the archive. Returns "" or the error message. */
    @JvmStatic fun delete(name: String): String = com.tele2drive.app.T2DEngine.vm.ftpDelete(name)
    @JvmStatic fun rename(from: String, to: String): String = com.tele2drive.app.T2DEngine.vm.ftpRename(from, to)
    @JvmStatic fun mkdir(path: String): String = com.tele2drive.app.T2DEngine.vm.ftpMkdir(path)
    @JvmStatic fun rmdir(path: String): String = com.tele2drive.app.T2DEngine.vm.ftpRmdir(path)
}
