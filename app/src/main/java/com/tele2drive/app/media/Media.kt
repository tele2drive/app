package com.tele2drive.app.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File

data class MediaItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long,
    val date: Long,
)

object MediaPerms {
    fun required(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    fun granted(ctx: Context): Boolean =
        required().all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
}

/** Status of every permission the app asks for. */
object Perms {
    fun media(ctx: Context): Boolean = MediaPerms.granted(ctx)

    fun notifications(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun batteryUnrestricted(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

    fun allFiles(): Boolean = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
}

object MediaScan {
    /**
     * Every file in shared storage, oldest first. `name` is the original path below
     * /storage/emulated/0/, e.g. "DCIM/Camera/nice.jpg".
     */
    fun list(ctx: Context): List<MediaItem> {
        val base = MediaStore.Files.getContentUri("external")
        val proj = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DATE_ADDED,
            MediaStore.Files.FileColumns.DATA,
        )
        val out = mutableListOf<MediaItem>()
        ctx.contentResolver.query(base, proj, null, null, "${MediaStore.Files.FileColumns._ID} ASC")?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val data = c.getString(5) ?: continue
                if (data.contains("/Android/data/") || data.contains("/Android/obb/")) continue
                val path = data.substringAfter("/storage/emulated/0/", missingDelimiterValue = "")
                if (path.isEmpty()) continue
                out += MediaItem(
                    id = id,
                    uri = ContentUris.withAppendedId(base, id),
                    name = path,
                    mime = c.getString(3) ?: "",
                    size = c.getLong(2),
                    date = c.getLong(4),
                )
            }
        }
        return out
    }

    /** Returns a raw fd the caller owns (Rust closes it). */
    fun openFd(ctx: Context, uri: Uri): Int =
        ctx.contentResolver.openFileDescriptor(uri, "r")?.detachFd()
            ?: throw IllegalStateException("Cannot open $uri")

    /** JPEG preview, about 320 px. Null on Android 8 (no loadThumbnail) or on failure. */
    fun thumbnail(ctx: Context, uri: Uri): ByteArray? {
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            val bmp = ctx.contentResolver.loadThumbnail(uri, android.util.Size(320, 320), null)
            ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * System confirmation to delete originals (Android 11+ requires this for media the app did not create).
     * Below Android 11 the app deletes directly, which may fail for files it does not own.
     */
    fun deleteRequest(ctx: Context, uris: List<Uri>): IntentSender? =
        if (Build.VERSION.SDK_INT >= 30) {
            MediaStore.createDeleteRequest(ctx.contentResolver, uris).intentSender
        } else {
            uris.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
            null
        }
}

/** Copies a decrypted file into Downloads/Tele2Drive. No storage permission needed on API 29+. */
fun saveToDownloads(ctx: Context, src: File, name: String, mime: String): Uri {
    val resolver = ctx.contentResolver
    val values = android.content.ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, name)
        put(MediaStore.Downloads.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
        if (Build.VERSION.SDK_INT >= 29) {
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/Tele2Drive")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: throw IllegalStateException("Cannot create $name")
    resolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
    if (Build.VERSION.SDK_INT >= 29) {
        resolver.update(uri, android.content.ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
    }
    return uri
}
