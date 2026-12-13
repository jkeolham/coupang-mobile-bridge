package com.hoeunworks.coupangbridge

import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * 외부 의존성 없는 초경량 HTTP 서버.
 *
 *   GET  /health
 *   POST /api/search   {"query":"감자전분","limit":10}
 *   POST /api/product  {"product_id":"1234567890"} 또는 {"url":"https://www.coupang.com/vp/products/..."}
 *   POST /api/cart/add {"product_id":"1234567890","quantity":1}
 *   POST /api/open     {"url":"https://www.coupang.com/..."}
 *
 * 모든 요청은 Authorization: Bearer <토큰> (또는 X-Bridge-Token: <토큰>) 이 필요합니다.
 */
class LocalHttpServer(
    private val port: Int,
    private val bindAddress: String,
    private val token: String,
    private val router: Router
) {

    interface Router {
        fun handle(method: String, path: String, body: String): JSONObject
    }

    companion object {
        private const val TAG = "LocalHttpServer"
        private const val MAX_CONNECTIONS = 8
        private const val MAX_HEAD_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 1024 * 1024
    }

    @Volatile
    private var running = false

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val active = AtomicInteger(0)

    val isRunning: Boolean
        get() = running

    val listeningAddress: String
        get() = bindAddress + ":" + port

    @Throws(IOException::class)
    fun start() {
        if (running) return
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName(bindAddress), port), 20)
        serverSocket = socket
        running = true
        acceptThread = Thread({ acceptLoop(socket) }, "bridge-accept").also {
            it.isDaemon = true
            it.start()
        }
        Log.i(TAG, "listening on $bindAddress:$port")
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (e: IOException) {
            Log.w(TAG, "close 실패: " + e.message)
        }
        serverSocket = null
        acceptThread = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (running) Log.w(TAG, "accept 실패: " + e.message)
                break
            }
            if (active.get() >= MAX_CONNECTIONS) {
                Log.w(TAG, "동시 연결 초과 — 연결을 닫습니다")
                closeQuietly(client)
                continue
            }
            active.incrementAndGet()
            Thread({ handleClient(client) }, "bridge-conn").also {
                it.isDaemon = true
                it.start()
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 25_000
            val input = client.getInputStream()
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            if (lines.isEmpty()) return
            val requestLine = lines[0].split(" ")
            if (requestLine.size < 2) return

            val method = requestLine[0].uppercase()
            val path = requestLine[1].substringBefore('?')

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                if (line.isEmpty()) continue
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }

            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (length > 0) readBody(input, length) else ""

            val status: Int
            val response: JSONObject
            if (!authorized(headers)) {
                status = 401
                response = JSONObject()
                    .put("ok", false)
                    .put("error", "unauthorized")
                    .put("hint", "Authorization: Bearer <앱에 표시된 토큰>")
            } else if (method == "OPTIONS") {
                status = 200
                response = JSONObject().put("ok", true).put("allow", "GET, POST, OPTIONS")
            } else {
                status = 200
                response = try {
                    router.handle(method, path, body)
                } catch (e: Exception) {
                    Log.e(TAG, "핸들러 오류", e)
                    JSONObject()
                        .put("ok", false)
                        .put("error", "internal_error")
                        .put("message", e.message ?: "")
                }
            }

            writeResponse(client, status, response)
        } catch (e: Exception) {
            Log.w(TAG, "연결 처리 실패: " + e.message)
        } finally {
            active.decrementAndGet()
            closeQuietly(client)
        }
    }

    /** 헤더 블록(CRLFCRLF 까지)을 문자열로 읽습니다. 본문 바이트는 건드리지 않습니다. */
    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        var tail = 0
        var count = 0
        while (count < MAX_HEAD_BYTES) {
            val b = input.read()
            if (b == -1) break
            count++
            sb.append(b.toChar())
            tail = (tail shl 8) or (b and 0xFF)
            if (tail == 0x0D0A0D0A) return sb.toString()
        }
        return if (sb.isEmpty()) null else sb.toString()
    }

    private fun readBody(input: InputStream, length: Int): String {
        val size = length.coerceAtMost(MAX_BODY_BYTES)
        val buf = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buf, read, size - read)
            if (n <= 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }

    private fun authorized(headers: Map<String, String>): Boolean {
        val raw = headers["authorization"]
        val provided = when {
            raw != null && raw.startsWith("Bearer ", ignoreCase = true) -> raw.substring(7).trim()
            else -> headers["x-bridge-token"]?.trim()
        } ?: return false
        if (provided.length != token.length) return false
        var diff = 0
        for (i in token.indices) {
            diff = diff or (token[i].code xor provided[i].code)
        }
        return diff == 0
    }

    @Throws(IOException::class)
    private fun writeResponse(client: Socket, status: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        val out = BufferedOutputStream(client.getOutputStream())
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        401 -> "Unauthorized"
        404 -> "Not Found"
        500 -> "Internal Server Error"
        else -> "OK"
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (e: IOException) {
            // 무시
        }
    }
}
