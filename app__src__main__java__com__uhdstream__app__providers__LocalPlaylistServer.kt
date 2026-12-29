package com.uhdstream.app.providers

import com.uhdstream.app.providers.castle.CastleNetworkClient

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * Tiny loopback HTTP server that serves Castle's in-memory HLS playlists to the existing ExoPlayer
 * (UHD Stream's player is left untouched, so the
 * playlist is exposed on 127.0.0.1 instead). Only ever bound to loopback.
 */
object LocalPlaylistServer {
    @Volatile private var server: ServerSocket? = null

    @Synchronized
    fun urlFor(sourceUrl: String): String? {
        val bytes = CastleNetworkClient.getInMemoryPlaylist(sourceUrl) ?: return null
        if (bytes.isEmpty()) return null
        val port = ensureStarted() ?: return null
        return "http://127.0.0.1:$port/pl?u=" + URLEncoder.encode(sourceUrl, "UTF-8")
    }

    private fun ensureStarted(): Int? {
        server?.let { if (!it.isClosed) return it.localPort }
        return try {
            val s = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            server = s
            thread(isDaemon = true, name = "uhd-playlist-server") {
                while (!s.isClosed) {
                    val c = try { s.accept() } catch (_: Exception) { break }
                    thread(isDaemon = true) { handle(c) }
                }
            }
            s.localPort
        } catch (_: Exception) { null }
    }

    private fun handle(c: Socket) {
        c.use { sock ->
            try {
                sock.soTimeout = 10000
                val line = sock.getInputStream().bufferedReader().readLine() ?: return
                val target = line.split(" ").getOrNull(1) ?: return
                val u = target.substringAfter("u=", "").let { URLDecoder.decode(it, "UTF-8") }
                val data = if (u.isNotEmpty()) CastleNetworkClient.getInMemoryPlaylist(u) else null
                val out = sock.getOutputStream()
                if (data == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                } else {
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\n" +
                        "Content-Length: ${data.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    out.write(data)
                }
                out.flush()
            } catch (_: Exception) {}
        }
    }
}
