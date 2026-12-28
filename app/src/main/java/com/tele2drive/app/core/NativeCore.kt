package com.tele2drive.app.core

/** JNI bridge to the Rust core (core/main.rs). Rust errors arrive as RuntimeException. */
object NativeCore {
    init { System.loadLibrary("t2dcore") }

    /** Argon2id. 64 bytes; the first 32 are the metadata key. */
    @JvmStatic external fun deriveKey(password: String, salt: ByteArray): ByteArray
    @JvmStatic external fun encryptFile(key: ByteArray, input: String, output: String)
    @JvmStatic external fun decryptFile(key: ByteArray, input: String, output: String)
    /** Consumes [fd] (detached ParcelFileDescriptor). Writes prefix.001, prefix.002, ... Returns count. */
    @JvmStatic external fun encryptFdToParts(key: ByteArray, fd: Int, prefix: String, partBytes: Long): Int
    @JvmStatic external fun concatParts(prefix: String, count: Int, output: String)

    /** Starts WebDAV over [root]. Returns "" on success, otherwise the error (for example, the port is taken). */
    @JvmStatic external fun startWebDav(root: String, port: Int, user: String, pass: String): String
    @JvmStatic external fun stopWebDav()
    /** Starts FTP (passive mode) over [root]. Returns "" on success, otherwise the error. */
    @JvmStatic external fun startFtp(root: String, port: Int, user: String, pass: String): String
    @JvmStatic external fun stopFtp()
}
