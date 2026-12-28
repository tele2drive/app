package com.tele2drive.app.webdav

import android.os.Environment
import com.tele2drive.app.core.NativeCore
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/** Runs the WebDAV server in the Rust core (dav-server crate). Settings shows [status]. */
object WebDavController {
    /** Human-readable state, shown in Settings. */
    val status = MutableStateFlow("Off")

    @Volatile
    var running: Boolean = false
        private set

    /** Starts WebDAV on [port]. Throws with the reason if it cannot start. */
    fun start(port: Int, user: String, pass: String) {
        NativeCore.stopWebDav()
        status.value = "Starting…"
        val scratch = File(com.tele2drive.app.T2DEngine.app.cacheDir, "ftp-scratch").apply { mkdirs() }
        val err = NativeCore.startWebDav(scratch.path, port, user, pass)
        if (err.isNotEmpty()) {
            running = false
            status.value = err
            throw IllegalStateException(err)
        }
        running = true
        status.value = "Listening on port $port"
    }

    fun stop() {
        NativeCore.stopWebDav()
        running = false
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

    /** The folder both servers share: the phone's main storage. */
    fun root(): String = Environment.getExternalStorageDirectory().canonicalPath
}

/** Runs the FTP server in the Rust core (libunftp). Settings shows [status]. */
object FtpController {
    /** Human-readable state, shown in Settings. */
    val status = MutableStateFlow("Off")

    @Volatile
    var running: Boolean = false
        private set

    /** Starts FTP on [port]. Throws with the reason if it cannot start. */
    fun start(port: Int, user: String, pass: String) {
        NativeCore.stopFtp()
        status.value = "Starting…"
        val scratch = File(com.tele2drive.app.T2DEngine.app.cacheDir, "ftp-scratch").apply { mkdirs() }
        val err = NativeCore.startFtp(scratch.path, port, user, pass)
        if (err.isNotEmpty()) {
            running = false
            status.value = err
            throw IllegalStateException(err)
        }
        running = true
        status.value = "Listening on port $port"
    }

    fun stop() {
        NativeCore.stopFtp()
        running = false
        status.value = "Off"
    }
}
