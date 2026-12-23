package app.tatani.android.data.remote

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AuthSession(
    val userId: String,
    val email: String?,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochSec: Long,
    val learningLanguage: String = "ja",
    val userLevel: String = "none",
)

interface SessionBacking {
    fun getString(key: String, defaultValue: String?): String?
    fun getLong(key: String, defaultValue: Long): Long
    fun getInt(key: String, defaultValue: Int): Int
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun edit(block: SessionEditor.() -> Unit)
}

interface SessionEditor {
    fun putString(key: String, value: String?)
    fun putLong(key: String, value: Long)
    fun putInt(key: String, value: Int)
    fun putBoolean(key: String, value: Boolean)
    fun remove(key: String)
}

private class SharedPrefsSessionBacking(
    private val prefs: SharedPreferences,
) : SessionBacking {
    override fun getString(key: String, defaultValue: String?): String? = prefs.getString(key, defaultValue)
    override fun getLong(key: String, defaultValue: Long): Long = prefs.getLong(key, defaultValue)
    override fun getInt(key: String, defaultValue: Int): Int = prefs.getInt(key, defaultValue)
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = prefs.getBoolean(key, defaultValue)
    override fun edit(block: SessionEditor.() -> Unit) {
        val editor = prefs.edit()
        object : SessionEditor {
            override fun putString(key: String, value: String?) { editor.putString(key, value) }
            override fun putLong(key: String, value: Long) { editor.putLong(key, value) }
            override fun putInt(key: String, value: Int) { editor.putInt(key, value) }
            override fun putBoolean(key: String, value: Boolean) { editor.putBoolean(key, value) }
            override fun remove(key: String) { editor.remove(key) }
        }.block()
        editor.apply()
    }
}

private class InMemorySessionBacking : SessionBacking {
    private val map = HashMap<String, Any>()

    @Synchronized
    override fun getString(key: String, defaultValue: String?): String? =
        (map[key] as? String) ?: defaultValue

    @Synchronized
    override fun getLong(key: String, defaultValue: Long): Long =
        (map[key] as? Long) ?: defaultValue

    @Synchronized
    override fun getInt(key: String, defaultValue: Int): Int =
        (map[key] as? Int) ?: defaultValue

    @Synchronized
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        (map[key] as? Boolean) ?: defaultValue

    @Synchronized
    override fun edit(block: SessionEditor.() -> Unit) {
        object : SessionEditor {
            override fun putString(key: String, value: String?) {
                if (value == null) map.remove(key) else map[key] = value
            }
            override fun putLong(key: String, value: Long) { map[key] = value }
            override fun putInt(key: String, value: Int) { map[key] = value }
            override fun putBoolean(key: String, value: Boolean) { map[key] = value }
            override fun remove(key: String) { map.remove(key) }
        }.block()
    }
}

data class SavedCastDevice(
    val host: String,
    val port: Int = 8009,
    val name: String,
)

class SessionStore private constructor(
    private val backing: SessionBacking,
) {
    constructor(context: Context) : this(
        SharedPrefsSessionBacking(
            context.applicationContext.getSharedPreferences(
                "tatani_auth_session",
                Context.MODE_PRIVATE
            )
        )
    )

    private val _session = MutableStateFlow(loadFromBacking())
    val session: StateFlow<AuthSession?> = _session.asStateFlow()

    private val _boostersEnabled = MutableStateFlow(backing.getBoolean("boosters_enabled", true))
    val boostersEnabled: StateFlow<Boolean> = _boostersEnabled.asStateFlow()

    private val _boosterIntervalMinutes = MutableStateFlow(
        backing.getInt("booster_interval_minutes", 60).coerceIn(15, 240)
    )
    val boosterIntervalMinutes: StateFlow<Int> = _boosterIntervalMinutes.asStateFlow()

    private val _watchMaturityDays = MutableStateFlow(
        backing.getInt("watch_maturity_days", 14).coerceIn(0, 365)
    )
    val watchMaturityDays: StateFlow<Int> = _watchMaturityDays.asStateFlow()

    private val _watchAutoPauseTv = MutableStateFlow(
        backing.getBoolean("watch_auto_pause_tv", true)
    )
    val watchAutoPauseTv: StateFlow<Boolean> = _watchAutoPauseTv.asStateFlow()

    private val _tvSyncIp = MutableStateFlow(
        backing.getString("tv_sync_ip", DEFAULT_TV_IP)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_TV_IP
    )
    val tvSyncIp: StateFlow<String> = _tvSyncIp.asStateFlow()

    private val _tvOverlayFontSizePx = MutableStateFlow(
        backing.getInt("tv_overlay_font_px", 52).coerceIn(24, 96)
    )
    val tvOverlayFontSizePx: StateFlow<Int> = _tvOverlayFontSizePx.asStateFlow()

    private val _tvOverlayYOffsetPx = MutableStateFlow(
        backing.getInt("tv_overlay_y_offset_px", 24).coerceIn(0, 180)
    )
    val tvOverlayYOffsetPx: StateFlow<Int> = _tvOverlayYOffsetPx.asStateFlow()

    private val _tvOverlayBgAlpha = MutableStateFlow(
        backing.getInt("tv_overlay_bg_alpha", 145).coerceIn(0, 235)
    )
    val tvOverlayBgAlpha: StateFlow<Int> = _tvOverlayBgAlpha.asStateFlow()

    private val _tvOverlayTrackMode = MutableStateFlow(
        backing.getString("tv_overlay_track_mode", "PRIMARY_AUTO_HIDE") ?: "PRIMARY_AUTO_HIDE"
    )
    val tvOverlayTrackMode: StateFlow<String> = _tvOverlayTrackMode.asStateFlow()

    private val _tvTranslationLang = MutableStateFlow(
        backing.getString("tv_translation_lang", "en") ?: "en"
    )
    val tvTranslationLang: StateFlow<String> = _tvTranslationLang.asStateFlow()

    private val _tvGeminiApiKey = MutableStateFlow(
        backing.getString("tv_gemini_api_key", "")?.trim().orEmpty()
    )
    val tvGeminiApiKey: StateFlow<String> = _tvGeminiApiKey.asStateFlow()

    private val _tvGeminiModel = MutableStateFlow(
        backing.getString("tv_gemini_model", "")?.trim().orEmpty()
    )
    val tvGeminiModel: StateFlow<String> = _tvGeminiModel.asStateFlow()

    private val _tvGeminiCachedModels = MutableStateFlow(
        backing.getString("tv_gemini_cached_models", "")
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
    )
    val tvGeminiCachedModels: StateFlow<List<String>> = _tvGeminiCachedModels.asStateFlow()

    private val _tvSubtitleHoldMs = MutableStateFlow(
        backing.getLong("tv_subtitle_hold_ms", DEFAULT_TV_HOLD_MS).coerceIn(0L, 30_000L)
    )
    val tvSubtitleHoldMs: StateFlow<Long> = _tvSubtitleHoldMs.asStateFlow()

    private fun loadFromBacking(): AuthSession? {
        val uid = backing.getString("user_id", null) ?: return null
        val access = backing.getString("access_token", null) ?: return null
        val refresh = backing.getString("refresh_token", null) ?: return null
        return AuthSession(
            userId = uid,
            email = backing.getString("email", null),
            accessToken = access,
            refreshToken = refresh,
            expiresAtEpochSec = backing.getLong("expires_at", 0L),
            learningLanguage = backing.getString("learning_language", "ja") ?: "ja",
            userLevel = backing.getString("user_level", "none") ?: "none",
        )
    }

    @Synchronized
    fun saveSession(next: AuthSession) {
        backing.edit {
            putString("user_id", next.userId)
            putString("email", next.email)
            putString("access_token", next.accessToken)
            putString("refresh_token", next.refreshToken)
            putLong("expires_at", next.expiresAtEpochSec)
            putString("learning_language", next.learningLanguage)
            putString("user_level", next.userLevel)
        }
        _session.value = next
    }

    @Synchronized
    fun updateLanguagePrefs(learningLanguage: String, userLevel: String) {
        val current = _session.value ?: return
        saveSession(current.copy(learningLanguage = learningLanguage, userLevel = userLevel))
    }

    @Synchronized
    fun setBoostersEnabled(enabled: Boolean) {
        backing.edit { putBoolean("boosters_enabled", enabled) }
        _boostersEnabled.value = enabled
    }

    @Synchronized
    fun setBoosterIntervalMinutes(minutes: Int) {
        val clamped = minutes.coerceIn(15, 240)
        backing.edit { putInt("booster_interval_minutes", clamped) }
        _boosterIntervalMinutes.value = clamped
    }

    @Synchronized
    fun setWatchMaturityDays(days: Int) {
        val clamped = days.coerceIn(0, 365)
        backing.edit { putInt("watch_maturity_days", clamped) }
        _watchMaturityDays.value = clamped
    }

    @Synchronized
    fun setWatchAutoPauseTv(enabled: Boolean) {
        backing.edit { putBoolean("watch_auto_pause_tv", enabled) }
        _watchAutoPauseTv.value = enabled
    }

    @Synchronized
    fun setTvSyncIp(ip: String) {
        val cleaned = ip.trim().ifEmpty { DEFAULT_TV_IP }
        backing.edit { putString("tv_sync_ip", cleaned) }
        _tvSyncIp.value = cleaned
    }

    @Synchronized
    fun setTvOverlayStyle(fontSizePx: Int, yOffsetPx: Int, bgAlpha: Int) {
        val f = fontSizePx.coerceIn(24, 96)
        val y = yOffsetPx.coerceIn(0, 180)
        val a = bgAlpha.coerceIn(0, 235)
        backing.edit {
            putInt("tv_overlay_font_px", f)
            putInt("tv_overlay_y_offset_px", y)
            putInt("tv_overlay_bg_alpha", a)
        }
        _tvOverlayFontSizePx.value = f
        _tvOverlayYOffsetPx.value = y
        _tvOverlayBgAlpha.value = a
    }

    @Synchronized
    fun setTvOverlayTrackMode(mode: String) {
        val cleaned = mode.trim().uppercase().ifEmpty { "PRIMARY" }
        backing.edit { putString("tv_overlay_track_mode", cleaned) }
        _tvOverlayTrackMode.value = cleaned
    }

    @Synchronized
    fun setTvTranslationLang(lang: String) {
        val cleaned = lang.trim().lowercase().ifEmpty { "en" }
        backing.edit { putString("tv_translation_lang", cleaned) }
        _tvTranslationLang.value = cleaned
    }

    @Synchronized
    fun setTvGeminiApiKey(key: String) {
        val cleaned = key.trim()
        backing.edit {
            if (cleaned.isEmpty()) remove("tv_gemini_api_key")
            else putString("tv_gemini_api_key", cleaned)
        }
        _tvGeminiApiKey.value = cleaned
    }

    @Synchronized
    fun setTvGeminiModel(model: String) {
        val cleaned = model.trim().removePrefix("models/")
        backing.edit {
            if (cleaned.isEmpty()) remove("tv_gemini_model")
            else putString("tv_gemini_model", cleaned)
        }
        _tvGeminiModel.value = cleaned
    }

    @Synchronized
    fun setTvGeminiCachedModels(models: List<String>) {
        val cleaned = models.map { it.trim().removePrefix("models/") }.filter { it.isNotEmpty() }.distinct()
        backing.edit {
            if (cleaned.isEmpty()) remove("tv_gemini_cached_models")
            else putString("tv_gemini_cached_models", cleaned.joinToString(","))
        }
        _tvGeminiCachedModels.value = cleaned
    }

    @Synchronized
    fun setTvSubtitleHoldMs(holdMs: Long) {
        val clamped = holdMs.coerceIn(0L, 30_000L)
        backing.edit { putLong("tv_subtitle_hold_ms", clamped) }
        _tvSubtitleHoldMs.value = clamped
    }

    @Synchronized
    fun getTvSyncOffsetMs(scopeKey: String): Long {
        if (scopeKey.isBlank()) return 0L
        return backing.getLong("tv_sync_offset_ms:$scopeKey", 0L).coerceIn(-600_000L, 600_000L)
    }

    @Synchronized
    fun setTvSyncOffsetMs(scopeKey: String, offsetMs: Long) {
        if (scopeKey.isBlank()) return
        val clamped = offsetMs.coerceIn(-600_000L, 600_000L)
        backing.edit {
            if (clamped == 0L) remove("tv_sync_offset_ms:$scopeKey")
            else putLong("tv_sync_offset_ms:$scopeKey", clamped)
        }
    }

    @Synchronized
    fun getSubtitleOffsetMs(scopeKey: String): Long {
        if (scopeKey.isBlank()) return 0L
        return backing.getLong("watch_offset_ms:$scopeKey", 0L).coerceIn(-600_000L, 600_000L)
    }

    @Synchronized
    fun setSubtitleOffsetMs(scopeKey: String, offsetMs: Long) {
        if (scopeKey.isBlank()) return
        val clamped = offsetMs.coerceIn(-600_000L, 600_000L)
        backing.edit {
            if (clamped == 0L) remove("watch_offset_ms:$scopeKey")
            else putLong("watch_offset_ms:$scopeKey", clamped)
        }
    }

    @Synchronized
    fun getLastCastDevice(): SavedCastDevice? {
        val host = backing.getString("watch_cast_host", null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val port = backing.getInt("watch_cast_port", 8009).coerceIn(1, 65535)
        val name = backing.getString("watch_cast_name", null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: host
        return SavedCastDevice(host = host, port = port, name = name)
    }

    @Synchronized
    fun saveLastCastDevice(device: SavedCastDevice?) {
        backing.edit {
            if (device == null || device.host.isBlank()) {
                remove("watch_cast_host")
                remove("watch_cast_port")
                remove("watch_cast_name")
            } else {
                putString("watch_cast_host", device.host.trim())
                putInt("watch_cast_port", device.port.coerceIn(1, 65535))
                putString("watch_cast_name", device.name.trim().ifEmpty { device.host.trim() })
            }
        }
    }

    @Synchronized
    fun savePkceVerifier(verifier: String) {
        backing.edit { putString("pkce_code_verifier", verifier) }
    }

    @Synchronized
    fun consumePkceVerifier(): String? {
        val v = backing.getString("pkce_code_verifier", null)
        backing.edit { remove("pkce_code_verifier") }
        return v
    }

    @Synchronized
    fun clear() {
        backing.edit {
            remove("user_id")
            remove("email")
            remove("access_token")
            remove("refresh_token")
            remove("expires_at")
            remove("learning_language")
            remove("user_level")
            remove("pkce_code_verifier")
        }
        _session.value = null
    }

    companion object {
        const val DEFAULT_TV_IP = "192.168.1.211"
        const val DEFAULT_TV_HOLD_MS = 3_000L
        const val HOLD_UNTIL_NEXT_LINE_MS = 30_000L

        fun inMemory(initialSession: AuthSession? = null): SessionStore {
            val store = SessionStore(InMemorySessionBacking())
            if (initialSession != null) {
                store.saveSession(initialSession)
            }
            return store
        }
    }
}

