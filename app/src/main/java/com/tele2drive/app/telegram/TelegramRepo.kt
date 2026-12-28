package com.tele2drive.app.telegram

import android.os.Build
import com.tele2drive.app.Config
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
    class Failed(val msg: String) : AuthStep
}

/**
 * Thin wrapper over TDLib (Telegram's official client library).
 * Everything here is "one user's account, one private channel".
 */
class TelegramRepo(private val filesDir: File) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var client: Client? = null
    private val pendingSends = ConcurrentHashMap<Long, CompletableDeferred<Long>>()

    private val _auth = MutableStateFlow<AuthStep>(AuthStep.Loading)
    val auth: StateFlow<AuthStep> = _auth.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    fun start() {
        if (client != null) return
        Client.execute(TdApi.SetLogVerbosityLevel(1))
        client = Client.create({ onUpdate(it) }, null, null)
    }

    // ---------- login ----------

    fun submitPhone(phone: String) = io { send(TdApi.SetAuthenticationPhoneNumber(phone, null)) }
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
                else -> Unit
            }
            is TdApi.UpdateMessageSendSucceeded ->
                pendingSends.remove(obj.oldMessageId)?.complete(obj.message.id)
            is TdApi.UpdateMessageSendFailed ->
                pendingSends.remove(obj.oldMessageId)?.completeExceptionally(IllegalStateException(obj.error?.message ?: "Send failed"))
            else -> Unit
        }
    }

    private fun tdParams() = TdApi.SetTdlibParameters().apply {
        useTestDc = false
        databaseDirectory = File(filesDir, "tdlib-db").path
        filesDirectory = File(filesDir, "tdlib-files").path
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

    /** Finds the private "T2D" channel, or creates it. */
    suspend fun findOrCreateChannel(): Long {
        val ids = try {
            send(TdApi.GetChats(TdApi.ChatListMain(), 200)).chatIds
        } catch (_: Exception) {
            LongArray(0) // empty chat list reports an error
        }
        for (id in ids) {
            val chat = send(TdApi.GetChat(id))
            val isChannel = (chat.type as? TdApi.ChatTypeSupergroup)?.isChannel == true
            if (chat.title == Config.CHANNEL_TITLE && isChannel) return id
        }
        // No username set = private channel.
        return send(TdApi.CreateNewSupergroupChat(Config.CHANNEL_TITLE, false, true, "", null, 0, false)).id
    }

    /** Returns (message id, bytes) of the pinned db.json, or null if none. */
    /** Returns (message id, bytes) of db.json: the first post in the channel, or null if the channel is empty. */
    suspend fun readPinnedDb(chatId: Long): Pair<Long, ByteArray>? {
        var from = 0L
        var oldest: TdApi.Message? = null
        while (true) {
            val batch = send(TdApi.GetChatHistory(chatId, from, 0, 100, false)).messages ?: break
            if (batch.isEmpty()) break
            oldest = batch.last()
            from = oldest.id
        }
        val msg = oldest ?: return null
        val doc = (msg.content as? TdApi.MessageDocument)?.document ?: return null
        val file = send(TdApi.DownloadFile(doc.document.id, 32, 0, 0, true))
        return msg.id to File(file.local.path).readBytes()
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
