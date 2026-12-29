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
import android.content.Intent
import com.tele2drive.app.webdav.WebDavController
import com.tele2drive.app.webdav.FtpController
import com.tele2drive.app.webdav.WebDavService
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import com.tele2drive.app.media.saveToDownloads
import com.tele2drive.app.telegram.AuthStep
import com.tele2drive.app.telegram.TelegramRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.security.SecureRandom
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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

/** Telegram proxy settings. type: "none", "socks5" or "mtproto". */
data class ProxyCfg(
    val type: String = "none",
    val host: String = "",
    val port: String = "",
    val user: String = "",
    val secret: String = "",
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
    val proxy: ProxyCfg = ProxyCfg(),
    val stopping: Boolean = false,
    val webdavStatus: String = "Off",
    val webdavPort: Int = 8080,
    val ftpOn: Boolean = false,
    val ftpPort: Int = 2121,
    val ftpPass: String = "",
    val ftpAddress: String = "",
    val ftpStatus: String = "Off",
    val botMode: Boolean = false,
)

class T2DViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app
    private val work = File(app.cacheDir, "t2d").apply { mkdirs() }
    private val thumbDir = File(app.cacheDir, "thumbs").apply { mkdirs() }
    private val ftpCache = File(app.cacheDir, "ftp-cache").apply { mkdirs() }
    private val prefs = PrefsStore(app)
    /** Bot mode is removed: uploads always use the user account. */
    private val botMode = false
    private var tg = TelegramRepo(app.filesDir, if (botMode) "bot" else "user")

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
                botMode = botMode,
            )
        }
        tg.start()
        _ui.update { it.copy(proxy = loadProxy()) }
        applyProxy(loadProxy())
        ensureServerPasswords()
        refreshServerUi()
        applyServers()
        viewModelScope.launch { tg.auth.collect { onAuth(it) } }
        viewModelScope.launch { tg.errors.collect { post(it) } }
        viewModelScope.launch { tg.floodWait.collect { post("Telegram limited logins. Wait ${it / 60} min before trying again.") } }
        viewModelScope.launch { tg.sessionEnded.collect { onSessionEnded() } }
        viewModelScope.launch { WebDavController.status.collect { st -> _ui.update { it.copy(webdavStatus = st) } } }
        viewModelScope.launch { FtpController.status.collect { st -> _ui.update { it.copy(ftpStatus = st) } } }
    }

    // ---------- login ----------

    fun submitPhone(phone: String) {
        prefs.savePhone(phone)
        _ui.update { it.copy(error = "Sending code…") }
        tg.submitPhone(phone)
    }

    fun submitCode(code: String) = tg.submitCode(code)
    fun submitTgPassword(pw: String) = tg.submitPassword(pw)






    /** Resign button: log out of Telegram. The app restarts to the login screen. */
    fun logOut() {
        tg.logOut()
    }

    /** Session ended (here or on another device): forget the bot token and start over. */
    private fun onSessionEnded() {
        restartApp()
    }


    private fun restartApp() {
        val i = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return
        i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ctx.startActivity(i)
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private suspend fun onAuth(s: AuthStep) {
        when (s) {
            AuthStep.Loading -> goTo(Step.Loading, "Connecting to Telegram…")
            is AuthStep.Info -> goTo(Step.Loading, s.msg)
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
            SecureStore.load(prefs)?.let { unlock(it) } // remembered password: unlock automatically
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
                File(ctx.filesDir, "db_message_id_${if (botMode) "bot" else "user"}").writeText(msgId.toString())
                pinned = msgId to f.readBytes()
                metaKey = mk
                db = d
                SecureStore.save(prefs, pw)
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
        db?.let { d -> launchSafe { mergeBotEntries(d, mk) } }
        SecureStore.save(prefs, pw)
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

    private var stopRequested = false

    /** Telegram message ids sent for the file in progress, so a hard stop can wipe them. */
    private val inFlight = java.util.concurrent.ConcurrentLinkedQueue<Long>()

    /** Finishes the file in progress, then stops. Nothing is cut off mid-upload. */
    fun requestStopBackup() {
        stopRequested = true
        _ui.update { it.copy(stopping = true, status = "Stopping after the current file…") }
    }

    /** Hold: stop now, cancel the file in progress and delete its parts from Telegram. */
    fun requestHardStop() {
        stopRequested = true
        val job = backupJob
        _ui.update { it.copy(stopping = true, status = "Stopping now…") }
        launchSafe {
            job?.cancelAndJoin()
            val ids = inFlight.toList().toLongArray()
            inFlight.clear()
            if (ids.isNotEmpty()) tg.deleteMessages(chatId, ids)
            _ui.update { it.copy(running = false, stopping = false, status = "Stopped. The file in progress was removed from Telegram.") }
        }
    }

    fun startBackup() {
        if (backupJob?.isActive == true) return
        stopRequested = false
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
                    else -> true // any other file is always backed up
                }
            }
            _ui.update {
                it.copy(running = true, stopping = false, done = 0, total = todo.size, status = "Backing up ${todo.size} files…")
            }

            for ((i, item) in todo.withIndex()) {
                if (stopRequested) break
                val tid = addTransfer(item.name, upload = true)
                inFlight.clear()
                try {
                    val parts = backupOne(item, mk, tid)
                    val thumb = runCatching { previewFor(item.uri, mk) }.getOrDefault(0L)
                    d.entries.add(Entry(item.id, item.name, item.mime, item.size, parts, item.date, thumb, botMode))
                    saveDb(d)
                    inFlight.clear()
                    finishTransfer(tid)
                } catch (e: Exception) {
                    finishTransfer(tid, e.message ?: "Upload failed")
                    throw e
                }
                if (removeOriginals) {
                    if (kindOfMime(item.mime) == 3) {
                        // MediaStore only deletes photos and videos; other files are removed directly.
                        // All-files access (granted at setup) makes this allowed.
                        runCatching { File("/storage/emulated/0/${item.name}").delete() }
                    } else {
                        pendingDelete += item.uri
                        if (pendingDelete.size >= 10) flushDelete()
                    }
                }
                _ui.update { it.copy(done = i + 1, archive = d.entries.toList(), status = "Backed up ${item.name}") }
            }
            if (!stopRequested) backfillPreviews(d, mk)
            flushDelete()
            _ui.update {
                it.copy(
                    running = false,
                    stopping = false,
                    status = when {
                        stopRequested -> "Stopped. Files uploaded so far are safe."
                        todo.isEmpty() -> "Everything is already backed up"
                        else -> "Backup complete"
                    },
                )
            }
        }
    }

    /** Adds previews to archived items that have none (backups made before previews existed). */
    private suspend fun backfillPreviews(d: Db, key: ByteArray) {
        if (d.entries.none { it.thumb == 0L }) return
        val byId = MediaScan.list(ctx).associateBy { it.id }
        var changed = 0
        for (idx in d.entries.indices) {
            if (stopRequested) break
            val e = d.entries[idx]
            if (e.thumb != 0L) continue
            val item = byId[e.mediaId] ?: continue // original already deleted from the phone
            val tid = runCatching { previewFor(item.uri, key) }.getOrDefault(0L)
            if (tid != 0L) {
                d.entries[idx] = e.copy(thumb = tid)
                changed++
                if (changed % 20 == 0) saveDb(d)
            }
        }
        if (changed > 0) saveDb(d)
    }

    /** Encrypts the file into parts, uploads up to UPLOAD_PARALLELISM parts at once, then deletes local copies. */
    private suspend fun backupOne(item: MediaItem, key: ByteArray, tid: Long): List<Long> =
        uploadFd(MediaScan.openFd(ctx, item.uri), key, tid, item.size)

    /** One upload in progress: parts are sent as they are produced, so only one part is on disk at a time. */
    private class PartUpload(val tid: Long, val total: Long, val ids: MutableList<Long>) {
        var bytes = 0L
    }
    /** Uploads in progress, by handle: several FTP transfers can run at once, each with its own state. */
    private val uploads = java.util.concurrent.ConcurrentHashMap<Long, PartUpload>()
    private val nextHandle = java.util.concurrent.atomic.AtomicLong(1)

    /** Native side calls this when a part is finished. Uploads it, then deletes the local copy. */
    fun uploadPartBlocking(handle: Long, path: String) {
        val up = uploads[handle] ?: throw IllegalStateException("upload is no longer running")
        val part = File(path)
        val named = File(work, randomName())   // random name: the channel never shows the original name
        if (!part.renameTo(named)) throw IllegalStateException("Cannot prepare part")
        try {
            val id = runBlocking { tg.sendFile(chatId, named.path) }
            inFlight += id
            up.ids += id
            up.bytes += named.length()
        } finally {
            named.delete()
        }
        if (up.total > 0) progressTransfer(up.tid, (up.bytes.toFloat() / up.total).coerceAtMost(1f))
    }

    /** Encrypts an open file descriptor and uploads it part by part. Returns the message ids in order. */
    private suspend fun uploadFd(fd: Int, key: ByteArray, tid: Long, total: Long = 0L): List<Long> =
        withContext(Dispatchers.IO) {
            val prefix = File(work, randomName()).path
            val up = PartUpload(tid, total, mutableListOf())
            val handle = nextHandle.getAndIncrement()
            uploads[handle] = up
            try {
                NativeCore.encryptFdToParts(key, fd, prefix, partBytes(), handle) // throws on failure
                up.ids
            } catch (ex: Exception) {
                // Failed mid-file: remove what was already uploaded so nothing is left half-written.
                runCatching { tg.deleteMessages(chatId, up.ids.toLongArray()) }
                throw ex
            } finally {
                uploads.remove(handle)
                val base = File(prefix).name
                work.listFiles { f -> f.name.startsWith("$base.") }?.forEach { it.delete() }
            }
        }

    /** Creates the encrypted preview for one media URI and uploads it. Returns its message id, or 0 if none. */
    private suspend fun previewFor(uri: Uri, key: ByteArray): Long {
        val bytes = MediaScan.thumbnail(ctx, uri) ?: return 0L
        val enc = Crypto.encryptBytes(work, key, bytes)
        val f = File(work, randomName()).apply { writeBytes(enc) }
        return try {
            tg.sendFile(chatId, f.path).also { inFlight += it }
        } finally {
            f.delete()
        }
    }

    /** Removes one file from Telegram (its parts and preview), then from the index. */
    fun deleteFromArchive(e: Entry) = launchSafe { deleteEntry(e) }

    private suspend fun deleteEntry(e: Entry) {
        val d = db ?: return
        // Index first: if saving fails the file stays whole. If only the Telegram delete fails,
        // the leftover messages are unused and nothing in the archive points at them (no ghosts).
        d.entries.removeAll { it.mediaId == e.mediaId }
        saveDb(d)
        val ids = (e.parts + e.thumb).filter { it != 0L }.toLongArray()
        runCatching { tg.deleteMessages(chatId, ids) }
        _ui.update { it.copy(archive = d.entries.toList(), status = "Deleted ${e.name}") }
    }

    /** Index entries at [path] (a file) or under [path]/ (a folder), including folder markers. */
    private fun under(d: Db, path: String): List<Int> =
        d.entries.indices.filter { val n = d.entries[it].name; n == path || n.startsWith("$path/") }

    /** Renames or moves a file or a whole folder. Only the index changes; nothing is re-uploaded. */
    fun ftpRename(from: String, to: String): String {
        val d = awaitDb() ?: return "Vault is not ready"
        val moving = under(d, from)
        if (moving.isEmpty()) return "No such file or folder"
        val targets = moving.map { to + d.entries[it].name.substring(from.length) }
        val others = d.entries.indices.filter { it !in moving }.map { d.entries[it].name }.toSet()
        if (targets.any { it in others }) return "A file with that name already exists"
        val old = moving.map { d.entries[it] }
        moving.forEachIndexed { k, i -> d.entries[i] = old[k].copy(name = targets[k]) }
        return runBlocking(Dispatchers.IO) {
            try {
                saveDb(d)
                _ui.update { it.copy(archive = d.entries.toList(), status = "Moved to $to") }
                ""
            } catch (ex: Exception) {
                moving.forEachIndexed { k, i -> d.entries[i] = old[k] }
                ex.message ?: "Rename failed"
            }
        }
    }

    /** Creates an empty folder: a marker entry with no parts. */
    fun ftpMkdir(path: String): String {
        val d = awaitDb() ?: return "Vault is not ready"
        if (under(d, path).isNotEmpty()) return ""
        d.entries.add(Entry(-System.nanoTime(), path, DIR_MIME, 0, emptyList(), System.currentTimeMillis() / 1000, 0))
        return runBlocking(Dispatchers.IO) {
            try {
                saveDb(d)
                _ui.update { it.copy(archive = d.entries.toList(), status = "Created folder $path") }
                ""
            } catch (ex: Exception) {
                d.entries.removeAll { it.name == path && it.mime == DIR_MIME }
                ex.message ?: "Create folder failed"
            }
        }
    }

    /** Deletes a folder and everything in it, from Telegram and the index. */
    fun ftpRmdir(path: String): String {
        val d = awaitDb() ?: return "Vault is not ready"
        val victims = under(d, path).map { d.entries[it] }
        if (victims.isEmpty()) return "No such folder"
        return runBlocking(Dispatchers.IO) {
            try {
                for (e in victims) deleteEntry(e)
                ""
            } catch (ex: Exception) {
                ex.message ?: "Delete failed"
            }
        }
    }

    private fun partBytes(): Long = if (botMode) Config.BOT_PART_BYTES else Config.UPLOAD_PART_BYTES

    /**
     * Bot entries are merged by the user account: download the bot parts, join them, cut the
     * encrypted stream into 1.99 GB parts, upload those as the user, then delete the bot messages.
     */
    private suspend fun mergeBotEntries(d: Db, key: ByteArray) {
        for (idx in d.entries.indices) {
            val e = d.entries[idx]
            if (!e.bot || e.parts.isEmpty()) continue
            post("Merging ${e.name} into large parts…")
            val prefix = File(work, randomName()).path
            val joined = File(work, randomName())
            val newParts = mutableListOf<Long>()
            try {
                e.parts.forEachIndexed { i, msgId ->
                    val (fileId, src) = tg.downloadDocument(chatId, msgId)
                    src.copyTo(File("$prefix.%03d".format(i + 1)), overwrite = true)
                    tg.releaseFile(fileId)
                }
                NativeCore.concatParts(prefix, e.parts.size, joined.path)
                for (f in splitFile(joined, Config.PART_BYTES, File(work, randomName()).path)) {
                    try {
                        newParts += tg.sendFile(chatId, f.path)
                    } finally {
                        f.delete()
                    }
                }
            } catch (ex: Exception) {
                // Keep the bot version; remove what the user account uploaded so far.
                runCatching { tg.deleteMessages(chatId, newParts.toLongArray()) }
                post("Merge of ${e.name} waits: ${ex.message ?: "error"}")
                continue
            } finally {
                joined.delete()
                for (i in 1..e.parts.size) File("$prefix.%03d".format(i)).delete()
            }
            // Only once every new part is in place: switch the entry, then remove the bot messages.
            d.entries[idx] = e.copy(parts = newParts, bot = false)
            saveDb(d)
            runCatching { tg.deleteMessages(chatId, e.parts.toLongArray()) }
            _ui.update { it.copy(archive = d.entries.toList(), status = "Merged ${e.name}") }
        }
    }

    /** Cuts [src] into consecutive slices of at most [partBytes]. Joining them in order gives [src] back. */
    private fun splitFile(src: File, partBytes: Long, prefix: String): List<File> {
        val out = mutableListOf<File>()
        val buf = ByteArray(1 shl 20)
        src.inputStream().use { input ->
            var idx = 0
            while (true) {
                val f = File("$prefix.%03d".format(++idx))
                var written = 0L
                f.outputStream().use { o ->
                    while (written < partBytes) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), partBytes - written).toInt())
                        if (n < 0) break
                        o.write(buf, 0, n)
                        written += n
                    }
                }
                if (written == 0L) {
                    f.delete()
                    break
                }
                out += f
                if (written < partBytes) break
            }
        }
        return out
    }

    // ---------- FTP bridge: called from the Rust FTP server on its own thread ----------

    /**
     * FTP/WebDAV calls can arrive while Telegram is still connecting and the vault is still unlocking
     * (e.g. right after the phone boots, with the app closed). Wait for that instead of answering empty.
     */
    private fun awaitDb(): Db? {
        val until = System.currentTimeMillis() + 60_000
        while (db == null && System.currentTimeMillis() < until) Thread.sleep(250)
        return db
    }

    /** One line per archived file: name, size, modified seconds * 1000. Live from the index. */
    fun ftpList(): String {
        val d = awaitDb() ?: return ""
        return d.entries.joinToString("\n") { e ->
            "${e.name.replace('\t', ' ').replace('\n', ' ')}\t${e.size}\t${e.date * 1000}\t${if (e.mime == DIR_MIME) "d" else ""}"
        }
    }

    /** Decrypts an archived file into the FTP cache and returns its path, or "" if it is not there. */
    fun ftpFetch(name: String): String {
        val e = awaitDb()?.entries?.firstOrNull { it.name == name } ?: return ""
        return runBlocking(Dispatchers.IO) {
            val mk = metaKey ?: return@runBlocking ""
            val out = File(ftpCache, "${e.mediaId}-${e.name.replace('/', '_')}")
            if (!out.exists()) {
                val tmp = File(work, randomName())
                fetchEntryTo(e, mk, tmp)
                tmp.renameTo(out)
            }
            out.path
        }
    }

    /** Downloads, joins and decrypts one archived file into [dest]. */
    private suspend fun fetchEntryTo(e: Entry, key: ByteArray, dest: File) {
        if (e.parts.isEmpty()) throw IllegalStateException("No parts recorded")
        val prefix = File(work, randomName()).path
        val joined = File(work, randomName())
        try {
            e.parts.forEachIndexed { i, msgId ->
                val (fileId, src) = tg.downloadDocument(chatId, msgId)
                src.copyTo(File("$prefix.%03d".format(i + 1)), overwrite = true)
                tg.releaseFile(fileId)
            }
            NativeCore.concatParts(prefix, e.parts.size, joined.path)
            NativeCore.decryptFile(key, joined.path, dest.path)
        } finally {
            joined.delete()
            for (i in 1..e.parts.size) File("$prefix.%03d".format(i)).delete()
        }
    }

    /** Encrypts a file that FTP uploaded and backs it up to the channel. Returns "" or the error. */
    /** Files received over FTP wait here until the background worker uploads them to Telegram. */
    private val ftpQueue = kotlinx.coroutines.channels.Channel<Pair<String, String>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    /** Paths already in the queue: a file is queued once, whether it came from the startup scan or from FTP. */
    private val queuedPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun enqueue(name: String, path: String) {
        if (queuedPaths.add(path)) ftpQueue.trySend(name to path)
    }

    /** One worker, one file at a time, in the order they arrived. Survives a vault lock (waits for it). */
    private val ftpWorker = viewModelScope.launch(Dispatchers.IO) {
        // Files still queued from before a restart go first.
        File(ctx.filesDir, "ftp-queue").listFiles()?.forEach { f ->
            val name = java.net.URLDecoder.decode(f.name.substringBeforeLast('.'), "UTF-8")
            enqueue(name, f.path)
        }
        var sinceSave = 0
        for ((name, path) in ftpQueue) {
            while (metaKey == null || db == null) delay(1_000)
            if (File(path).exists()) uploadQueued(name, path, saveIndex = false)
            queuedPaths.remove(path)
            sinceSave++
            // Saving the index re-uploads db.json, so do it in batches, and once when the queue empties.
            if (sinceSave >= 25 || queuedPaths.isEmpty()) {
                db?.let { saveDb(it) }
                sinceSave = 0
            }
        }
    }

    /** FTP STOR: take the file off the connection right away, so the phone can send the next one. */
    fun ftpStore(name: String, path: String): String {
        val q = File(ctx.filesDir, "ftp-queue").apply { mkdirs() }
        val dest = File(q, java.net.URLEncoder.encode(name, "UTF-8") + "." + randomName())
        val src = File(path)
        try {
            if (!src.renameTo(dest)) {
                src.copyTo(dest, overwrite = true)
                src.delete()
            }
        } catch (ex: Exception) {
            return ex.message ?: "Could not queue upload"
        }
        enqueue(name, dest.path)
        _ui.update { it.copy(status = "Queued $name for Telegram") }
        return ""
    }

    /** Encrypts and uploads one queued file, then adds it to the index. */
    private suspend fun uploadQueued(name: String, path: String, saveIndex: Boolean = true) {
        val mk = metaKey ?: return
        val d = db ?: return
        val f = File(path)
        val tid = addTransfer(name, upload = true)
        try {
            val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).detachFd()
            val parts = uploadFd(fd, mk, tid, f.length())
            finishTransfer(tid)
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
            // Negative id: never collides with MediaStore ids, which are positive.
            d.entries.add(Entry(-System.nanoTime(), name, mime, f.length(), parts, System.currentTimeMillis() / 1000, 0, botMode))
            if (saveIndex) saveDb(d)
            _ui.update { it.copy(archive = d.entries.toList(), status = "Uploaded $name · ${queuedPaths.size} left in queue") }
        } catch (e: Exception) {
            finishTransfer(tid, e.message ?: "Upload failed")
        } finally {
            f.delete()
        }
    }

    /** Deletes one archived file by name. Returns "" or the error. */
    fun ftpDelete(name: String): String {
        val e = db?.entries?.firstOrNull { it.name == name } ?: return "No such file"
        return runBlocking(Dispatchers.IO) {
            try {
                deleteEntry(e)
                ""
            } catch (ex: Exception) {
                ex.message ?: "Delete failed"
            }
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

    fun restore(all: List<Entry>) {
        val entries = all.filter { it.mime != DIR_MIME }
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
            restoreToPhone(e, clear)
        } finally {
            joined.delete()
            clear.delete()
            for (i in 1..e.parts.size) File("$prefix.%03d".format(i)).delete()
        }
    }

    /** Writes a restored file back to its original path on the phone (all-files access). */
    private fun restoreToPhone(e: Entry, src: File) {
        val base = File("/storage/emulated/0/${e.name}")
        base.parentFile?.mkdirs()
        var dest = base
        var i = 1
        while (dest.exists()) {
            dest = File(base.parentFile, "${base.nameWithoutExtension} (restored $i).${base.extension}".trimEnd('.'))
            i++
        }
        src.copyTo(dest)
        android.media.MediaScannerConnection.scanFile(ctx, arrayOf(dest.path), null, null)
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

    // ---------- servers: WebDAV + FTP ----------

    private fun ensureServerPasswords() {
        if (prefs.getString("webdav_pass", "").isBlank()) prefs.setString("webdav_pass", randomPass())
        if (prefs.getString("ftp_pass", "").isBlank()) prefs.setString("ftp_pass", randomPass())
    }

    /** Copies the saved server settings into the UI state. */
    private fun refreshServerUi() {
        val host = "127.0.0.1" // servers listen on loopback only
        val wPort = prefs.getString("webdav_port", "8080").toIntOrNull() ?: 8080
        val fPort = prefs.getString("ftp_port", "2121").toIntOrNull() ?: 2121
        _ui.update {
            it.copy(
                webdavOn = prefs.getBool("webdav_on", true),
                webdavUser = "tele2drive",
                webdavPass = prefs.getString("webdav_pass", ""),
                webdavPort = wPort,
                webdavAddress = "http://$host:$wPort/",
                ftpOn = prefs.getBool("ftp_on", false),
                ftpPass = prefs.getString("ftp_pass", ""),
                ftpPort = fPort,
                ftpAddress = "ftp://$host:$fPort",
            )
        }
    }

    /** Starts, restarts or stops the foreground service that runs the servers that are switched on. */
    private fun applyServers() {
        val wanted = prefs.getBool("webdav_on", true) || prefs.getBool("ftp_on", false)
        if (!wanted) {
            ctx.stopService(Intent(ctx, WebDavService::class.java))
            return
        }
        try {
            ctx.startForegroundService(Intent(ctx, WebDavService::class.java))
        } catch (e: Exception) {
            post("Servers failed to start: ${e.message ?: "unknown error"}")
        }
    }

    fun setWebDav(on: Boolean) {
        prefs.setBool("webdav_on", on)
        applyServers()
        refreshServerUi()
    }

    fun setFtp(on: Boolean) {
        prefs.setBool("ftp_on", on)
        applyServers()
        refreshServerUi()
    }

    fun saveWebDav(port: Int, pass: String) = saveServer("webdav", port, pass)

    fun saveFtp(port: Int, pass: String) = saveServer("ftp", port, pass)

    private fun saveServer(name: String, port: Int, pass: String) {
        if (port !in 1024..65535) {
            post("Port must be between 1024 and 65535")
            return
        }
        if (pass.length < 4) {
            post("Password must be at least 4 characters")
            return
        }
        prefs.setString("${name}_port", port.toString())
        prefs.setString("${name}_pass", pass)
        applyServers()
        refreshServerUi()
    }

    private fun randomPass(): String {
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val rng = SecureRandom()
        return (1..16).map { alphabet[rng.nextInt(alphabet.length)] }.joinToString("")
    }

    // ---------- proxy ----------

    private fun loadProxy(): ProxyCfg = ProxyCfg(
        type = prefs.getString("proxy_type", "none"),
        host = prefs.getString("proxy_host", ""),
        port = prefs.getString("proxy_port", ""),
        user = prefs.getString("proxy_user", ""),
        secret = prefs.getString("proxy_secret", ""),
    )

    fun saveProxy(cfg: ProxyCfg) {
        prefs.setString("proxy_type", cfg.type)
        prefs.setString("proxy_host", cfg.host)
        prefs.setString("proxy_port", cfg.port)
        prefs.setString("proxy_user", cfg.user)
        prefs.setString("proxy_secret", cfg.secret)
        _ui.update { it.copy(proxy = cfg) }
        applyProxy(cfg)
    }

    private fun applyProxy(cfg: ProxyCfg) {
        launchSafe {
            tg.applyProxy(cfg.type, cfg.host, cfg.port.toIntOrNull() ?: 0, cfg.user, cfg.secret)
        }
    }

    // ---------- helpers ----------

    private fun randomName(): String = ByteArray(12).also { SecureRandom().nextBytes(it) }.toHex()

    private fun goTo(step: Step, status: String) {
        _ui.update { it.copy(step = step, status = status, error = null) }
    }

    private fun post(msg: String) {
        _ui.update { it.copy(error = msg) }
    }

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
private const val UPLOAD_PARALLELISM = 4

const val DIR_MIME = "inode/directory"

/** 1 = photo, 2 = video, 3 = other. */
private fun kindOfMime(mime: String): Int = when {
    mime.startsWith("image/") -> 1
    mime.startsWith("video/") -> 2
    else -> 3
}

/**
 * Remembers the vault password between launches. The password is encrypted with a key
 * held in Android Keystore, so the preferences file never contains it as plain text.
 */
object SecureStore {
    private const val ALIAS = "t2d_vault_pw"
    private const val PREF = "vault_pw"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun key(create: Boolean): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    fun save(prefs: PrefsStore, password: String) {
        try {
            val c = Cipher.getInstance(TRANSFORM)
            c.init(Cipher.ENCRYPT_MODE, key(true))
            val enc = c.doFinal(password.toByteArray(Charsets.UTF_8))
            prefs.setString(PREF, Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(enc, Base64.NO_WRAP))
        } catch (_: Exception) {
            prefs.setString(PREF, "")
        }
    }

    fun load(prefs: PrefsStore): String? {
        val raw = prefs.getString(PREF, "")
        if (raw.isNullOrBlank()) return null
        return try {
            val parts = raw.split(":", limit = 2)
            val k = key(false) ?: return null
            val c = Cipher.getInstance(TRANSFORM)
            c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * One engine per process. The Telegram client and the unlocked vault live here, not in a screen,
 * so the foreground service keeps them running after the app is closed.
 */
object T2DEngine {
    @Volatile
    private var appRef: android.app.Application? = null

    fun init(app: android.app.Application) {
        if (appRef == null) appRef = app
    }

    val app: android.app.Application
        get() = appRef ?: error("T2DEngine is not initialised")

    val vm: T2DViewModel by lazy { T2DViewModel(app) }
}
