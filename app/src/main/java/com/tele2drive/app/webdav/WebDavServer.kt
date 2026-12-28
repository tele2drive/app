package com.tele2drive.app.webdav

import android.os.Environment
import com.tele2drive.app.T2DEngine
import com.tele2drive.app.core.NativeCore
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/** Runs the WebDAV server in the Rust core. Listens on 127.0.0.1 only. */
object WebDavController {
    /** Human-readable state, shown in Settings. */
    val status = MutableStateFlow("Off")

    @Volatile
    var running: Boolean = false
        private set

    private var activePort = 0
    private var activeUser = ""
    private var activePass = ""

    /** Starts WebDAV on [port]. Does nothing if it already runs with the same settings. Throws with the reason. */
    @Synchronized
    fun start(port: Int, user: String, pass: String) {
        if (running && port == activePort && user == activeUser && pass == activePass) return
        NativeCore.stopWebDav()
        running = false
        status.value = "Starting…"
        val scratch = File(T2DEngine.app.cacheDir, "ftp-scratch").apply { mkdirs() }
        val err = NativeCore.startWebDav(scratch.path, port, user, pass)
        if (err.isNotEmpty()) {
            status.value = err
            throw IllegalStateException(err)
        }
        running = true
        activePort = port
        activeUser = user
        activePass = pass
        status.value = "Listening on 127.0.0.1:$port"
    }

    @Synchronized
    fun stop() {
        NativeCore.stopWebDav()
        running = false
        status.value = "Off"
    }

    /** The phone's Wi-Fi/LAN IPv4 address. Not used for serving; kept for reference. */
    fun lanAddress(): String? = try {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .flatMap { Collections.list(it.inetAddresses) }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }

    /** The folder both servers share: the phone's main storage. */
    fun root(): String = Environment.getExternalStorageDirectory().canonicalPath
}

/** Runs the FTP server in the Rust core. Listens on 127.0.0.1 only. */
object FtpController {
    /** Human-readable state, shown in Settings. */
    val status = MutableStateFlow("Off")

    @Volatile
    var running: Boolean = false
        private set

    private var activePort = 0
    private var activeUser = ""
    private var activePass = ""

    /** Starts FTP on [port]. Does nothing if it already runs with the same settings. Throws with the reason. */
    @Synchronized
    fun start(port: Int, user: String, pass: String) {
        if (running && port == activePort && user == activeUser && pass == activePass) return
        NativeCore.stopFtp()
        running = false
        status.value = "Starting…"
        val scratch = File(T2DEngine.app.cacheDir, "ftp-scratch").apply { mkdirs() }
        val err = NativeCore.startFtp(scratch.path, port, user, pass)
        if (err.isNotEmpty()) {
            status.value = err
            throw IllegalStateException(err)
        }
        running = true
        activePort = port
        activeUser = user
        activePass = pass
        status.value = "Listening on 127.0.0.1:$port"
    }

    @Synchronized
    fun stop() {
        NativeCore.stopFtp()
        running = false
        status.value = "Off"
    }
}
