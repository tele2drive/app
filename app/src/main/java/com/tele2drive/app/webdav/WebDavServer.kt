package com.tele2drive.app.webdav

import android.os.Environment
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.InetSocketAddress
import java.net.Socket
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import java.io.File
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * WebDAV over the device's shared storage.
 * Methods: OPTIONS, GET, HEAD, PUT, DELETE, MKCOL, PROPFIND, MOVE, COPY. Basic auth on every request.
 * Listens on all interfaces, so use it only on networks you trust.
 */
class WebDavServer(port: Int, private val user: String, private val pass: String) : NanoHTTPD(port) {
    private val root: File = Environment.getExternalStorageDirectory().canonicalFile

    private val multiStatus = object : Response.IStatus {
        override fun getRequestStatus(): Int = 207
        override fun getDescription(): String = "207 Multi-Status"
    }

    override fun serve(session: IHTTPSession): Response {
        if (!authorized(session.headers["authorization"])) {
            return text(Response.Status.UNAUTHORIZED, "Login required").also {
                it.addHeader("WWW-Authenticate", "Basic realm=\"Tele2Drive\"")
            }
        }
        return try {
            when (session.method.name) {
                "OPTIONS" -> options()
                "GET", "HEAD" -> get(session)
                "PUT" -> put(session)
                "DELETE" -> delete(session)
                "MKCOL" -> mkcol(session)
                "PROPFIND" -> propfind(session)
                "MOVE" -> transfer(session, copy = false)
                "COPY" -> transfer(session, copy = true)
                else -> text(Response.Status.METHOD_NOT_ALLOWED, "Not supported")
            }
        } catch (e: Exception) {
            text(Response.Status.INTERNAL_ERROR, e.message ?: "Server error")
        }
    }

    private fun authorized(h: String?): Boolean {
        if (h == null || !h.startsWith("Basic ")) return false
        val raw = String(android.util.Base64.decode(h.removePrefix("Basic "), android.util.Base64.DEFAULT))
        return raw == "$user:$pass"
    }

    /** Maps a request path to a file under shared storage. Null if it escapes the root. */
    private fun resolve(rawPath: String): File? {
        val rel = URLDecoder.decode(rawPath, "UTF-8").trimEnd('/')
        val f = File(root, rel).canonicalFile
        return if (f == root || f.path.startsWith(root.path + File.separator)) f else null
    }

    private fun destination(session: IHTTPSession): File? {
        val raw = session.headers["destination"] ?: return null
        return resolve(URI(raw).rawPath ?: return null)
    }

    private fun options(): Response = text(Response.Status.OK, "").also {
        it.addHeader("DAV", "1")
        it.addHeader("Allow", "OPTIONS, GET, HEAD, PUT, DELETE, MKCOL, PROPFIND, MOVE, COPY")
    }

    private fun get(session: IHTTPSession): Response {
        val f = resolve(session.uri) ?: return text(Response.Status.NOT_FOUND, "")
        if (!f.exists()) return text(Response.Status.NOT_FOUND, "")
        if (f.isDirectory) return text(Response.Status.BAD_REQUEST, "Use a WebDAV client to browse folders")
        return newFixedLengthResponse(Response.Status.OK, mime(f.name), FileInputStream(f), f.length())
    }

    private fun put(session: IHTTPSession): Response {
        val f = resolve(session.uri) ?: return text(Response.Status.NOT_FOUND, "")
        if (f.isDirectory) return text(Response.Status.CONFLICT, "Is a folder")
        val existed = f.exists()
        f.parentFile?.mkdirs()
        val body = HashMap<String, String>()
        session.parseBody(body)
        val tmp = body["content"] ?: return text(Response.Status.BAD_REQUEST, "No body")
        File(tmp).copyTo(f, overwrite = true)
        return text(if (existed) Response.Status.NO_CONTENT else Response.Status.CREATED, "")
    }

    private fun delete(session: IHTTPSession): Response {
        val f = resolve(session.uri) ?: return text(Response.Status.NOT_FOUND, "")
        if (!f.exists()) return text(Response.Status.NOT_FOUND, "")
        if (f == root) return text(Response.Status.FORBIDDEN, "Cannot delete the root")
        f.deleteRecursively()
        return text(Response.Status.NO_CONTENT, "")
    }

    private fun mkcol(session: IHTTPSession): Response {
        val f = resolve(session.uri) ?: return text(Response.Status.NOT_FOUND, "")
        if (f.exists()) return text(Response.Status.METHOD_NOT_ALLOWED, "Already exists")
        return if (f.mkdirs()) text(Response.Status.CREATED, "") else text(Response.Status.CONFLICT, "")
    }

    private fun transfer(session: IHTTPSession, copy: Boolean): Response {
        val src = resolve(session.uri) ?: return text(Response.Status.NOT_FOUND, "")
        if (!src.exists()) return text(Response.Status.NOT_FOUND, "")
        val dst = destination(session) ?: return text(Response.Status.BAD_REQUEST, "Destination missing")
        val existed = dst.exists()
        if (existed && session.headers["overwrite"] == "F") return text(Response.Status.PRECONDITION_FAILED, "")
        dst.parentFile?.mkdirs()
        if (copy) {
            src.copyRecursively(dst, overwrite = true)
        } else if (!src.renameTo(dst)) {
            src.copyRecursively(dst, overwrite = true)
            src.deleteRecursively()
        }
        return text(if (existed) Response.Status.NO_CONTENT else Response.Status.CREATED, "")
    }

    private fun propfind(session: IHTTPSession): Response {
        val target = resolve(session.uri) ?: return text(Response.Status.NOT_FOUND, "")
        if (!target.exists()) return text(Response.Status.NOT_FOUND, "")
        val items = mutableListOf(target)
        if (session.headers["depth"] != "0" && target.isDirectory) {
            target.listFiles()?.sortedBy { it.name.lowercase() }?.let { items += it }
        }
        val xml = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">")
            items.forEach { append(entry(it)) }
            append("</D:multistatus>")
        }
        return newFixedLengthResponse(multiStatus, "application/xml; charset=utf-8", xml)
    }

    private fun entry(f: File): String {
        val isDir = f.isDirectory
        val rel = f.path.removePrefix(root.path).ifEmpty { "/" }
        val href = encodePath(rel) + if (isDir && rel != "/") "/" else ""
        val type = if (isDir) {
            "<D:resourcetype><D:collection/></D:resourcetype>"
        } else {
            "<D:resourcetype/><D:getcontentlength>${f.length()}</D:getcontentlength>" +
                "<D:getcontenttype>${mime(f.name)}</D:getcontenttype>"
        }
        return "<D:response><D:href>${esc(href)}</D:href><D:propstat><D:prop>" +
            "<D:displayname>${esc(f.name.ifEmpty { "/" })}</D:displayname>" +
            "<D:getlastmodified>${httpDate(f.lastModified())}</D:getlastmodified>" +
            type +
            "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
    }

    private fun encodePath(p: String): String =
        p.split("/").joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    private fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun httpDate(ms: Long): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(ms))

    private fun mime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "mp4" -> "video/mp4"
        "txt" -> "text/plain"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    private fun text(status: Response.IStatus, body: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", body)
}

/** Owns the single running server for this app process. */
object WebDavController {
    private var server: WebDavServer? = null

    /** Human-readable state, shown in Settings. */
    val status = MutableStateFlow("Off")

    val running: Boolean get() = server != null

    /** Starts the server and checks that 127.0.0.1:port really answers. Throws if it does not start. */
    fun start(port: Int, user: String, pass: String) {
        stop()
        status.value = "Starting…"
        val s = WebDavServer(port, user, pass)
        try {
            s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        } catch (e: Exception) {
            status.value = "Failed to bind port $port: ${e.message ?: e.javaClass.simpleName}"
            throw e
        }
        server = s
        status.value = if (answersLoopback(port)) "Listening on port $port" else "Started, but port $port does not answer"
    }

    private fun answersLoopback(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 2000) }
        true
    } catch (_: Exception) {
        false
    }

    fun stop() {
        server?.stop()
        server = null
        status.value = "Off"
    }

    /** The phone's Wi-Fi/LAN IPv4 address, for the address shown in Settings. */
    fun lanAddress(): String? = try {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .flatMap { Collections.list(it.inetAddresses) }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }
}
