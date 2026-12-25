package app.wingfall

import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import java.net.Proxy
import java.time.Duration
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request

/** The open connections of one chosen model. They stay warm between turns and all end together. */
internal class ModelTransport(private var client: OkHttpClient? = null) : AutoCloseable {
    private val lock = Any()
    private val running = HashSet<PlannerClient>()
    private var phone: GenerativeModel? = null
    private var closed = false

    /** False once the user has moved on to another model. */
    fun begin(turn: PlannerClient) = synchronized(lock) { !closed && running.add(turn) }

    fun end(turn: PlannerClient) {
        synchronized(lock) { running.remove(turn) }
    }

    fun call(request: Request, provider: ModelProvider): Call = whileOpen {
        val http = client ?: connect(request.url.isHttps, provider).also { client = it }
        http.newCall(request)
    }

    fun phone(): GenerativeModel = whileOpen { phone ?: Generation.getClient().also { phone = it } }

    private inline fun <T> whileOpen(use: () -> T): T = synchronized(lock) {
        if (closed) throw ProviderFailure(PlannerError.CANCELLED)
        use()
    }

    private fun connect(secure: Boolean, provider: ModelProvider) = OkHttpClient.Builder().run {
        connectTimeout(Duration.ofSeconds(8))
        // Each request has its own time limit, which also covers slow streams.
        readTimeout(Duration.ZERO)
        // Finds a connection that a mobile network silently dropped.
        pingInterval(Duration.ofSeconds(5))
        // A redirect could carry the key to another server.
        followRedirects(false)
        followSslRedirects(false)
        retryOnConnectionFailure(false)
        // Local servers often close quiet connections after five seconds, so give them up sooner.
        if (!secure || provider == ModelProvider.CUSTOM) connectionPool(ConnectionPool(2, 3, SECONDS))
        if (!secure) proxy(Proxy.NO_PROXY)
        build()
    }

    /** Forgets idle connections, so that the next request opens a new one. */
    fun evict() {
        synchronized(lock) { client }?.connectionPool?.evictAll()
    }

    override fun close() {
        val stopping: List<PlannerClient>
        val http: OkHttpClient?
        val device: GenerativeModel?
        synchronized(lock) {
            if (closed) return
            closed = true
            stopping = running.toList()
            running.clear()
            http = client.also { client = null }
            device = phone.also { phone = null }
        }
        stopping.forEach(PlannerClient::cancel)
        if (http == null && device == null) return
        // May write to the network, and this can be called from the main thread.
        Dispatchers.IO.asExecutor().execute {
            http?.connectionPool?.evictAll()
            device?.close()
        }
    }
}
