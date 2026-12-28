package com.tele2drive.app.crypto

import com.tele2drive.app.core.NativeCore
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

object Crypto {
    private val rng = SecureRandom()

    fun newSalt(): ByteArray = ByteArray(16).also { rng.nextBytes(it) }

    /** SHA-512 of the password, hex. Used for the password check stored in db.json. */
    fun sha512Hex(password: String): String =
        MessageDigest.getInstance("SHA-512").digest(password.toByteArray(Charsets.UTF_8)).toHex()

    /** Argon2id key that encrypts the metadata and media. */
    fun metaKey(password: String, salt: ByteArray): ByteArray =
        NativeCore.deriveKey(password, salt).copyOfRange(0, 32)

    fun encryptBytes(dir: File, key: ByteArray, plain: ByteArray): ByteArray =
        roundTrip(dir, plain) { i, o -> NativeCore.encryptFile(key, i, o) }

    fun decryptBytes(dir: File, key: ByteArray, cipher: ByteArray): ByteArray =
        roundTrip(dir, cipher) { i, o -> NativeCore.decryptFile(key, i, o) }

    private fun roundTrip(dir: File, input: ByteArray, op: (String, String) -> Unit): ByteArray {
        val a = File.createTempFile("rt_in", ".tmp", dir)
        val b = File.createTempFile("rt_out", ".tmp", dir)
        try {
            a.writeBytes(input)
            op(a.path, b.path)
            return b.readBytes()
        } finally {
            a.delete()
            b.delete()
        }
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
