package app.wingfall

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import java.math.BigInteger
import java.net.URL
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONException
import org.json.JSONObject

// Signing in through the browser with OAuth and PKCE. The app never sees a password.

private object OpenAi {
    const val ISSUER = "https://auth.openai.com"
    const val TOKEN = "$ISSUER/api/accounts/oauth/token"
    const val REVOKE = "$ISSUER/api/accounts/oauth/revoke"
    const val KEYS = "$ISSUER/.well-known/jwks.json"
    const val API = "https://api.openai.com/v1"
    const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
    /** Asks OpenAI to register this installation and give it an ID of its own. */
    const val UNREGISTERED = "dynamic_agent_client"
}

private const val MAX_REPLY = 128 * 1024
private const val MAX_TOKEN = 16 * 1024
/** Renew a little early, so a token can't run out on its way to the server. */
private const val EARLY_SECONDS = 30

private fun now() = System.currentTimeMillis() / 1000
private fun ByteArray.base64Url() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
private fun String.fromBase64Url() = Base64.getUrlDecoder().decode(this)
private fun String.sha256() = MessageDigest.getInstance("SHA-256").digest(toByteArray()).base64Url()
private fun secret() = ByteArray(32).also(SecureRandom()::nextBytes).base64Url()
private fun form(vararg fields: Pair<String, String>) =
    fields.joinToString("&") { (name, value) -> name + "=" + URLEncoder.encode(value, "UTF-8") }

private fun JSONObject.required(name: String) = (get(name) as String).also { require(it.isNotBlank()) }

private fun https(address: String, body: String? = null, type: String = "application/x-www-form-urlencoded"): String {
    val connection = URL(address).openConnection() as HttpsURLConnection
    return try {
        connection.run {
            connectTimeout = 8_000
            readTimeout = 12_000
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
        }
        if (body != null) {
            val bytes = body.toByteArray()
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", type)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
        }
        if (connection.responseCode != 200) throw ProviderFailure(connection.providerError(account = true))
        val reply = connection.inputStream.use { it.boundedBytes(MAX_REPLY) } ?: throw ProviderFailure(PlannerError.HTTP)
        reply.decodeToString(throwOnInvalidSequence = true)
    } finally {
        connection.disconnect()
    }
}

/**
 * Checks that an ID token was signed by OpenAI, for this app and for this very sign-in.
 * Returns a hash that stands for the person, or throws.
 */
internal fun verifyIdentity(jwt: String, keys: JSONObject, client: String, nonce: String): String {
    val (header, claims, signature) = jwt.split('.').also { require(it.size == 3) }
    fun read(part: String) = checkedObject(part.fromBase64Url().decodeToString(throwOnInvalidSequence = true))

    val algorithm = read(header)
    require(algorithm.required("alg") == "RS256")
    val id = algorithm.required("kid")
    val key = keys.getJSONArray("keys").objects().single { it.optString("kid") == id }
    require(key.required("kty") == "RSA" && key.optString("use", "sig") == "sig")
    fun number(name: String) = BigInteger(1, key.required(name).fromBase64Url())
    val trusted = Signature.getInstance("SHA256withRSA").run {
        initVerify(KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(number("n"), number("e"))))
        update("$header.$claims".toByteArray())
        verify(signature.fromBase64Url())
    }
    require(trusted)

    val claim = read(claims)
    require(claim.required("iss") == OpenAi.ISSUER && claim.required("nonce") == nonce)
    val readers = claim.optJSONArray("aud")?.let { list -> List(list.length()) { list.get(it) } } ?: listOf(claim.required("aud"))
    require(client in readers)
    // With several audiences, or whenever it is given, the authorized party must be us as well.
    if (readers.size > 1 || claim.has("azp")) require(claim.required("azp") == client)
    val time = now()
    require(claim.getLong("exp") > time && claim.optLong("nbf") <= time)
    return claim.required("sub").sha256()
}

/** The user signed in but didn't allow, or can't have, the use of their plan. */
internal class PlanPermissionMissing : RuntimeException()

/** A signed-in account. It renews its own access and can be asked for it from any thread. */
internal class ProviderAccount private constructor(
    val provider: ModelProvider, private var access: String, private val client: String = "",
    private var refresh: String = "", private var expires: Long = Long.MAX_VALUE
) {
    /** Called after every change, so that a saved login stays usable. */
    @Volatile var onCredentialChange: (() -> Unit)? = null

    /** What has to be saved to stay signed in, or null if there is nothing worth saving. */
    @Synchronized fun snapshot(): JSONObject? {
        if (provider != ModelProvider.CHATGPT || access.isBlank() || refresh.isBlank()) return null
        return JSONObject(mapOf("client" to client, "access" to access, "refresh" to refresh, "expires" to expires))
    }

    /** Access for the next request, renewed through [requestToken] when it is about to run out. */
    @Synchronized fun bearer(requestToken: (String, String) -> String = { address, body -> https(address, body) }): String {
        if (access.isBlank()) throw ProviderFailure(PlannerError.SIGN_IN)
        if (now() + EARLY_SECONDS >= expires) renew(requestToken)
        require(access.length <= MAX_TOKEN && access.all { it in '!'..'~' })
        return access
    }

    private fun renew(requestToken: (String, String) -> String) {
        try {
            if (refresh.isBlank()) throw ProviderFailure(PlannerError.SIGN_IN)
            accept(checkedObject(requestToken(OpenAi.TOKEN, form("grant_type" to "refresh_token",
                "refresh_token" to refresh, "client_id" to client, "resource" to OpenAi.API))))
        } catch (failure: RuntimeException) {
            // Only a clear "no" ends the login. A server hiccup must not sign anyone out.
            if (failure is PlanPermissionMissing || failure is ProviderFailure && failure.reason == PlannerError.SIGN_IN) forget()
            throw if (failure is IllegalArgumentException || failure is ClassCastException)
                ProviderFailure(PlannerError.HTTP) else failure
        } catch (_: JSONException) {
            throw ProviderFailure(PlannerError.HTTP)
        }
    }

    private fun accept(reply: JSONObject) {
        if (OpenAi.PLAN_SCOPE !in reply.required("scope").split(' ')) throw PlanPermissionMissing()
        require(reply.required("token_type").equals("Bearer", ignoreCase = true))
        val seconds = reply.getLong("expires_in").also { require(it in 1..86_400) }
        val token = reply.required("access_token")
        // Each renewal may replace the renewal token too.
        if (reply.has("refresh_token")) refresh = reply.required("refresh_token")
        access = token
        expires = now() + seconds
        onCredentialChange?.invoke()
    }

    /**
     * The server turned [header] down. True if it is worth trying again. Another request may
     * already have renewed the access, in which case that is used as it is.
     */
    @Synchronized fun rejected(header: String): Boolean {
        if (provider != ModelProvider.CHATGPT || access.isBlank() || refresh.isBlank()) return false
        if (header.removePrefix("Bearer ") == access) expires = 0
        return true
    }

    private fun forget() {
        access = ""
        refresh = ""
        onCredentialChange?.invoke()
    }

    /** Forgets the login here first, then tells the server. */
    @Synchronized fun signOut() {
        val old = refresh
        forget()
        if (old.isNotBlank()) https(OpenAi.REVOKE,
            form("token" to old, "token_type_hint" to "refresh_token", "client_id" to client))
    }

    companion object {
        fun openRouter(key: String) = ProviderAccount(ModelProvider.OPENROUTER, key)

        fun chatGpt(client: String, reply: JSONObject) =
            ProviderAccount(ModelProvider.CHATGPT, "", client).apply { accept(reply) }

        fun restore(saved: JSONObject) = with(saved) {
            ProviderAccount(ModelProvider.CHATGPT, required("access"), required("client"), required("refresh"), getLong("expires"))
        }
    }
}

/** One attempt to sign in: the page to open, and turning what comes back into an account. */
internal class ProviderLogin(val provider: ModelProvider, context: Context, newAccount: Boolean = false) {
    private val saved = context.getSharedPreferences("model_registration", Context.MODE_PRIVATE)
    private val known = saved.getString("client", null)
    /** The ID to sign in with. A new account needs a new one. */
    private val registered = if (newAccount) null else saved.getString("pending_client", null) ?: known
    private val verifier = secret()
    private val nonce = secret()
    private var proven: Pair<String, String>? = null
    val state = secret()

    fun authorize(callback: String): Uri = when (provider) {
        ModelProvider.CHATGPT -> OpenAi.ISSUER + "/api/accounts/authorize?" + form(
            "client_id" to (registered ?: OpenAi.UNREGISTERED), "redirect_uri" to callback, "response_type" to "code",
            "scope" to "openid profile email offline_access resource.invoke " + OpenAi.PLAN_SCOPE,
            "resource" to OpenAi.API, "state" to state, "nonce" to nonce,
            "code_challenge" to verifier.sha256(), "code_challenge_method" to "S256",
            "ext_agent_host_id" to installation()
        ) + if (registered == null) "&agent_name_hint=Wingfall" else ""
        ModelProvider.OPENROUTER -> "https://openrouter.ai/auth?" + form(
            "callback_url" to callback, "state" to state,
            "code_challenge" to verifier.sha256(), "code_challenge_method" to "S256",
            "key_label" to "Wingfall", "expiration" to "1-hour")
        else -> error("No sign-in for $provider")
    }.toUri()

    /** A random name for this installation. It says nothing about the phone or its owner. */
    private fun installation() = saved.getString("host", null)
        ?: "urn:uuid:${UUID.randomUUID()}".also { saved.edit(commit = true) { putString("host", it) } }

    /** The ID this sign-in belongs to. It is kept even if the rest fails, to be used next time. */
    internal fun issuedClient(result: LoginCode): String {
        check(provider == ModelProvider.CHATGPT)
        val client = requireNotNull(result.client ?: registered)
        require(client != OpenAi.UNREGISTERED && client == (registered ?: client))
        if (registered == null) saved.edit(commit = true) { putString("pending_client", client) }
        return client
    }

    fun exchange(callback: String, result: LoginCode): ProviderAccount {
        if (provider == ModelProvider.OPENROUTER) {
            val body = JSONObject(mapOf("code" to result.code, "code_verifier" to verifier, "code_challenge_method" to "S256"))
            val reply = https("https://openrouter.ai/api/v1/auth/keys", body.toString(), "application/json")
            return ProviderAccount.openRouter(checkedObject(reply).required("key"))
        }
        val client = issuedClient(result)
        val reply = checkedObject(https(OpenAi.TOKEN, form("grant_type" to "authorization_code", "code" to result.code,
            "code_verifier" to verifier, "client_id" to client, "redirect_uri" to callback, "resource" to OpenAi.API)))
        val person = verifyIdentity(reply.required("id_token"), checkedObject(https(OpenAi.KEYS)), client, nonce)
        // A known registration belongs to one person. Someone else has to start a new one.
        if (client == known) require(saved.getString("subject_hash", null) == person)
        return ProviderAccount.chatGpt(client, reply).also { proven = client to person }
    }

    fun rememberRegistration() {
        val (client, person) = proven ?: return
        saved.edit {
            putString("client", client)
            putString("subject_hash", person)
            remove("pending_client")
        }
    }
}
