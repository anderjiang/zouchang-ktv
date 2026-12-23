package com.winktv.server

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.runBlocking
import org.json.JSONException
import org.json.JSONObject
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.Collections
import java.util.EnumMap
import javax.imageio.ImageIO
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/** 單一連接埠提供手機點歌網頁、REST API v1 與 WebSocket。 */
class KtvHttpWebSocketServer(
    port: Int,
    private val backend: KtvControlBackend,
    private val auth: PinAuthManager
) : NanoWSD(port) {
    private val sockets = CopyOnWriteArraySet<KtvSocket>()
    private val threadSeq = AtomicInteger(1)
    private val httpSeq = AtomicInteger(1)
    private val sendExecutor = ThreadPoolExecutor(
        2,
        4,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(256),
        { r -> Thread(r, "ktv-ws-broadcast-${threadSeq.getAndIncrement()}").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )
    private val closeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ktv-ws-close").apply { isDaemon = true }
    }
    private val heartbeatExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ktv-ws-heartbeat").apply { isDaemon = true }
    }
    private val httpExecutor = ThreadPoolExecutor(
        4,
        128,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { r -> Thread(r, "ktv-http-worker-${httpSeq.getAndIncrement()}").apply { isDaemon = true } }
    )
    private val runningHandlers = Collections.newSetFromMap(ConcurrentHashMap<NanoHTTPD.ClientHandler, Boolean>())

    init {
        setAsyncRunner(object : NanoHTTPD.AsyncRunner {
            override fun closeAll() {
                for (handler in runningHandlers.toList()) {
                    runCatching { handler.close() }
                }
            }

            override fun closed(clientHandler: NanoHTTPD.ClientHandler) {
                runningHandlers.remove(clientHandler)
            }

            override fun exec(code: NanoHTTPD.ClientHandler) {
                runningHandlers.add(code)
                try {
                    httpExecutor.execute(code)
                } catch (_: RejectedExecutionException) {
                    runningHandlers.remove(code)
                    runCatching { code.close() }
                }
            }
        })
        heartbeatExecutor.scheduleAtFixedRate(
            { pingAllSockets() },
            HEARTBEAT_INTERVAL_SEC,
            HEARTBEAT_INTERVAL_SEC,
            TimeUnit.SECONDS
        )
    }

    override fun createClientHandler(finalAccept: Socket, acceptInput: InputStream): ClientHandler {
        runCatching { finalAccept.tcpNoDelay = true }
        return super.createClientHandler(NoReverseDnsSocket(finalAccept), acceptInput)
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = KtvSocket(handshake)

    override fun stop() {
        heartbeatExecutor.shutdownNow()
        sendExecutor.shutdownNow()
        closeExecutor.shutdownNow()
        super.stop()
        httpExecutor.shutdownNow()
    }

    override fun serveHttp(session: IHTTPSession): Response {
        return try {
            if (!isLanClient(session.remoteIpAddress)) return error(Response.Status.FORBIDDEN, "僅允許區域網路連線")
            val path = session.uri.substringBefore('?')
            if (session.method == Method.OPTIONS) return response(Response.Status.OK, "application/json", "{}")
            if (path == "/" || path == "/index.html" || path == "/app.css" || path == "/app.js") {
                return serveAsset(session, path)
            }
            val isMutatingMethod = session.method == Method.POST ||
                session.method == Method.PUT ||
                session.method == Method.PATCH ||
                session.method == Method.DELETE
            if (isMutatingMethod && path.startsWith("/api/")) {
                if (!isAllowedOrigin(session.headers["origin"], session.headers["host"])) {
                    return error(Response.Status.FORBIDDEN, "禁止跨站請求")
                }
                val hasBody = (session.headers["content-length"]?.trim()?.toLongOrNull() ?: 0L) > 0L ||
                    session.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
                if (hasBody) {
                    val ct = session.headers["content-type"]?.trim()?.lowercase().orEmpty()
                    if (!ct.startsWith("application/json")) {
                        return error(Response.Status.UNSUPPORTED_MEDIA_TYPE, "僅接受 application/json 請求")
                    }
                }
            }
            if (path == "/api/v1/info" || path == "/api/v1/auth") return api(session, path)
            val rawAuth = session.headers["authorization"]?.trim()
            val token = if (rawAuth != null && rawAuth.startsWith("Bearer ", ignoreCase = true)) {
                rawAuth.substring(7).trim()
            } else {
                null
            }
            if (!auth.allowed(token)) return error(Response.Status.UNAUTHORIZED, "需要 PIN 驗證")
            if (path == "/api/v1/qr.png" && session.method == Method.GET) {
                return serveShareQrPng(session)
            }
            api(session, path)
        } catch (e: JSONException) {
            error(Response.Status.BAD_REQUEST, e.message ?: "JSON 格式或欄位錯誤")
        } catch (e: IllegalArgumentException) {
            error(Response.Status.BAD_REQUEST, e.message ?: "參數錯誤")
        } catch (e: NoSuchElementException) {
            error(Response.Status.NOT_FOUND, e.message ?: "找不到資源")
        } catch (e: Exception) {
            error(if (e is SecurityException) Response.Status.UNAUTHORIZED else Response.Status.INTERNAL_ERROR, e.message ?: "伺服器錯誤")
        }
    }

    fun broadcast(type: String, data: Any?) {
        val message = JSONObject().put("v", 1).put("type", type).put("data", JSONObject.wrap(data)).toString()
        if (sendExecutor.isShutdown) return
        sockets.forEach { socket ->
            socket.enqueueSend(message)
        }
    }

    private fun pingAllSockets() {
        if (sendExecutor.isShutdown) return
        sockets.forEach { socket ->
            socket.enqueuePing()
        }
    }

    fun connectedClientCount(): Int = sockets.size

    fun closeAllSockets(
        reason: String = "伺服器設定變更",
        code: WebSocketFrame.CloseCode = WebSocketFrame.CloseCode.GoingAway
    ) {
        val snapshot = sockets.toList()
        sockets.clear()
        val task = Runnable {
            snapshot.forEach { socket ->
                try { socket.close(code, reason, false) } catch (_: Exception) { }
            }
        }
        if (closeExecutor.isShutdown) {
            task.run()
        } else {
            runCatching { closeExecutor.execute(task) }
        }
    }

    private fun api(session: IHTTPSession, path: String): Response {
        val p = session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
        val page = p["page"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val maxSize = if (path == "/api/v1/categories/artists") 500 else 100
        val size = p["pageSize"]?.toIntOrNull()?.coerceIn(1, maxSize) ?: 30
        val body = readJsonBody(session)
        val result: Any? = runBlocking {
            when {
                path == "/api/v1/info" && session.method == Method.GET -> mapOf(
                    "service" to "diyktv",
                    "pinRequired" to auth.pinEnabled(),
                    "addresses" to LanAddressResolver.ipv4Addresses(),
                    "port" to listeningPort
                )
                path == "/api/v1/share" && session.method == Method.GET -> mapOf(
                    "url" to resolveShareUrl(session),
                    "pinRequired" to auth.pinEnabled()
                )
                path == "/api/v1/auth" && session.method == Method.POST -> {
                    val token = auth.authenticate(
                        pin = body.optString("pin").takeIf { body.has("pin") },
                        clientKey = session.remoteIpAddress
                    ) ?: throw SecurityException("PIN 錯誤")
                    mapOf("token" to token, "expiresInSeconds" to 43200)
                }
                path == "/api/v1/state" && session.method == Method.GET -> KtvPlayerStateWire.toMap(backend.state())
                path == "/api/v1/bootstrap" && session.method == Method.GET -> backend.bootstrap()
                path == "/api/v1/queue" && session.method == Method.GET -> backend.queue()
                path == "/api/v1/songs" && session.method == Method.GET -> backend.songs(
                    query = p["q"].orEmpty(),
                    language = p["language"]?.takeIf { it.isNotBlank() },
                    artist = p["artist"]?.takeIf { it.isNotBlank() },
                    type = p["type"]?.takeIf { it.isNotBlank() },
                    words = p["wordCount"]?.toIntOrNull(),
                    page = page,
                    pageSize = size,
                    duetOnly = p["duet"] == "true" || p["duet"] == "1",
                    songCode = p["code"]?.trim()?.takeIf { it.isNotEmpty() }
                )
                path == "/api/v1/categories/languages" && session.method == Method.GET -> backend.languages()
                path == "/api/v1/categories/artists" && session.method == Method.GET -> backend.artists(p["type"]?.takeIf { it.isNotBlank() }, page, size)
                path == "/api/v1/categories/word-counts" && session.method == Method.GET -> backend.wordCounts()
                path == "/api/v1/songs/recent" && session.method == Method.GET -> backend.recent(page, size)
                path == "/api/v1/songs/popular" && session.method == Method.GET -> backend.popular(page, size)
                path == "/api/v1/favorite-lists" && session.method == Method.GET -> backend.favoriteLists()
                path == "/api/v1/favorite-lists" && session.method == Method.POST -> {
                    val name = body.optString("name", "")
                    backend.createFavoriteList(name)
                }
                path.startsWith("/api/v1/favorite-lists/") && session.method == Method.PATCH -> {
                    val rawId = path.removePrefix("/api/v1/favorite-lists/")
                    require(rawId.isNotEmpty() && !rawId.contains('/')) { "無效項目 ID" }
                    val listId = java.net.URLDecoder.decode(rawId, "UTF-8")
                    backend.renameFavoriteList(listId, body.optString("name", ""))
                }
                path.startsWith("/api/v1/favorite-lists/") && session.method == Method.DELETE -> {
                    val rawId = path.removePrefix("/api/v1/favorite-lists/")
                    require(rawId.isNotEmpty() && !rawId.contains('/')) { "無效項目 ID" }
                    val listId = java.net.URLDecoder.decode(rawId, "UTF-8")
                    backend.deleteFavoriteList(listId)
                    mapOf("ok" to true)
                }
                path == "/api/v1/favorites" && session.method == Method.GET -> {
                    val listId = p["listId"]?.trim()?.takeIf { it.isNotEmpty() }
                    backend.favorites(page, size, listId)
                }
                path == "/api/v1/favorites" && session.method == Method.POST -> {
                    val songId = body.getString("songId").trim()
                    require(songId.isNotEmpty()) { "songId 不可為空" }
                    val listId = if (body.has("listId") && !body.isNull("listId")) {
                        body.optString("listId", "").trim().takeIf { it.isNotEmpty() }
                    } else null
                    val ids = backend.addFavorite(songId, listId)
                    mapOf("ok" to true, "favoriteListIds" to ids)
                }
                path == "/api/v1/favorites/membership" && session.method == Method.POST -> {
                    val songId = body.getString("songId").trim()
                    require(songId.isNotEmpty()) { "songId 不可為空" }
                    val arr = body.optJSONArray("listIds")
                    val listIds = buildList {
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val id = arr.optString(i, "").trim()
                                if (id.isNotEmpty()) add(id)
                            }
                        }
                    }
                    val ids = backend.setSongFavoriteLists(songId, listIds)
                    mapOf("ok" to true, "favoriteListIds" to ids)
                }
                path.startsWith("/api/v1/favorites/") && session.method == Method.DELETE -> {
                    val rawSongId = path.removePrefix("/api/v1/favorites/")
                    require(rawSongId.isNotEmpty() && !rawSongId.contains('/')) { "無效 songId" }
                    val songId = java.net.URLDecoder.decode(rawSongId, "UTF-8")
                    val listId = p["listId"]?.trim()?.takeIf { it.isNotEmpty() }
                    val ids = backend.removeFavorite(songId, listId)
                    mapOf("ok" to true, "favoriteListIds" to ids)
                }
                path == "/api/v1/history" && session.method == Method.GET -> backend.history(page, size)
                path == "/api/v1/queue" && session.method == Method.POST -> {
                    val songId = body.getString("songId").trim()
                    require(songId.isNotEmpty()) { "songId 不可為空" }
                    val requestedBy = if (body.has("requestedBy") && !body.isNull("requestedBy")) {
                        body.getString("requestedBy")
                    } else null
                    mapOf("entryId" to backend.add(songId, body.optBoolean("insertFirst", false), requestedBy))
                }
                path.startsWith("/api/v1/queue/") && session.method == Method.DELETE -> {
                    val entryId = path.removePrefix("/api/v1/queue/")
                    if (entryId.isEmpty() || entryId.contains('/')) throw NoSuchElementException("未知 API")
                    backend.remove(entryId)
                    mapOf("ok" to true)
                }
                path == "/api/v1/queue" && session.method == Method.DELETE -> {
                    backend.clearQueue()
                    mapOf("ok" to true)
                }
                path.startsWith("/api/v1/queue/") && path.endsWith("/position") && session.method == Method.PATCH -> {
                    val entryId = path.removePrefix("/api/v1/queue/").removeSuffix("/position")
                    if (entryId.isEmpty() || entryId.contains('/')) throw NoSuchElementException("未知 API")
                    backend.reorder(entryId, body.getInt("position"))
                    mapOf("ok" to true)
                }
                path.startsWith("/api/v1/queue/") && path.endsWith("/key") && session.method == Method.PATCH -> {
                    val entryId = path.removePrefix("/api/v1/queue/").removeSuffix("/key")
                    if (entryId.isEmpty() || entryId.contains('/')) throw NoSuchElementException("未知 API")
                    val keySemitones = if (body.has("keySemitones") && !body.isNull("keySemitones")) {
                        body.getInt("keySemitones")
                    } else null
                    mapOf("ok" to true, "keySemitones" to backend.setQueueKey(entryId, keySemitones))
                }
                path.startsWith("/api/v1/songs/") && path.endsWith("/key") && session.method == Method.PATCH -> {
                    val rawId = path.removePrefix("/api/v1/songs/").removeSuffix("/key")
                    val songId = URLDecoder.decode(rawId, "UTF-8").trim()
                    if (songId.isEmpty() || songId.contains('/')) throw NoSuchElementException("未知 API")
                    val keySemitones = if (body.has("keySemitones") && !body.isNull("keySemitones")) {
                        body.getInt("keySemitones")
                    } else null
                    mapOf("ok" to true, "preferredKeySemitones" to backend.setSongPreferredKey(songId, keySemitones))
                }
                path == "/api/v1/player/command" && session.method == Method.POST -> {
                    backend.command(body.getString("command"), if (body.has("value") && !body.isNull("value")) body.getInt("value") else null)
                    mapOf("ok" to true)
                }
                path == "/api/v1/player/system-volume" && session.method == Method.POST -> {
                    backend.command("systemVolume", body.getInt("value"))
                    mapOf("ok" to true)
                }
                path == "/api/v1/tv/dpad" && session.method == Method.POST -> {
                    backend.dispatchRemoteDpad(body.getString("key"))
                    mapOf("ok" to true)
                }
                path == "/api/v1/youtube/search" && session.method == Method.GET -> {
                    val q = p["q"].orEmpty().trim()
                    require(q.isNotEmpty()) { "請輸入 YouTube 搜尋關鍵字或連結" }
                    val nextPage = p["nextPage"]?.trim()?.takeIf { it.isNotEmpty() }
                    backend.youtubeSearch(q, nextPage)
                }
                path == "/api/v1/youtube/queue" && session.method == Method.POST -> {
                    val videoId = body.getString("videoId").trim()
                    require(videoId.isNotEmpty()) { "videoId 不可為空" }
                    val title = body.optString("title", "").trim()
                    val uploader = if (body.has("uploader") && !body.isNull("uploader")) {
                        body.optString("uploader", "").trim()
                    } else null
                    val durationMs = if (body.has("durationMs") && !body.isNull("durationMs")) {
                        body.optLong("durationMs", 0L).takeIf { it > 0L }
                    } else null
                    val requestedBy = if (body.has("requestedBy") && !body.isNull("requestedBy")) {
                        body.getString("requestedBy")
                    } else null
                    mapOf(
                        "entryId" to backend.addYouTube(
                            videoId = videoId,
                            title = title,
                            uploader = uploader,
                            durationMs = durationMs,
                            first = body.optBoolean("insertFirst", false),
                            requestedBy = requestedBy
                        )
                    )
                }
                else -> throw NoSuchElementException("未知 API 或 HTTP method")
            }
        }
        return response(Response.Status.OK, "application/json; charset=utf-8", jsonText(result))
    }

    private fun resolveShareUrl(session: IHTTPSession): String {
        val lanIp = LanAddressResolver.ipv4Addresses().firstOrNull()
        val hostHeader = session.headers["host"]?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            lanIp != null -> "http://$lanIp:$listeningPort"
            hostHeader != null -> "http://$hostHeader"
            else -> "http://127.0.0.1:$listeningPort"
        }
    }

    private fun serveShareQrPng(session: IHTTPSession): Response {
        val shareUrl = resolveShareUrl(session)
        val sizePx = 300
        val hints = EnumMap<EncodeHintType, Any>(EncodeHintType::class.java).apply {
            put(EncodeHintType.MARGIN, 1)
            put(EncodeHintType.CHARACTER_SET, "UTF-8")
        }
        val matrix = QRCodeWriter().encode(shareUrl, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val img = BufferedImage(sizePx, sizePx, BufferedImage.TYPE_INT_RGB)
        val dark = 0x0A1336
        val light = 0xFFFFFF
        for (y in 0 until sizePx) {
            for (x in 0 until sizePx) {
                img.setRGB(x, y, if (matrix[x, y]) dark else light)
            }
        }
        val pngOut = ByteArrayOutputStream()
        ImageIO.write(img, "png", pngOut)
        val bytes = pngOut.toByteArray()
        return newFixedLengthResponse(Response.Status.OK, "image/png", ByteArrayInputStream(bytes), bytes.size.toLong()).also {
            it.addHeader("Cache-Control", "no-store")
        }
    }

    private val assetCache = ConcurrentHashMap<String, CachedAsset>()

    private data class CachedAsset(val bytes: ByteArray, val etag: String)

    private fun serveAsset(session: IHTTPSession, path: String): Response {
        val resource = when (path) {
            "/", "/index.html" -> "web/index.html"
            "/app.css" -> "web/app.css"
            else -> "web/app.js"
        }
        val mime = when (resource.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            else -> "application/javascript; charset=utf-8"
        }
        val cached = assetCache.computeIfAbsent(resource) { resPath ->
            val stream = javaClass.classLoader.getResourceAsStream(resPath)
                ?: throw NoSuchElementException("找不到靜態網頁資源：$resPath")
            val bytes = stream.use { it.readBytes() }
            val etag = "\"${bytes.size}-${bytes.contentHashCode()}\""
            CachedAsset(bytes, etag)
        }
        val ifNoneMatch = session.headers["if-none-match"]?.trim()
        if (ifNoneMatch == cached.etag) {
            return newFixedLengthResponse(Response.Status.NOT_MODIFIED, mime, "").also {
                it.addHeader("ETag", cached.etag)
                it.addHeader("Cache-Control", "no-cache")
            }
        }
        return newFixedLengthResponse(Response.Status.OK, mime, ByteArrayInputStream(cached.bytes), cached.bytes.size.toLong()).also {
            it.addHeader("ETag", cached.etag)
            it.addHeader("Cache-Control", "no-cache")
        }
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject {
        if (session.method == Method.GET || session.method == Method.DELETE || session.method == Method.OPTIONS) {
            return JSONObject()
        }
        val rawLength = session.headers["content-length"]?.trim()?.toLongOrNull()
        if (rawLength != null) {
            require(rawLength <= MAX_JSON_BODY_BYTES) { "請求內容超過上限（最大 ${MAX_JSON_BODY_BYTES} bytes）" }
            val contentLength = rawLength.toInt()
            if (contentLength <= 0) return JSONObject()
            val buf = ByteArray(contentLength)
            var offset = 0
            val stream = session.inputStream
            while (offset < contentLength) {
                val read = stream.read(buf, offset, contentLength - offset)
                if (read <= 0) break
                offset += read
            }
            val raw = String(buf, 0, offset, Charset.forName("UTF-8"))
            return if (raw.isBlank()) JSONObject() else JSONObject(raw)
        }
        val isChunked = session.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        if (!isChunked) return JSONObject()
        val raw = readChunkedBody(session.inputStream, MAX_JSON_BODY_BYTES)
        return if (raw.isBlank()) JSONObject() else JSONObject(raw)
    }

    private fun readChunkedBody(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val sizeLine = readLineAscii(stream) ?: break
            val hex = sizeLine.substringBefore(';').trim()
            if (hex.isEmpty()) continue
            val chunkSize = hex.toIntOrNull(16)
                ?: throw JSONException("無效的 Chunked 區塊長度：$hex")
            require(chunkSize >= 0) { "無效的 Chunked 區塊長度：$hex" }
            if (chunkSize == 0) {
                while (true) {
                    val trailer = readLineAscii(stream) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            require(total + chunkSize <= maxBytes) { "請求內容超過上限（最大 ${maxBytes} bytes）" }
            val chunkBuf = ByteArray(chunkSize)
            var offset = 0
            while (offset < chunkSize) {
                val read = stream.read(chunkBuf, offset, chunkSize - offset)
                if (read <= 0) throw JSONException("Chunked 請求內容提前結束")
                offset += read
            }
            out.write(chunkBuf, 0, offset)
            total += offset
            readLineAscii(stream)
        }
        return out.toString("UTF-8")
    }

    private fun readLineAscii(stream: InputStream, maxLineBytes: Int = 4096): String? {
        val buf = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val b = stream.read()
            if (b < 0) return if (sawAny) buf.toString("ISO_8859_1").trimEnd('\r') else null
            sawAny = true
            if (b == '\n'.code) break
            require(buf.size() < maxLineBytes) { "Chunked 標頭行過長" }
            buf.write(b)
        }
        return buf.toString("ISO_8859_1").trimEnd('\r')
    }

    private fun response(status: Response.IStatus, mime: String, body: String) =
        response(status, mime, body.toByteArray(Charset.forName("UTF-8")))

    private fun response(status: Response.IStatus, mime: String, body: ByteArray): Response =
        newFixedLengthResponse(status, mime, ByteArrayInputStream(body), body.size.toLong()).also {
            it.addHeader("Cache-Control", "no-store")
        }

    private fun error(status: Response.IStatus, message: String): Response =
        response(status, "application/json; charset=utf-8", JSONObject().put("error", message).toString())

    private fun jsonText(value: Any?): String = JSONObject.wrap(value)?.toString() ?: "null"
    private fun isLanClient(ip: String): Boolean = isLanClientIp(ip)

    companion object {
        private val logger = Logger.getLogger(KtvHttpWebSocketServer::class.java.name)
        const val WS_SOCKET_READ_TIMEOUT_MS = 60_000
        private const val HEARTBEAT_INTERVAL_SEC = 15L
        private const val MAX_JSON_BODY_BYTES = 65_536
        private val IPV6_NUMERIC_REGEX = Regex("^[0-9a-f:.]+$")

        fun isAllowedOrigin(originHeader: String?, hostHeader: String?): Boolean {
            if (originHeader.isNullOrBlank()) return true
            val uri = runCatching { URI(originHeader.trim()) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            val originHost = uri.host?.lowercase()?.removeSurrounding("[", "]")?.takeIf { it.isNotEmpty() }
                ?: return false
            val originPort = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80

            val rawHost = hostHeader?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
            val (reqHost, reqPort) = if (rawHost.startsWith('[')) {
                val closeBracket = rawHost.indexOf(']')
                if (closeBracket <= 1) return false
                val h = rawHost.substring(1, closeBracket)
                val rest = rawHost.substring(closeBracket + 1)
                val p = when {
                    rest.isEmpty() -> if (scheme == "https") 443 else 80
                    rest.startsWith(':') -> rest.substring(1).toIntOrNull() ?: return false
                    else -> return false
                }
                h to p
            } else {
                val colon = rawHost.indexOf(':')
                if (colon < 0) {
                    rawHost to (if (scheme == "https") 443 else 80)
                } else {
                    val h = rawHost.substring(0, colon)
                    val p = rawHost.substring(colon + 1).toIntOrNull() ?: return false
                    h to p
                }
            }
            return originHost == reqHost && originPort == reqPort
        }

        fun isLanClientIp(ip: String): Boolean {
            val raw = ip.removePrefix("/").substringBefore('%').lowercase().trim()
            val normalized = if (raw.startsWith("::ffff:")) raw.removePrefix("::ffff:") else raw
            if (normalized.isEmpty()) return false
            if (normalized.contains(':')) {
                if (!IPV6_NUMERIC_REGEX.matches(normalized)) return false
                val addr = runCatching { InetAddress.getByName(normalized) }.getOrNull() ?: return false
                if (addr.isLoopbackAddress || addr.isLinkLocalAddress) return true
                val bytes = addr.address
                return bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC
            }
            val octets = normalized.split('.').mapNotNull { it.toIntOrNull() }
            if (octets.size != 4 || octets.any { it !in 0..255 }) return false
            return octets[0] == 127 ||
                octets[0] == 10 ||
                (octets[0] == 192 && octets[1] == 168) ||
                (octets[0] == 172 && octets[1] in 16..31) ||
                (octets[0] == 169 && octets[1] == 254)
        }
    }

    private inner class KtvSocket(handshake: IHTTPSession) : WebSocket(handshake) {
        private val request = handshake
        private val token = handshake.parameters["token"]?.firstOrNull()
        private val sendLock = Any()
        private val outbox = LinkedBlockingQueue<String>(64)
        private val draining = AtomicBoolean(false)

        fun enqueueSend(message: String) {
            if (sendExecutor.isShutdown) return
            if (evictIfUnauthorized()) return
            if (!outbox.offer(message)) {
                outbox.poll()
                if (!outbox.offer(message)) {
                    evictOnFailureAsync()
                    return
                }
            }
            scheduleDrain()
        }

        fun enqueuePing() {
            if (sendExecutor.isShutdown) return
            if (evictIfUnauthorized()) return
            try {
                sendExecutor.execute {
                    if (this !in sockets) return@execute
                    if (evictIfUnauthorized()) return@execute
                    try {
                        synchronized(sendLock) {
                            ping(ByteArray(0))
                        }
                    } catch (e: Exception) {
                        logger.log(Level.WARNING, "WebSocket ping failed for ${request.remoteIpAddress}: ${e.message}", e)
                        evictOnFailureAsync()
                    }
                }
            } catch (_: RejectedExecutionException) {
                // 廣播執行緒池滿載時略過本次心跳，避免拋出未預期例外
            }
        }

        private fun evictIfUnauthorized(): Boolean {
            if (auth.allowed(token)) return false
            sockets.remove(this)
            outbox.clear()
            val task = Runnable {
                try {
                    close(WebSocketFrame.CloseCode.PolicyViolation, "PIN 驗證已過期", false)
                } catch (_: Exception) { }
            }
            if (closeExecutor.isShutdown) {
                task.run()
            } else {
                runCatching { closeExecutor.execute(task) }
            }
            return true
        }

        private fun scheduleDrain() {
            if (sendExecutor.isShutdown) return
            if (!draining.compareAndSet(false, true)) return
            try {
                sendExecutor.execute {
                    try {
                        while (true) {
                            if (evictIfUnauthorized()) break
                            val next = outbox.poll() ?: break
                            synchronized(sendLock) {
                                send(next)
                            }
                        }
                    } catch (_: Exception) {
                        evictOnFailureAsync()
                    } finally {
                        draining.set(false)
                        if (outbox.isNotEmpty() && this in sockets && !sendExecutor.isShutdown) {
                            scheduleDrain()
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                draining.set(false)
                evictOnFailureAsync()
            }
        }

        private fun sendDirect(message: String) {
            synchronized(sendLock) {
                send(message)
            }
        }

        private fun evictOnFailureAsync() {
            sockets.remove(this)
            outbox.clear()
            val task = Runnable {
                try {
                    close(WebSocketFrame.CloseCode.InternalServerError, "send failed", false)
                } catch (_: Exception) { }
            }
            if (closeExecutor.isShutdown) {
                task.run()
            } else {
                runCatching { closeExecutor.execute(task) }
            }
        }

        override fun onOpen() {
            if (!isLanClient(request.remoteIpAddress) ||
                !isAllowedOrigin(request.headers["origin"], request.headers["host"]) ||
                !auth.allowed(token) ||
                request.uri.substringBefore('?') != "/ws/v1"
            ) {
                close(WebSocketFrame.CloseCode.PolicyViolation, "LAN auth required", false); return
            }
            try {
                val snapshot = KtvPlayerStateWire.toMap(runBlocking { backend.state() })
                sendDirect(JSONObject().put("v", 1).put("type", "state.snapshot").put("data", JSONObject.wrap(snapshot)).toString())
                sockets.add(this)
            } catch (_: Exception) {
                evictOnFailureAsync()
            }
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            logger.info("WebSocket closed (${request.remoteIpAddress}): code=$code reason=$reason byRemote=$initiatedByRemote")
            sockets.remove(this)
            outbox.clear()
        }

        override fun onMessage(message: WebSocketFrame) {
            if (!auth.allowed(token)) {
                sockets.remove(this)
                outbox.clear()
                try {
                    close(WebSocketFrame.CloseCode.PolicyViolation, "PIN 驗證已過期", false)
                } catch (_: Exception) { }
                return
            }
            try {
                val payload = message.textPayload ?: ""
                require(payload.length <= MAX_JSON_BODY_BYTES) { "WebSocket 訊息過大" }
                val json = JSONObject(payload)
                val msgType = json.optString("type")
                val command = json.optString("command")
                if (msgType == "ping" || command == "ping") {
                    sendDirect(JSONObject().put("v", 1).put("type", "pong").toString())
                    return
                }
                if (command == "dpad") {
                    runBlocking { backend.dispatchRemoteDpad(json.optString("key")) }
                } else {
                    val value = if (json.has("value") && !json.isNull("value")) json.getInt("value") else null
                    runBlocking { backend.command(command, value) }
                }
                sendDirect(JSONObject().put("v", 1).put("type", "command.result").put("requestId", json.optString("requestId")).put("data", JSONObject().put("ok", true)).toString())
            } catch (e: Exception) {
                try {
                    sendDirect(JSONObject().put("v", 1).put("type", "error").put("data", JSONObject().put("message", e.message ?: "命令失敗")).toString())
                } catch (_: Exception) {
                    evictOnFailureAsync()
                }
            }
        }

        override fun onPong(pong: WebSocketFrame) = Unit

        override fun onException(exception: IOException) {
            logger.log(Level.WARNING, "WebSocket IOException (${request.remoteIpAddress}): ${exception.message}", exception)
            sockets.remove(this)
            outbox.clear()
        }
    }

    /**
     * 避免 NanoHTTPD 2.3.1 在建立 HTTPSession 時對遠端 IP 呼叫 InetAddress.getHostName()，
     * 在 Windows 區網環境會觸發長達 ~10 秒的同步反向 DNS／NetBIOS 逾時查詢。
     */
    private class NoReverseDnsSocket(private val delegate: Socket) : Socket() {
        private val fastAddress: InetAddress? = delegate.inetAddress?.let { addr ->
            runCatching { InetAddress.getByAddress(addr.hostAddress, addr.address) }.getOrDefault(addr)
        }

        override fun getInetAddress(): InetAddress? = fastAddress
        override fun getInputStream(): InputStream = delegate.getInputStream()
        override fun getOutputStream(): OutputStream = delegate.getOutputStream()
        override fun isClosed(): Boolean = delegate.isClosed
        override fun isConnected(): Boolean = delegate.isConnected
        override fun isBound(): Boolean = delegate.isBound
        override fun isInputShutdown(): Boolean = delegate.isInputShutdown
        override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown
        override fun shutdownInput() = delegate.shutdownInput()
        override fun shutdownOutput() = delegate.shutdownOutput()
        override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
        override fun getSoTimeout(): Int = delegate.soTimeout
        override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
        override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay
        override fun close() = delegate.close()
    }
}
