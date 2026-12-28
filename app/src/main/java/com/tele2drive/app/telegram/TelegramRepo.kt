package com.tele2drive.app.telegram

import android.os.Build
import com.tele2drive.app.Config
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface AuthStep {
    object Loading : AuthStep
    object Phone : AuthStep
    object Code : AuthStep
    object Password : AuthStep
    object Ready : AuthStep
    class Info(val msg: String) : AuthStep
    class Failed(val msg: String) : AuthStep
}

/**
 * Thin wrapper over TDLib (Telegram's official client library).
 * Everything here is "one user's account, one private channel".
 */
class TelegramRepo(private val filesDir: File, private val slot: String = "user") {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var client: Client? = null
    private val pendingSends = ConcurrentHashMap<Long, CompletableDeferred<Long>>()

    private val _auth = MutableStateFlow<AuthStep>(AuthStep.Loading)
    val auth: StateFlow<AuthStep> = _auth.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    /** Telegram asked us to wait this many seconds before another login code (FloodWait). */
    private val _floodWait = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val floodWait: SharedFlow<Int> = _floodWait.asSharedFlow()

    fun start() {
        if (client != null) return
        Client.execute(TdApi.SetLogVerbosityLevel(1))
        client = Client.create({ onUpdate(it) }, null, null)
    }

    // ---------- login ----------

    fun submitPhone(phone: String) = io {
        // Telegram normally answers in a second or two. If it does not, say so instead of hanging.
        try {
            withTimeout(20_000) { send(TdApi.SetAuthenticationPhoneNumber(phone, null)) }
        } catch (e: Exception) {
            val m = e.message ?: ""
            if (m.startsWith("Too Many Requests")) {
                _floodWait.tryEmit(Regex("\\d+").find(m)?.value?.toIntOrNull() ?: 0)
            } else {
                throw e
            }
        }
    }

    /** Logs the bot in with its token. TDLib then goes straight to Ready. */
    fun submitBotToken(token: String) = io { send(TdApi.CheckAuthenticationBotToken(token)) }

    /** Bot only: a "/t2d" message in the channel saves the channel id so the bot can work there. */
    private fun onNewMessage(m: TdApi.Message) {
        if (slot != "bot") return
        val text = (m.content as? TdApi.MessageText)?.text?.text?.trim() ?: return
        if (!text.startsWith("/t2d")) return
        File(filesDir, "bot_channel_id").writeText(m.chatId.toString())
        io {
            // Bots cannot edit a user's message, so remove the command and post a ✅ that disappears.
            runCatching { send(TdApi.DeleteMessages(m.chatId, longArrayOf(m.id), true)) }
            val ok = send(
                TdApi.SendMessage(
                    m.chatId, null, null, null, null,
                    TdApi.InputMessageText(TdApi.FormattedText("✅", null), null, false),
                )
            )
            delay(4_000)
            runCatching { send(TdApi.DeleteMessages(m.chatId, longArrayOf(ok.id), true)) }
        }
    }
    fun submitCode(code: String) = io { send(TdApi.CheckAuthenticationCode(code)) }
    fun submitPassword(pw: String) = io { send(TdApi.CheckAuthenticationPassword(pw)) }

    private fun onUpdate(obj: TdApi.Object) {
        when (obj) {
            is TdApi.UpdateAuthorizationState -> when (obj.authorizationState) {
                is TdApi.AuthorizationStateWaitTdlibParameters -> io { send(tdParams()) }
                is TdApi.AuthorizationStateWaitPhoneNumber -> _auth.value = AuthStep.Phone
                is TdApi.AuthorizationStateWaitCode -> _auth.value = AuthStep.Code
                is TdApi.AuthorizationStateWaitPassword -> _auth.value = AuthStep.Password
                is TdApi.AuthorizationStateReady -> _auth.value = AuthStep.Ready
                is TdApi.AuthorizationStateClosed -> _auth.value = AuthStep.Failed("Telegram session closed")
                is TdApi.AuthorizationStateWaitOtherDeviceConfirmation ->
                    _auth.value = AuthStep.Info("Confirm this login in your Telegram app on another device.")
                is TdApi.AuthorizationStateWaitRegistration ->
                    _auth.value = AuthStep.Failed("This number has no Telegram account. Sign up in the Telegram app first.")
                is TdApi.AuthorizationStateWaitEmailAddress, is TdApi.AuthorizationStateWaitEmailCode ->
                    _auth.value = AuthStep.Failed("Telegram asks for an email login, which this app does not support yet.")
                is TdApi.AuthorizationStateLoggingOut, is TdApi.AuthorizationStateClosing ->
                    _auth.value = AuthStep.Info("Closing Telegram session…")
                else -> _errors.tryEmit("Unexpected Telegram login step: ${obj.authorizationState.javaClass.simpleName}")
            }
            is TdApi.UpdateNewMessage -> onNewMessage(obj.message)
            is TdApi.UpdateMessageSendSucceeded ->
                pendingSends.remove(obj.oldMessageId)?.complete(obj.message.id)
            is TdApi.UpdateMessageSendFailed ->
                pendingSends.remove(obj.oldMessageId)?.completeExceptionally(IllegalStateException(obj.error?.message ?: "Send failed"))
            else -> Unit
        }
    }

    private fun tdParams() = TdApi.SetTdlibParameters().apply {
        useTestDc = false
        // The user account keeps its original database; the bot gets its own, so both can exist.
        databaseDirectory = File(filesDir, if (slot == "user") "tdlib-db" else "tdlib-db-$slot").path
        filesDirectory = File(filesDir, if (slot == "user") "tdlib-files" else "tdlib-files-$slot").path
        useFileDatabase = true
        useChatInfoDatabase = true
        useMessageDatabase = true
        useSecretChats = false
        apiId = Config.API_ID
        apiHash = Config.API_HASH
        systemLanguageCode = "en"
        deviceModel = Build.MODEL
        systemVersion = Build.VERSION.RELEASE
        applicationVersion = "0.1.0"
    }

    // ---------- channel ----------

    /**
     * Finds the private "T2D" channel in the main list, the archive, or by search.
     * Creates one only when none exists, so the user never gets a second channel.
     */
    suspend fun findOrCreateChannel(): Long {
        // Fast path: remember the channel id, and only check that it still exists.
        val cached = File(filesDir, "channel_id").takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
        if (cached != null) {
            val ok = runCatching { send(TdApi.GetChat(cached)) }.getOrNull()
            if (ok != null && ok.title == Config.CHANNEL_TITLE && (ok.type as? TdApi.ChatTypeSupergroup)?.isChannel == true) return cached
        }
        val found = findChannelSlow()
        File(filesDir, "channel_id").writeText(found.toString())
        return found
    }

    private suspend fun findChannelSlow(): Long {
        val lists = listOf<TdApi.ChatList>(TdApi.ChatListMain(), TdApi.ChatListArchive())
        for (list in lists) {
            // TDLib loads chats lazily; keep going until it reports there are no more.
            for (n in 0 until 20) {
                if (runCatching { send(TdApi.LoadChats(list, 100)) }.isFailure) break
            }
        }
        val ids = linkedSetOf<Long>()
        for (list in lists) {
            runCatching { send(TdApi.GetChats(list, 500)).chatIds }.onSuccess { ids += it.toList() }
        }
        runCatching { send(TdApi.SearchChats(Config.CHANNEL_TITLE, null, 50)).chatIds }.onSuccess { ids += it.toList() }
        for (id in ids) {
            val chat = send(TdApi.GetChat(id))
            val isChannel = (chat.type as? TdApi.ChatTypeSupergroup)?.isChannel == true
            if (chat.title == Config.CHANNEL_TITLE && isChannel) return id
        }
        // No username set = private channel.
        return send(TdApi.CreateNewSupergroupChat(Config.CHANNEL_TITLE, false, true, "", null, 0, false)).id
    }

    /**
     * Returns (message id, bytes) of db.json, or null if the channel has none.
     * Walks the whole history and matches the file name, so service messages or
     * other posts never hide db.json (which previously caused a second db.json).
     */
    suspend fun readPinnedDb(chatId: Long): Pair<Long, ByteArray>? {
        if (slot == "bot") {
            // Bots cannot read chat history: only the saved db.json message id is used (written at setup).
            val id = File(filesDir, "db_message_id_$slot").takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
                ?: return null
            val msg = runCatching { send(TdApi.GetMessage(chatId, id)) }.getOrNull() ?: return null
            val doc = (msg.content as? TdApi.MessageDocument)?.document ?: return null
            if (doc.fileName != "db.json") return null
            val file = send(TdApi.DownloadFile(doc.document.id, 32, 0, 0, true))
            return msg.id to File(file.local.path).readBytes()
        }
        // Fast path: remember db.json's message id, and fetch just that one message.
        val idFile = File(filesDir, "db_message_id_$slot")
        val cachedId = idFile.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
        if (cachedId != null) {
            val msg = runCatching { send(TdApi.GetMessage(chatId, cachedId)) }.getOrNull()
            val doc = (msg?.content as? TdApi.MessageDocument)?.document
            if (msg != null && doc?.fileName == "db.json") {
                val file = send(TdApi.DownloadFile(doc.document.id, 32, 0, 0, true))
                return msg.id to File(file.local.path).readBytes()
            }
        }
        // Slow fallback: walk the history (only when the pinned message is not db.json).
        var from = 0L
        var found: TdApi.Message? = null
        while (true) {
            val batch = send(TdApi.GetChatHistory(chatId, from, 0, 100, false)).messages ?: break
            if (batch.isEmpty()) break
            for (m in batch) {
                val doc = (m.content as? TdApi.MessageDocument)?.document
                if (doc != null && doc.fileName == "db.json") found = m // later batches are older, so the last match is the first post
            }
            from = batch.last().id
        }
        val msg = found ?: return null
        File(filesDir, "db_message_id_$slot").writeText(msg.id.toString())
        val doc = (msg.content as TdApi.MessageDocument).document
        val file = send(TdApi.DownloadFile(doc.document.id, 32, 0, 0, true))
        return msg.id to File(file.local.path).readBytes()
    }

    /**
     * Applies the Telegram proxy. Turning the proxy off works. Turning it on is not wired yet:
     * the TDLib AddProxy signature in the Maven AAR could not be verified from here.
     */
    suspend fun applyProxy(type: String, host: String, port: Int, user: String, secret: String) {
        if (type == "none" || host.isBlank() || port <= 0) {
            send(TdApi.DisableProxy())
            return
        }
        throw IllegalStateException("Proxy saved, but not applied yet (TDLib proxy call not verified).")
    }

    /** Deletes messages from the channel for everyone. */
    suspend fun deleteMessages(chatId: Long, ids: LongArray) {
        if (ids.isNotEmpty()) send(TdApi.DeleteMessages(chatId, ids, true))
    }

    /** Uploads a local file as a document and waits until Telegram confirms it. */
    suspend fun sendFile(chatId: Long, path: String): Long {
        val content = TdApi.InputMessageDocument(TdApi.InputDocument(TdApi.InputFileLocal(path), null, true), null)
        val tmp = send(TdApi.SendMessage(chatId, null, null, null, null, content))
        val done = CompletableDeferred<Long>()
        pendingSends[tmp.id] = done
        return done.await()
    }

    suspend fun pin(chatId: Long, messageId: Long) {
        send(TdApi.PinChatMessage(chatId, messageId, true, false))
    }

    /** Replaces the content of db.json (keeps the same message, so it stays pinned). */
    suspend fun replaceDb(chatId: Long, messageId: Long, path: String) {
        val content = TdApi.InputMessageDocument(TdApi.InputDocument(TdApi.InputFileLocal(path), null, true), null)
        send(TdApi.EditMessageMedia(chatId, messageId, null, content))
    }

    /** Downloads a document message to local storage. Returns (TDLib file id, local file). */
    suspend fun downloadDocument(chatId: Long, messageId: Long): Pair<Int, File> {
        val msg = send(TdApi.GetMessage(chatId, messageId))
        val doc = (msg.content as? TdApi.MessageDocument)?.document
            ?: throw IllegalStateException("Part $messageId is missing")
        val f = send(TdApi.DownloadFile(doc.document.id, 32, 0, 0, true))
        return doc.document.id to File(f.local.path)
    }

    /** Drops TDLib's local copy so restored data does not pile up in TDLib's cache. */
    suspend fun releaseFile(fileId: Int) {
        runCatching { send(TdApi.DeleteFile(fileId)) }
    }

    // ---------- plumbing ----------

    private fun io(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                _errors.tryEmit(e.message ?: "Telegram error")
            }
        }
    }

    suspend fun <T : TdApi.Object> send(fn: TdApi.Function<T>): T =
        suspendCancellableCoroutine { cont ->
            client!!.send(fn) { res ->
                if (res is TdApi.Error) cont.resumeWithException(IllegalStateException(res.message))
                else {
                    @Suppress("UNCHECKED_CAST")
                    cont.resume(res as T)
                }
            }
        }
}
