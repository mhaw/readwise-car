package io.github.mhaw.readwisecar.data

import android.content.Context
import java.util.Locale

class TokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("readwise_prefs", Context.MODE_PRIVATE)

    var apiToken: String
        get() = prefs.getString("api_token", "") ?: ""
        set(value) = prefs.edit().putString("api_token", value.trim()).apply()

    var playbackSpeed: Float
        get() = prefs.getFloat("playback_speed", 1f)
        set(value) = prefs.edit().putFloat("playback_speed", value).apply()

    var ttsEngine: String
        get() = prefs.getString("tts_engine", "android") ?: "android"
        set(value) = prefs.edit().putString("tts_engine", value).apply()

    var kokoroSpeakerId: Int
        get() = prefs.getInt("kokoro_speaker_id", 1).coerceIn(0, 10)
        set(value) = prefs.edit().putInt("kokoro_speaker_id", value.coerceIn(0, 10)).apply()

    var ttsBaseRate: Float
        get() = prefs.getFloat("tts_base_rate", 0.95f)
        set(value) = prefs.edit().putFloat("tts_base_rate", value.coerceIn(0.70f, 1.25f)).apply()

    var voicePitch: Float
        get() = prefs.getFloat("voice_pitch", 0.95f)
        set(value) = prefs.edit().putFloat("voice_pitch", value.coerceIn(0.75f, 1.20f)).apply()

    var voiceName: String
        get() = prefs.getString("voice_name", "") ?: ""
        set(value) = prefs.edit().putString("voice_name", value.trim()).apply()

    var autoAdvance: Boolean
        get() = prefs.getBoolean("auto_advance", true)
        set(value) = prefs.edit().putBoolean("auto_advance", value).apply()

    var autoSyncEnabled: Boolean
        get() = prefs.getBoolean("auto_sync_enabled", true)
        set(value) = prefs.edit().putBoolean("auto_sync_enabled", value).apply()

    var lastSyncedAtMs: Long
        get() = prefs.getLong("last_synced_at_ms", 0L)
        set(value) = prefs.edit().putLong("last_synced_at_ms", value).apply()

    var lastPlayedArticleId: String
        get() = prefs.getString("last_played_article_id", "") ?: ""
        set(value) = prefs.edit().putString("last_played_article_id", value.trim()).apply()

    fun voiceCacheKey(): String {
        val raw = String.format(
            Locale.US,
            "v4_%s_%d_%s_%.2f_%.2f",
            ttsEngine,
            kokoroSpeakerId,
            voiceName.ifBlank { "auto" },
            ttsBaseRate,
            voicePitch
        )
        return raw.hashCode().toUInt().toString(16)
    }
}
