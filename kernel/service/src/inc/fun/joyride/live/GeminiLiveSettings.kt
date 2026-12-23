package inc.`fun`.joyride.live

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local settings plus the Gemini Live API key.
 * The key is encrypted with a non-exportable AndroidKeyStore AES-GCM key and never written in plain text.
 */
class GeminiLiveSettings(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("gemini_live", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_ALIAS = "joyride.gemini.live.apikey"
        private const val PREF_KEY = "api_key_gcm"
        private const val OPENROUTER_ALIAS = "joyride.openrouter.apikey"
        private const val PREF_OPENROUTER_KEY = "openrouter_key_gcm"
        private const val PREF_OPENROUTER_ENABLED = "openrouter_fallback_enabled"
        private const val PREF_OPENROUTER_MODEL = "openrouter_model"
        private const val PREF_MODEL = "model"
        private const val PREF_VOICE = "voice"
        private const val PREF_LANGUAGE = "language"
        private const val PREF_THINKING = "thinking"
        private const val PREF_FPS = "fps_profile"
        private const val PREF_AX_OVERLAY = "show_ax_overlay"
        private const val PREF_VISION_MODE = "vision_mode"
        private const val PREF_VISION_DEFAULT_MIGRATED = "vision_default_migrated_1fps"
        private const val PREF_CUSTOM_PROMPT = "custom_prompt"
        private const val GCM_TAG_BITS = 128
        private const val IV_BYTES = 12

        /**
         * One-time prefs migration: devices that stored ON_DEMAND as the old implicit default switch to
         * CONTINUOUS 1 FPS on update. Returns the mode to write, or null when nothing needs to change.
         * Once the migration flag is set, a manual ON_DEMAND choice is respected forever after.
         */
        fun visionModeAfterMigration(stored: String?, alreadyMigrated: Boolean): VisionMode? =
            VisionMode.migratedDefault(stored, alreadyMigrated)
    }

    init {
        migrateVisionModeTo1Fps()
    }

    private fun migrateVisionModeTo1Fps() {
        if (prefs.getBoolean(PREF_VISION_DEFAULT_MIGRATED, false)) return
        val stored = prefs.getString(PREF_VISION_MODE, null)
        val editor = prefs.edit().putBoolean(PREF_VISION_DEFAULT_MIGRATED, true)
        visionModeAfterMigration(stored, alreadyMigrated = false)?.let { editor.putString(PREF_VISION_MODE, it.name) }
        editor.apply()
    }

    private fun secretKey(alias: String = KEY_ALIAS): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    @Synchronized
    private fun saveSecret(prefKey: String, alias: String, raw: String) {
        val key = raw.trim()
        require(key.isNotEmpty()) { "API key is empty" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(alias))
        val encrypted = cipher.doFinal(key.toByteArray(Charsets.UTF_8))
        val blob = cipher.iv + encrypted
        prefs.edit().putString(prefKey, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    @Synchronized
    private fun readSecret(prefKey: String, alias: String): String? {
        val stored = prefs.getString(prefKey, null) ?: return null
        return runCatching {
            val blob = Base64.decode(stored, Base64.NO_WRAP)
            if (blob.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(alias), GCMParameterSpec(GCM_TAG_BITS, blob, 0, IV_BYTES))
            String(cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES), Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    @Synchronized
    private fun clearSecret(prefKey: String, alias: String) {
        prefs.edit().remove(prefKey).apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    @Synchronized
    fun saveApiKey(raw: String) = saveSecret(PREF_KEY, KEY_ALIAS, raw)

    fun apiKey(): String? = readSecret(PREF_KEY, KEY_ALIAS)

    fun hasApiKey(): Boolean = prefs.contains(PREF_KEY) && apiKey() != null

    @Synchronized
    fun clearApiKey() = clearSecret(PREF_KEY, KEY_ALIAS)

    // ---- Easter egg: OpenRouter :free fallback (encrypted, AndroidKeyStore AES-GCM) ------

    @Synchronized
    fun saveOpenRouterKey(raw: String) = saveSecret(PREF_OPENROUTER_KEY, OPENROUTER_ALIAS, raw)

    fun openRouterKey(): String? = readSecret(PREF_OPENROUTER_KEY, OPENROUTER_ALIAS)

    fun hasOpenRouterKey(): Boolean = prefs.contains(PREF_OPENROUTER_KEY) && openRouterKey() != null

    @Synchronized
    fun clearOpenRouterKey() = clearSecret(PREF_OPENROUTER_KEY, OPENROUTER_ALIAS)

    var openRouterFallbackEnabled: Boolean
        get() = prefs.getBoolean(PREF_OPENROUTER_ENABLED, false)
        set(value) = prefs.edit().putBoolean(PREF_OPENROUTER_ENABLED, value).apply()

    /** Last auto-picked :free vision model id (displayed in the easter-egg panel). */
    var openRouterModel: String
        get() = prefs.getString(PREF_OPENROUTER_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(PREF_OPENROUTER_MODEL, value.trim()).apply()

    var model: String
        get() = prefs.getString(PREF_MODEL, GeminiLiveProtocol.DEFAULT_MODEL)?.takeIf { it.isNotBlank() }
            ?: GeminiLiveProtocol.DEFAULT_MODEL
        set(value) = prefs.edit().putString(PREF_MODEL, value.trim().removePrefix("models/")).apply()

    var voice: String
        get() = prefs.getString(PREF_VOICE, GeminiLiveProtocol.DEFAULT_VOICE)?.takeIf { it.isNotBlank() }
            ?: GeminiLiveProtocol.DEFAULT_VOICE
        set(value) = prefs.edit().putString(PREF_VOICE, value.trim().ifEmpty { GeminiLiveProtocol.DEFAULT_VOICE }).apply()

    /** BCP-47 locale conditioning. Empty = automatic (model default en-US conditioning). */
    var languageCode: String
        get() = prefs.getString(PREF_LANGUAGE, GeminiLiveProtocol.DEFAULT_LANGUAGE) ?: GeminiLiveProtocol.DEFAULT_LANGUAGE
        set(value) = prefs.edit().putString(PREF_LANGUAGE, value.trim()).apply()

    /** Live Interactions thinking_level is lowercase; gemini-live-duplex-1 falls back to "medium". */
    var thinkingLevel: String
        get() = GeminiLiveProtocol.normalizeThinking(model, prefs.getString(PREF_THINKING, null))
        set(value) = prefs.edit().putString(PREF_THINKING, GeminiLiveProtocol.normalizeThinking(model, value)).apply()

    /** JPEG resolution/quality profile for on-demand frames. */
    var visionProfile: VisionProfile
        get() = VisionProfile.from(prefs.getString(PREF_FPS, VisionProfile.BALANCED.name))
        set(value) = prefs.edit().putString(PREF_FPS, value.name).apply()

    /** CONTINUOUS 1 FPS (default real-time live screen) or ON_DEMAND (optional quota saver). */
    var visionMode: VisionMode
        get() = VisionMode.from(prefs.getString(PREF_VISION_MODE, VisionMode.DEFAULT.name))
        set(value) = prefs.edit().putString(PREF_VISION_MODE, value.name).apply()

    var showAxOverlay: Boolean
        get() = prefs.getBoolean(PREF_AX_OVERLAY, false)
        set(value) = prefs.edit().putBoolean(PREF_AX_OVERLAY, value).apply()

    var customPrompt: String
        get() = prefs.getString(PREF_CUSTOM_PROMPT, "") ?: ""
        set(value) = prefs.edit().putString(PREF_CUSTOM_PROMPT, value.trim().take(4000)).apply()

    fun systemInstruction(): String = GeminiLiveSystemPrompt.forModel(model, customPrompt)

    fun setupConfig(): GeminiLiveProtocol.LiveSetupConfig =
        GeminiLiveProtocol.LiveSetupConfig(
            model = model,
            voiceName = voice,
            languageCode = languageCode,
            thinkingLevel = GeminiLiveProtocol.normalizeThinking(model, thinkingLevel),
            systemInstruction = systemInstruction(),
            toolDeclarations = GeminiLiveTools.declarations(),
        )
}
