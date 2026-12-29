package com.skyphone.overlay.net

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class LoopbackServer(
    private val expectedState: String,
    private val port: Int = ChatGptOAuth.DEFAULT_PORT,
    private val deepLinkUrl: String = "skyphone://auth/done",
    private val lifetimeMs: Long = ChatGptOAuth.ATTEMPT_TTL_MS,
    private val onResult: (CallbackResult) -> Unit,
    private val onTimeout: () -> Unit = {},
    private val clockNanos: () -> Long = System::nanoTime,
) : Closeable {
    private val listener = ServerSocket(port, 8, LOOPBACK)
    private val deadlineNanos = clockNanos() + TimeUnit.MILLISECONDS.toNanos(lifetimeMs)
    private val closed = AtomicBoolean(false)
    private var worker: Thread? = null

    @Volatile
    private var activeSocket: Socket? = null

    val localPort: Int get() = listener.localPort
    val isClosed: Boolean get() = closed.get() || listener.isClosed

    fun start() {
        check(worker == null) { "LoopbackServer already started" }
        worker = thread(name = "SkyOAuthLoopback", isDaemon = true) { serve() }
    }

    private fun remainingMs(): Long =
        TimeUnit.NANOSECONDS.toMillis(deadlineNanos - clockNanos()).coerceAtLeast(0L)

    private fun serve() {
        try {
            while (!isClosed) {
                val remaining = remainingMs()
                if (remaining <= 0L) {
                    close()
                    onTimeout()
                    return
                }
                listener.soTimeout = remaining.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                val socket = try {
                    listener.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    break
                }
                activeSocket = socket
                val outcome = socket.use { handleClient(it, remaining) }
                activeSocket = null
                when (outcome) {
                    is ClientOutcome.Ignore -> Unit
                    is ClientOutcome.Terminal -> {
                        close()
                        onResult(outcome.result)
                        return
                    }
                }
            }
        } finally {
            close()
        }
    }

    private sealed interface ClientOutcome {
        data object Ignore : ClientOutcome
        class Terminal(val result: CallbackResult) : ClientOutcome
    }

    private fun handleClient(socket: Socket, remainingMs: Long): ClientOutcome {
        socket.soTimeout = remainingMs.coerceIn(1L, 3_000L).toInt()
        val header = try {
            readHeader(socket)
        } catch (_: IOException) {
            return ClientOutcome.Ignore
        } catch (_: MalformedRequestException) {
            writeResponse(socket, 400, "Bad Request", errorPage("Некорректный запрос", "Вернитесь в «Skynet» и начните вход снова."))
            return ClientOutcome.Ignore
        } ?: return ClientOutcome.Ignore

        val lines = header.split("\r\n")
        val parts = lines.first().split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) {
            writeResponse(socket, 400, "Bad Request", errorPage("Некорректный запрос", "Вернитесь в «Skynet» и начните вход снова."))
            return ClientOutcome.Ignore
        }
        val method = parts[0]
        val target = parts[1]
        if (target == "/favicon.ico") {
            writeRaw(socket, "HTTP/1.1 204 No Content\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
            return ClientOutcome.Ignore
        }
        if (method != "GET") {
            writeResponse(socket, 405, "Method Not Allowed", errorPage("Метод запроса не поддерживается", "Завершите авторизацию в браузере."), "Allow: GET\r\n")
            return ClientOutcome.Ignore
        }
        val hosts = lines.drop(1).filter { it.startsWith("Host:", ignoreCase = true) }
        val host = hosts.singleOrNull()?.substringAfter(':')?.trim()?.lowercase()
        if (host != "localhost:$localPort" && host != "127.0.0.1:$localPort") {
            writeResponse(socket, 403, "Forbidden", errorPage("Недопустимый источник запроса", "Вернитесь в «Skynet» и начните вход снова."))
            return ClientOutcome.Ignore
        }
        val path = target.substringBefore('?')
        if (path != ChatGptOAuth.CALLBACK_PATH || '#' in target) {
            writeResponse(socket, 404, "Not Found", errorPage("Страница не найдена", "Вернитесь в «Skynet», чтобы проверить состояние входа."))
            return ClientOutcome.Ignore
        }
        val query = if ('?' in target) target.substringAfter('?') else ""
        return when (val result = ChatGptOAuth.parseCallbackQuery(query, expectedState)) {
            is CallbackResult.Code -> {
                writeResponse(
                    socket, 302, "Found",
                    resultPage("Авторизация успешна", "Авторизация в браузере получена, возвращаюсь в «Skynet» для завершения входа."),
                    "Location: $deepLinkUrl\r\n",
                )
                ClientOutcome.Terminal(result)
            }
            is CallbackResult.Error -> {
                val detail = buildString {
                    append(if (result.error == "access_denied") "Вы отменили авторизацию в браузере." else "Ошибка авторизации (${result.error}）。")
                    result.description?.let { append("\n").append(it) }
                }
                writeResponse(
                    socket, 302, "Found",
                    resultPage("Авторизация не завершена", detail),
                    "Location: $deepLinkUrl\r\n",
                )
                ClientOutcome.Terminal(result)
            }
            is CallbackResult.StateMismatch -> {
                writeResponse(
                    socket, 400, "Bad Request",
                    errorPage("Не удалось проверить состояние входа", "Эта ссылка не относится к текущему запросу входа. Вернитесь в «Skynet», откройте страницу авторизации снова или вставьте актуальный адрес вручную."),
                )
                ClientOutcome.Ignore
            }
            is CallbackResult.Invalid -> {
                writeResponse(
                    socket, 400, "Bad Request",
                    errorPage("Недопустимая ссылка обратного вызова", "${result.reason}. Вернитесь в «Skynet» и повторите."),
                )
                ClientOutcome.Ignore
            }
        }
    }

    private class MalformedRequestException : IOException()

    private fun readHeader(socket: Socket): String? {
        val input = socket.getInputStream()
        val out = StringBuilder()
        while (!out.endsWith("\r\n\r\n")) {
            if (out.length >= 8192) throw MalformedRequestException()
            val b = input.read()
            if (b == -1) return null
            if (b !in 32..126 && b != 10 && b != 13) throw MalformedRequestException()
            out.append(b.toChar())
        }
        return out.toString()
    }

    private fun writeResponse(
        socket: Socket,
        status: Int,
        reason: String,
        html: String,
        extraHeaders: String = "",
    ) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Pragma: no-cache\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'\r\n" +
            extraHeaders +
            "Connection: close\r\n\r\n"
        runCatching {
            val output = socket.getOutputStream()
            output.write(head.toByteArray(StandardCharsets.US_ASCII))
            output.write(bytes)
            output.flush()
        }
    }

    private fun writeRaw(socket: Socket, raw: String) {
        runCatching {
            val output = socket.getOutputStream()
            output.write(raw.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
        }
    }

    private fun page(title: String, detail: String): String {
        val safeTitle = htmlEscape(title)
        val paragraphs = detail.split('\n').filter { it.isNotBlank() }
            .joinToString("") { "<p>${htmlEscape(it.take(300))}</p>" }
        val safeLink = htmlEscape(deepLinkUrl)
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<meta http-equiv=\"refresh\" content=\"2;url=$safeLink\">" +
            "<title>$safeTitle · Skynet</title>" +
            "<style>body{font-family:system-ui,sans-serif;display:grid;place-items:center;min-height:90vh;" +
            "margin:0;background:#101010;color:#f6f6f6}main{max-width:28rem;padding:2rem;text-align:center}" +
            "h1{font-size:1.5rem;font-weight:600}p{line-height:1.6;color:#b5b5b5;word-break:break-word}" +
            "a{display:inline-block;margin-top:1rem;padding:.75rem 1.5rem;border-radius:999px;" +
            "background:#f6f6f6;color:#101010;text-decoration:none;font-weight:600}</style></head>" +
            "<body><main><h1>$safeTitle</h1>$paragraphs" +
            "<p>Если браузер не вернулся автоматически, скопируйте полную ссылку из адресной строки и вставьте её в «Skynet» вручную, чтобы завершить вход.</p>" +
            "<a href=\"$safeLink\">Вернуться в «Skynet»</a></main></body></html>"
    }

    internal fun resultPage(title: String, detail: String) = page(title, detail)
    internal fun errorPage(title: String, detail: String) = page(title, detail)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { listener.close() }
            runCatching { activeSocket?.close() }
        }
    }

    companion object {
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        internal fun htmlEscape(input: String): String = buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(ch)
                }
            }
        }
    }
}
