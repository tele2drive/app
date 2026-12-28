package com.tele2drive.app

import android.app.Application
import android.content.IntentSender
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tele2drive.app.core.NativeCore
import com.tele2drive.app.crypto.Crypto
import com.tele2drive.app.crypto.toHex
import com.tele2drive.app.data.Db
import com.tele2drive.app.data.Entry
import com.tele2drive.app.media.MediaItem
import com.tele2drive.app.media.MediaPerms
import com.tele2drive.app.media.MediaScan
import com.tele2drive.app.media.Perms
import com.tele2drive.app.webdav.WebDavController
import com.tele2drive.app.media.saveToDownloads
import com.tele2drive.app.telegram.AuthStep
import com.tele2drive.app.telegram.TelegramRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.security.SecureRandom

enum class Step { Loading, Phone, Code, TgPassword, Setup, Unlock, Permissions, Home }

/** One upload or download shown in the Transfers tab. */
data class Transfer(
    val id: Long,
    val name: String,
    val upload: Boolean,
    val progress: Float,
    val done: Boolean,
    val error: String? = null,
)

data class UiState(
    val step: Step = Step.Loading,
    val status: String = "Connecting to Telegram…",
    val hint: String = "",
    val phone: String = "",
    val error: String? = null,
    val showConsent: Boolean = false,
    val removeOriginals: Boolean = false,
    val deleteRequest: IntentSender? = null,
    val archive: List<Entry> = emptyList(),
    val transfers: List<Transfer> = emptyList(),
    val downloaded: List<String> = emptyList(),
    val running: Boolean = false,
    val restoring: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val backupPhotos: Boolean = true,
    val backupVideos: Boolean = true,
    val webdavOn: Boolean = false,
    val webdavUser: String = "",
    val webdavPass: String = "",
    val webdavAddress: String = "",
)

class T2DViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app
    private val work = File(app.cacheDir, "t2d").apply { mkdirs() }
    private val thumbDir = File(app.cacheDir, "thumbs").apply { mkdirs() }
    private val prefs = PrefsStore(app)
    private val tg = TelegramRepo(app.filesDir)

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private var chatId = 0L
    private var pinned: Pair<Long, ByteArray>? = null // (db.json message id, bytes)
    private var metaKey: ByteArray? = null
    private var db: Db? = null
    private var removeOriginals = false
    private val pendingDelete = mutableListOf<Uri>()
    private var backupJob: Job? = null
    private var restoreJob: Job? = null
    private var nextTransferId = 1L

    init {
        _ui.update {
            it.copy(
                backupPhotos = prefs.getBool("backup_photos", true),
                backupVideos = prefs.getBool("backup_videos", true),
            )
        }
        if (prefs.getBool("webdav_on", false)) startWebDav()
        tg.start()
        viewModelScope.launch { tg.auth.collect { onAuth(it) } }
        viewModelScope.launch { tg.errors.collect { post(it) } }
    }

    // ---------- login ----------

    fun submitPhone(phone: String) {
        prefs.savePhone(phone)
        tg.submitPhone(phone)
    }

    fun submitCode(code: String) = tg.submitCode(code)
    fun submitTgPassword(pw: String) = tg.submitPassword(pw)

    private suspend fun onAuth(s: AuthStep) {
        when (s) {
            AuthStep.Loading -> goTo(Step.Loading, "Connecting to Telegram…")
            AuthStep.Phone -> goTo(Step.Phone, "")
            AuthStep.Code -> goTo(Step.Code, "")
            AuthStep.Password -> goTo(Step.TgPassword, "")
            AuthStep.Ready -> launchSafe { prepare() }
            is AuthStep.Failed -> post(s.msg)
        }
    }

    /** After login: find or create the T2D channel, then choose setup or unlock. */
    private suspend fun prepare() {
        _ui.update { it.copy(phone = prefs.phone()) }
        goTo(Step.Loading, "Finding your T2D channel…")
        chatId = tg.findOrCreateChannel()
        pinned = tg.readPinnedDb(chatId)?.let { it }
        val p = pinned
        if (p == null) {
            goTo(Step.Setup, "")
        } else {
            val hint = Db.header(p.second).hint
            _ui.update { it.copy(step = Step.Unlock, status = "", hint = hint) }
        }
    }

    // ---------- vault setup / unlock ----------

    fun submitSetup(pw: String, confirm: String, hint: String) = launchSafe {
        when {
            pw.length < 8 -> post("Password must be at least 8 characters")
            pw != confirm -> post("Passwords do not match")
            else -> {
                val salt = Crypto.newSalt()
                val mk = Crypto.metaKey(pw, salt)
                val d = Db(salt, Crypto.sha512Hex(pw), hint.trim())
                val f = File(work, "db.json").apply { writeBytes(d.encode(work, mk)) }
                val msgId = tg.sendFile(chatId, f.path)
                tg.pin(chatId, msgId)
                pinned = msgId to f.readBytes()
                metaKey = mk
                db = d
                goTo(Step.Permissions, "")
            }
        }
    }

    fun unlock(pw: String) = launchSafe {
        val p = pinned ?: throw IllegalStateException("Vault not found")
        val h = Db.header(p.second)
        if (Crypto.sha512Hex(pw) != h.pwdHash) {
            post("Wrong password")
            return@launchSafe
        }
        val mk = Crypto.metaKey(pw, h.salt)
        db = Db.decode(work, mk, p.second)
        metaKey = mk
        goTo(Step.Permissions, "")
    }

    /** Called from the permissions screen. */
    fun continueFromPermissions() = enterHome("Vault ready")

    private fun enterHome(status: String) {
        val d = db
        goTo(Step.Home, status)
        _ui.update {
            it.copy(
                hint = d?.hint ?: "",
                archive = d?.entries?.toList() ?: emptyList(),
                showConsent = true,
            )
        }
        val st = _ui.value
        if (MediaPerms.granted(ctx) && (st.backupPhotos || st.backupVideos)) startBackup()
    }

    /** Dialog answer. "Yes" needs the checkbox, so this is always a deliberate choice. */
    fun answerConsent(yes: Boolean) {
        removeOriginals = yes
        _ui.update { it.copy(showConsent = false, removeOriginals = yes) }
    }

    /** Settings switch. Turning it on opens the same confirmation dialog. */
    fun setRemoveOriginals(on: Boolean) {
        if (on) {
            _ui.update { it.copy(showConsent = true) }
        } else {
            removeOriginals = false
            _ui.update { it.copy(removeOriginals = false) }
        }
    }

    fun setBackupPhotos(on: Boolean) {
        prefs.setBool("backup_photos", on)
        _ui.update { it.copy(backupPhotos = on) }
    }

    fun setBackupVideos(on: Boolean) {
        prefs.setBool("backup_videos", on)
        _ui.update { it.copy(backupVideos = on) }
    }

    fun clearDeleteRequest() = _ui.update { it.copy(deleteRequest = null) }

    // ---------- backup ----------

    fun startBackup() {
        if (backupJob?.isActive == true) return
        backupJob = launchSafe {
            if (!MediaPerms.granted(ctx)) {
                post("Allow photo & video access first")
                return@launchSafe
            }
            val mk = metaKey ?: return@launchSafe
            val d = db ?: return@launchSafe
            val st = _ui.value
            val already = d.entries.map { it.mediaId }.toHashSet()
            val todo = MediaScan.list(ctx).filter { item ->
                item.id !in already && when (kindOfMime(item.mime)) {
                    1 -> st.backupPhotos
                    2 -> st.backupVideos
                    else -> false
                }
            }
            _ui.update { it.copy(running = true, done = 0, total = todo.size, status = "Backing up ${todo.size} files…") }

            todo.forEachIndexed { i, item ->
                val tid = addTransfer(item.name, upload = true)
                try {
                    val parts = backupOne(item, mk, tid)
                    val thumb = runCatching { uploadThumb(item, mk) }.getOrDefault(0L)
                    d.entries.add(Entry(item.id, item.name, item.mime, item.size, parts, item.date, thumb))
                    saveDb(d)
                    finishTransfer(tid)
                } catch (e: Exception) {
                    finishTransfer(tid, e.message ?: "Upload failed")
                    throw e
                }
                if (removeOriginals) {
                    pendingDelete += item.uri
                    if (pendingDelete.size >= 10) flushDelete()
                }
                _ui.update { it.copy(done = i + 1, archive = d.entries.toList(), status = "Backed up ${item.name}") }
            }
            flushDelete()
            _ui.update {
                it.copy(running = false, status = if (todo.isEmpty()) "Everything is already backed up" else "Backup complete")
            }
        }
    }

    /** Encrypts straight from the content fd into parts, uploads each, then deletes the local parts. */
    private suspend fun backupOne(item: MediaItem, key: ByteArray, tid: Long): List<Long> {
        val fd = MediaScan.openFd(ctx, item.uri)
        val prefix = File(work, randomName()).path
        val count = NativeCore.encryptFdToParts(key, fd, prefix, Config.PART_BYTES)
        val ids = mutableListOf<Long>()
        try {
            for (i in 1..count) {
                val part = File("$prefix.%03d".format(i))
                // Random names: the channel never shows the original file name.
                val named = File(work, randomName())
                if (!part.renameTo(named)) throw IllegalStateException("Cannot prepare part $i")
                try {
                    ids += tg.sendFile(chatId, named.path)
                } finally {
                    named.delete()
                }
                progressTransfer(tid, i.toFloat() / count)
            }
        } finally {
            for (i in 1..count) File("$prefix.%03d".format(i)).delete()
        }
        return ids
    }

    /** Encrypted JPEG preview, uploaded as its own small message. Returns its message id (0 = none). */
    private suspend fun uploadThumb(item: MediaItem, key: ByteArray): Long {
        val bytes = MediaScan.thumbnail(ctx, item.uri) ?: return 0L
        val enc = Crypto.encryptBytes(work, key, bytes)
        val f = File(work, randomName()).apply { writeBytes(enc) }
        return try {
            tg.sendFile(chatId, f.path)
        } finally {
            f.delete()
        }
    }

    /** Decrypted preview file for the Drive list. Cached. Null if the item has no preview. */
    suspend fun thumbnailFile(e: Entry): File? {
        if (e.thumb == 0L) return null
        val out = File(thumbDir, "${e.mediaId}.jpg")
        if (out.exists()) return out
        val mk = metaKey ?: return null
        return try {
            val (fileId, src) = tg.downloadDocument(chatId, e.thumb)
            val enc = src.readBytes()
            tg.releaseFile(fileId)
            out.writeBytes(Crypto.decryptBytes(work, mk, enc))
            out
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun saveDb(d: Db) {
        val msgId = pinned?.first ?: return
        val mk = metaKey ?: return
        val f = File(work, "db.json").apply { writeBytes(d.encode(work, mk)) }
        tg.replaceDb(chatId, msgId, f.path)
        pinned = msgId to f.readBytes()
    }

    /** Asks Android to confirm deleting uploaded originals (one system dialog per batch). */
    private fun flushDelete() {
        if (pendingDelete.isEmpty()) return
        val batch = pendingDelete.toList()
        pendingDelete.clear()
        val intent = MediaScan.deleteRequest(ctx, batch)
        if (intent != null) _ui.update { it.copy(deleteRequest = intent) }
    }

    // ---------- restore ----------

    fun restore(entries: List<Entry>) {
        if (restoreJob?.isActive == true || entries.isEmpty()) return
        restoreJob = launchSafe {
            val mk = metaKey ?: return@launchSafe
            _ui.update { it.copy(restoring = true, status = "Restoring ${entries.size} file(s)…") }
            for (e in entries) {
                val tid = addTransfer(e.name, upload = false)
                try {
                    restoreOne(e, mk, tid)
                    finishTransfer(tid)
                    _ui.update { it.copy(downloaded = listOf(e.name) + it.downloaded) }
                } catch (ex: Exception) {
                    finishTransfer(tid, ex.message ?: "Restore failed")
                    post("${e.name}: ${ex.message ?: "restore failed"}")
                }
            }
            _ui.update { it.copy(restoring = false, status = "Restore finished. Files are in Downloads/Tele2Drive") }
        }
    }

    /** Downloads parts, joins them, decrypts, and saves to Downloads/Tele2Drive. */
    private suspend fun restoreOne(e: Entry, key: ByteArray, tid: Long) {
        if (e.parts.isEmpty()) throw IllegalStateException("No parts recorded")
        val prefix = File(work, randomName()).path
        val joined = File(work, randomName())
        val clear = File(work, randomName())
        try {
            e.parts.forEachIndexed { i, msgId ->
                val (fileId, src) = tg.downloadDocument(chatId, msgId)
                src.copyTo(File("$prefix.%03d".format(i + 1)), overwrite = true)
                tg.releaseFile(fileId)
                progressTransfer(tid, (i + 1).toFloat() / e.parts.size)
            }
            NativeCore.concatParts(prefix, e.parts.size, joined.path)
            NativeCore.decryptFile(key, joined.path, clear.path)
            saveToDownloads(ctx, clear, e.name, e.mime)
        } finally {
            joined.delete()
            clear.delete()
            for (i in 1..e.parts.size) File("$prefix.%03d".format(i)).delete()
        }
    }

    // ---------- transfers ----------

    private fun addTransfer(name: String, upload: Boolean): Long {
        val id = nextTransferId++
        _ui.update { it.copy(transfers = listOf(Transfer(id, name, upload, 0f, false)) + it.transfers.take(49)) }
        return id
    }

    private fun progressTransfer(id: Long, p: Float) = _ui.update { s ->
        s.copy(transfers = s.transfers.map { if (it.id == id) it.copy(progress = p) else it })
    }

    private fun finishTransfer(id: Long, error: String? = null) = _ui.update { s ->
        s.copy(transfers = s.transfers.map {
            if (it.id == id) it.copy(progress = if (error == null) 1f else it.progress, done = true, error = error) else it
        })
    }

    // ---------- WebDAV file server ----------

    fun setWebDav(on: Boolean) {
        prefs.setBool("webdav_on", on)
        if (on) {
            startWebDav()
        } else {
            WebDavController.stop()
            _ui.update { it.copy(webdavOn = false, webdavAddress = "") }
        }
    }

    fun regenerateWebDavPassword() {
        prefs.setString("webdav_pass", randomPass())
        if (WebDavController.running) startWebDav()
    }

    private fun startWebDav() {
        if (!Perms.allFiles()) {
            prefs.setBool("webdav_on", false)
            _ui.update { it.copy(webdavOn = false) }
            post("Allow all files access first (Settings → Permissions)")
            return
        }
        val user = prefs.getString("webdav_user", "tele2drive")
        val pass = prefs.getString("webdav_pass", "").ifBlank { randomPass().also { prefs.setString("webdav_pass", it) } }
        try {
            WebDavController.start(WEBDAV_PORT, user, pass)
            val host = WebDavController.lanAddress() ?: "phone-ip"
            _ui.update {
                it.copy(webdavOn = true, webdavUser = user, webdavPass = pass, webdavAddress = "http://$host:$WEBDAV_PORT/")
            }
        } catch (e: Exception) {
            prefs.setBool("webdav_on", false)
            _ui.update { it.copy(webdavOn = false) }
            post("File server failed to start: ${e.message ?: "unknown error"}")
        }
    }

    private fun randomPass(): String {
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val rng = SecureRandom()
        return (1..16).map { alphabet[rng.nextInt(alphabet.length)] }.joinToString("")
    }

    // ---------- helpers ----------

    private fun randomName(): String = ByteArray(12).also { SecureRandom().nextBytes(it) }.toHex()

    private fun goTo(step: Step, status: String) =
        _ui.update { it.copy(step = step, status = status, error = null) }

    private fun post(msg: String) = _ui.update { it.copy(error = msg) }

    private fun launchSafe(block: suspend () -> Unit): Job =
        viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: Exception) {
                post(e.message ?: "Something went wrong")
            }
        }
}

private const val WEBDAV_PORT = 8080

/** 1 = photo, 2 = video, 3 = other. */
private fun kindOfMime(mime: String): Int = when {
    mime.startsWith("image/") -> 1
    mime.startsWith("video/") -> 2
    else -> 3
}
