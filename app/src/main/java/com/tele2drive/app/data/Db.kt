package com.tele2drive.app.data

import android.util.Base64
import com.tele2drive.app.crypto.Crypto
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One backed-up media item. `parts` are Telegram message ids, in order. */
data class Entry(
    val mediaId: Long,
    val name: String,
    val mime: String,
    val size: Long,
    val parts: List<Long>,
    val date: Long = 0,
    val thumb: Long = 0,
    /** True while the file's parts were uploaded by the bot ("botMethod" in db.json). */
    val bot: Boolean = false,
)

/**
 * db.json v3, pinned as the first post of the T2D channel.
 *  salt : Argon2id salt
 *  sha512 : SHA-512(password), hex. Password check.
 *  hint : plain text, readable before login
 *  meta : AES-GCM(index of items), key = Argon2id(password, salt)
 */
class Db(
    val salt: ByteArray,
    val pwdHash: String,
    var hint: String,
    val entries: MutableList<Entry> = mutableListOf(),
) {
    class Header(val salt: ByteArray, val pwdHash: String, val hint: String, val metaCipher: ByteArray)

    fun encode(dir: File, metaKey: ByteArray): ByteArray {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("mediaId", e.mediaId)
                    .put("name", e.name)
                    .put("mime", e.mime)
                    .put("size", e.size)
                    .put("date", e.date)
                    .put("thumb", e.thumb)
                    .put("botMethod", e.bot)
                    .put("parts", JSONArray(e.parts))
            )
        }
        val meta = Crypto.encryptBytes(dir, metaKey, arr.toString().toByteArray())
        return JSONObject()
            .put("app", "Tele2Drive")
            .put("v", 3)
            .put("salt", b64(salt))
            .put("sha512", pwdHash)
            .put("hint", hint)
            .put("meta", b64(meta))
            .toString()
            .toByteArray()
    }

    companion object {
        fun header(bytes: ByteArray): Header {
            val o = JSONObject(String(bytes))
            return Header(
                salt = unb64(o.getString("salt")),
                pwdHash = o.getString("sha512"),
                hint = o.optString("hint", ""),
                metaCipher = unb64(o.getString("meta")),
            )
        }

        fun decode(dir: File, metaKey: ByteArray, bytes: ByteArray): Db {
            val h = header(bytes)
            val arr = JSONArray(String(Crypto.decryptBytes(dir, metaKey, h.metaCipher)))
            val list = mutableListOf<Entry>()
            for (i in 0 until arr.length()) {
                val j = arr.getJSONObject(i)
                val pa = j.getJSONArray("parts")
                list += Entry(
                    mediaId = j.getLong("mediaId"),
                    name = j.getString("name"),
                    mime = j.getString("mime"),
                    size = j.getLong("size"),
                    parts = (0 until pa.length()).map { pa.getLong(it) },
                    date = j.optLong("date", 0),
                    thumb = j.optLong("thumb", 0),
                    bot = j.optBoolean("botMethod", false),
                )
            }
            return Db(h.salt, h.pwdHash, h.hint, list)
        }

        private fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
        private fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)
    }
}
