package app.wingfall

import java.net.URI
import java.net.URISyntaxException
import java.net.URL

/** Where a model can run. An empty [url] is either no server at all or one the user types in. */
internal enum class ModelProvider(val title: Int, val url: String = "") {
    PHONE(R.string.provider_phone),
    CHATGPT(R.string.provider_chatgpt, "https://api.openai.com/v1"),
    OPENAI(R.string.provider_openai, "https://api.openai.com/v1"),
    ANTHROPIC(R.string.provider_anthropic, "https://api.anthropic.com/v1"),
    GEMINI(R.string.provider_gemini, "https://generativelanguage.googleapis.com/v1beta/openai"),
    OPENROUTER(R.string.provider_openrouter, "https://openrouter.ai/api/v1"),
    DEEPSEEK(R.string.provider_deepseek, "https://api.deepseek.com"),
    GROQ(R.string.provider_groq, "https://api.groq.com/openai/v1"),
    /** Claude Code or Codex on the user's own laptop, reached only through their Tailscale network. */
    LAPTOP(R.string.provider_laptop),
    OLLAMA(R.string.provider_ollama, "http://127.0.0.1:11434/v1"),
    LM_STUDIO(R.string.provider_lm_studio, "http://127.0.0.1:1234/v1"),
    CUSTOM(R.string.provider_custom)
}

internal const val GROQ_DEFAULT_MODEL = "openai/gpt-oss-120b"
internal const val LAPTOP_DEFAULT_MODEL = "claude-code"

internal val ModelProvider.editableUrl get() = this == ModelProvider.LAPTOP || this == ModelProvider.CUSTOM

internal val ModelProvider.requiresKey get() = when (this) {
    ModelProvider.LAPTOP -> true
    ModelProvider.CHATGPT -> false
    else -> url.startsWith("https://")
}

/** A server the user runs, which gets settings that hosted services would reject. */
internal val ModelProvider.selfHosted get() = this == ModelProvider.CUSTOM || url.startsWith("http://")

/** gpt-live models only hold voice sessions and can't plan. */
internal fun ModelProvider.acceptsPlanner(id: String) =
    !(this == ModelProvider.OPENAI && id.startsWith("gpt-live", ignoreCase = true))

/** True for https://name.tailnet.ts.net/v1, which only the user's own devices can reach. */
internal fun laptopAddress(host: String, path: String) = host.endsWith(".ts.net") && path.removeSuffix("/") == "/v1"

/** Text a person can see in full: nothing invisible, no line breaks, no direction tricks. */
internal fun String.isVisibleValue(limit: Int): Boolean {
    if (isBlank() || length > limit) return false
    val hidden = setOf(Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.LINE_SEPARATOR,
        Character.PARAGRAPH_SEPARATOR).map(Byte::toInt)
    return codePoints().noneMatch { Character.getType(it) in hidden }
}

internal fun String.validModelId() = this == trim() && isVisibleValue(200)

/** One chosen model and how to reach it. Not a data class, so the key can't end up in a log line. */
internal class PlannerConfig(
    val baseUrl: String, val model: String, val token: String = "", val noThinking: Boolean = false,
    val provider: ModelProvider = ModelProvider.CUSTOM, val account: ProviderAccount? = null, val effort: String? = null
) {
    val phone get() = provider == ModelProvider.PHONE
    private val address = if (phone || !credentialsFit()) null else serverAddress()

    val modelsEndpoint: URL? = address?.let { URL("$it/models") }
    val endpoint: URL? = if (address == null || !model.validModelId() || !provider.acceptsPlanner(model)) null
        else URL(address + if (provider == ModelProvider.CHATGPT) "/responses" else "/chat/completions")

    val isValid get() = if (phone) model == PHONE_MODEL && baseUrl.isEmpty() && token.isEmpty() && account == null
        else endpoint != null

    /** Exactly the kind of login this provider takes, so a key can never go to the wrong service. */
    private fun credentialsFit() = when {
        token.length > 4096 || token.any { it !in '!'..'~' } -> false
        account != null -> account.provider == provider && token.isEmpty()
        provider == ModelProvider.CHATGPT -> false
        else -> token.isNotBlank() || !provider.requiresKey
    }

    private fun serverAddress(): String? {
        if (!provider.editableUrl && baseUrl != provider.url || baseUrl.length !in 1..512) return null
        val uri = try { URI(baseUrl) } catch (_: URISyntaxException) { return null }
        val host = uri.host ?: return null
        val path = uri.rawPath
        // No user names, odd ports, queries or fragments: the address must be just what it looks like.
        val plain = uri.rawAuthority == host + (if (uri.port == -1) "" else ":${uri.port}") &&
            (uri.port == -1 || uri.port in 1..65535) && uri.rawQuery == null && uri.rawFragment == null
        val onThisPhone = uri.scheme == "http" && host == "127.0.0.1" && token.isEmpty()
        val folders = path.split('/')
        val fits = when (provider) {
            ModelProvider.LAPTOP -> uri.scheme == "https" && laptopAddress(host, path)
            ModelProvider.CUSTOM -> SERVER_PATH.matches(path)
            else -> true
        }
        val safe = plain && fits && (uri.scheme == "https" || onThisPhone) && "." !in folders && ".." !in folders
        return if (safe) baseUrl.removeSuffix("/") else null
    }

    companion object {
        const val PHONE_MODEL = "Gemini Nano"
        private val SERVER_PATH = Regex("""(?:/[\w.~-]+)*/v1/?""")

        fun phone() = PlannerConfig("", PHONE_MODEL, provider = ModelProvider.PHONE)
    }
}
