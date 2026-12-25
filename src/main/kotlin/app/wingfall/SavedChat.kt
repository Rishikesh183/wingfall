package app.wingfall

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.core.content.edit
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class WingfallApp : Application() {
    internal lateinit var chat: SavedChat
    override fun onCreate() {
        super.onCreate()
        chat = SavedChat(this)
        chat.restoreSelected()?.let { ModelSession.current = ModelSession(it, null) }
    }
}

// Keep one login across process restarts. Screen sharing, prompts and other providers' keys are never saved.
internal class SavedChat(context: Context, private val alias: String = "wingfall.chat.v1") {
    private val file = AtomicFile(File(context.noBackupFilesDir, alias))
    private val prefs = context.getSharedPreferences(alias, Context.MODE_PRIVATE)
    @Volatile var config: PlannerConfig? = null
        private set

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun restoreSelected(): PlannerConfig? {
        if (!file.baseFile.exists()) return null
        return runCatching {
            val data = file.readFully()
            require(data.size in 29..131072)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, data, 0, 12))
            val saved = JSONObject(cipher.doFinal(data, 12, data.size - 12).decodeToString())
            val account = ProviderAccount.restore(saved)
            val provider = ModelProvider.CHATGPT
            val restored = PlannerConfig(provider.url, saved.getString("model"), provider = provider,
                account = account, effort = saved.opt("effort") as? String)
            require(restored.isValid)
            observe(restored)
            restored.takeIf { prefs.getBoolean("selected", false) }
        }.getOrNull()
    }

    private fun observe(value: PlannerConfig) {
        config?.account?.onCredentialChange = null
        config = value
        val account = requireNotNull(value.account)
        account.onCredentialChange = { persist(value) }
    }

    fun select(value: PlannerConfig?): Boolean {
        val chat = value?.takeIf { it.provider == ModelProvider.CHATGPT && it.isValid }
        prefs.edit(commit = true) { putBoolean("selected", chat != null) }
        if (chat == null) return true
        observe(chat)
        return persist(chat)
    }

    @Synchronized fun forget(account: ProviderAccount) {
        if (config?.account !== account) return
        account.onCredentialChange = null
        config = null
        file.delete()
        prefs.edit(commit = true) { clear() }
    }

    private fun persist(value: PlannerConfig): Boolean {
        val account = requireNotNull(value.account)
        val snapshot = account.snapshot()
        synchronized(this) {
            if (config !== value) return false
            if (snapshot == null) {
                forget(account)
                return false
            }
            return runCatching {
                snapshot.put("model", value.model).put("effort", value.effort)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key(true))
                val encrypted = cipher.doFinal(snapshot.toString().encodeToByteArray())
                require(cipher.iv.size == 12)
                val output = file.startWrite()
                try {
                    output.write(cipher.iv)
                    output.write(encrypted)
                    file.finishWrite(output)
                } catch (error: Exception) {
                    file.failWrite(output)
                    throw error
                }
                true
            }.getOrElse {
                forget(account)
                false
            }
        }
    }
}
