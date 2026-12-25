package app.wingfall

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.SystemClock.elapsedRealtime
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.UUID

/*
 * Signing in happens in the user's own browser. When they are done, the browser is sent back to a tiny
 * server on this phone, which takes one answer and closes.
 */

internal class LoginCode(val code: String, val client: String?)

private const val CALLBACK = "/auth/callback"
private const val LONGEST_REQUEST = 8 * 1024
private const val TIME_TO_SIGN_IN_MS = 140_000L
private const val TIME_TO_SEND_MS = 1_500

private val clientName = Regex("[A-Za-z0-9_-]{1,256}")

/**
 * Reads the first line of what the browser sent. Null if the user said no. Any app on the phone can
 * send something here, so whatever isn't exactly the expected answer throws and is ignored.
 */
internal fun loginCallback(request: String, state: String, route: String = CALLBACK): LoginCode? {
    val parts = request.split(' ')
    require(parts.size == 3 && parts[0] == "GET" && parts[2] == "HTTP/1.1" && '#' !in parts[1])
    val address = parts[1].split('?', limit = 2)
    require(address[0] == route)
    // A route of its own can be known only to the service, which may then leave the state out to say no.
    val secretRoute = route != CALLBACK
    if (address.size == 1 && secretRoute) return null
    val answer = readQuery(address.last().takeIf { address.size == 2 } ?: throw IllegalArgumentException())
    val declined = "error" in answer
    if (secretRoute && answer["error"] == "access_denied" && "state" !in answer && "code" !in answer) return null
    require(answer["state"] == state)
    if (declined) return null

    val code = requireNotNull(answer["code"])
    require(code.length in 1..4096 && code.none { it <= ' ' || it > '~' })
    val client = answer["client_id"]
    require(client == null || clientName.matches(client))
    return LoginCode(code, client)
}

/** Throws if a name is there twice, since it would be unclear which one counts. */
private fun readQuery(query: String): Map<String, String> {
    fun decoded(text: String) = URLDecoder.decode(text, "UTF-8")
    val pairs = query.split('&').map { decoded(it.substringBefore('=')) to decoded(it.substringAfter('=', "")) }
    return pairs.toMap().also { require(it.size == pairs.size) }
}

internal class BrowserSignIn(provider: ModelProvider = ModelProvider.CHATGPT) : Closeable {
    // Only this phone can reach it, on a port that Android picks.
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val route = when (provider) {
        ModelProvider.OPENROUTER -> "$CALLBACK/${UUID.randomUUID()}"
        else -> CALLBACK
    }
    val callback = "http://127.0.0.1:${server.localPort}$route"

    override fun close() = server.close()

    /** Waits for the browser and shows [message] in it. Null if the user said no or this was closed. */
    fun await(state: String, message: String): LoginCode? {
        val end = elapsedRealtime() + TIME_TO_SIGN_IN_MS
        while (!server.isClosed) {
            server.soTimeout = timeLeft(end)
            server.accept().use { browser ->
                val answer = runCatching { loginCallback(browser.firstLine(end), state, route) }
                answer.onSuccess { code ->
                    // The browser may be closed as soon as the user is back here, which is fine.
                    runCatching { browser.show(message) }
                    return code
                }
                answer.exceptionOrNull()?.let { if (it !is IllegalArgumentException && it !is IOException) throw it }
            }
        }
        return null
    }

    private fun timeLeft(end: Long): Int {
        val left = end - elapsedRealtime()
        return if (left > 0) left.toInt() else throw SocketTimeoutException()
    }

    private fun Socket.firstLine(end: Long): String {
        soTimeout = TIME_TO_SEND_MS
        val input: InputStream = getInputStream().buffered()
        return buildString {
            while (true) {
                timeLeft(end)
                val next = input.read()
                if (next == '\r'.code) break
                require(next in ' '.code..'~'.code && length < LONGEST_REQUEST - 1)
                append(next.toChar())
            }
        }
    }

    /** The page repeats nothing of the address, since that holds the code. */
    private fun Socket.show(message: String) {
        val page = message.toByteArray()
        val head = listOf(
            "HTTP/1.1 200 OK", "Content-Type: text/plain; charset=utf-8", "Content-Length: ${page.size}",
            "Cache-Control: no-store", "Referrer-Policy: no-referrer", "Connection: close"
        ).joinToString("\r\n", postfix = "\r\n\r\n")
        getOutputStream().write(head.toByteArray() + page)
    }
}

/** Keeps Wingfall awake while the browser is in front. Otherwise nobody would be there to take the answer. */
class SignInService : Service() {
    private companion object {
        const val CHANNEL = "model_login"
        const val NOTICE = 37
    }

    override fun onBind(intent: Intent) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val waiting = getString(R.string.sign_in_waiting)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, waiting, NotificationManager.IMPORTANCE_LOW))
        val notice = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.quick_tile).setContentTitle(waiting)
        startForeground(NOTICE, notice.setOngoing(true).build())
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) = stopSelf()
}
