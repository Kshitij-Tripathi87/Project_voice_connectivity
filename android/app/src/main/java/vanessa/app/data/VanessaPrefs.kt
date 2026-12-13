package vanessa.app.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** One durable history summary shown on the History screen. */
data class HistoryEntry(
    val taskId: String,
    val state: String,
    val pattern: String,
    val deviceName: String,
    val updatedAt: String,
    val lastError: String?,
)

/**
 * Day-1 pilot persistence (settings + history summaries).
 *
 * This is deliberately small: full task/event durability moves to an
 * encrypted Room database with Android Keystore-protected keys on Day 2.
 * No credentials, approvals, or file contents are stored here.
 */
class VanessaPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    var pairedDeviceId: String?
        get() = prefs.getString(KEY_DEVICE_ID, null)
        set(value) = prefs.edit().putString(KEY_DEVICE_ID, value).apply()

    var pairedDeviceName: String?
        get() = prefs.getString(KEY_DEVICE_NAME, null)
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value).apply()

    var pairingCode: String?
        get() = prefs.getString(KEY_PAIRING_CODE, null)
        set(value) = prefs.edit().putString(KEY_PAIRING_CODE, value).apply()

    var readRoot: String
        get() = prefs.getString(KEY_READ_ROOT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_READ_ROOT, value).apply()

    var writeRoot: String
        get() = prefs.getString(KEY_WRITE_ROOT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_WRITE_ROOT, value).apply()

    var voiceLocale: String
        get() = prefs.getString(KEY_VOICE_LOCALE, "en-IN") ?: "en-IN"
        set(value) = prefs.edit().putString(KEY_VOICE_LOCALE, value).apply()

    var ttsEnabled: Boolean
        get() = prefs.getBoolean(KEY_TTS, true)
        set(value) = prefs.edit().putBoolean(KEY_TTS, value).apply()

    fun loadHistory(): List<HistoryEntry> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        val array = JSONArray(raw)
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            HistoryEntry(
                taskId = item.optString("taskId"),
                state = item.optString("state"),
                pattern = item.optString("pattern"),
                deviceName = item.optString("deviceName"),
                updatedAt = item.optString("updatedAt"),
                lastError = item.optString("lastError").takeIf { it.isNotEmpty() },
            )
        }
    }

    fun saveHistory(entries: List<HistoryEntry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("taskId", entry.taskId)
                    .put("state", entry.state)
                    .put("pattern", entry.pattern)
                    .put("deviceName", entry.deviceName)
                    .put("updatedAt", entry.updatedAt)
                    .put("lastError", entry.lastError ?: ""),
            )
        }
        prefs.edit().putString(KEY_HISTORY, array.toString()).apply()
    }

    private companion object {
        const val FILE_NAME = "vanessa_pilot"
        const val KEY_DEVICE_ID = "paired_device_id"
        const val KEY_DEVICE_NAME = "paired_device_name"
        const val KEY_PAIRING_CODE = "pairing_code"
        const val KEY_READ_ROOT = "read_root"
        const val KEY_WRITE_ROOT = "write_root"
        const val KEY_VOICE_LOCALE = "voice_locale"
        const val KEY_TTS = "tts_enabled"
        const val KEY_HISTORY = "history"
    }
}
