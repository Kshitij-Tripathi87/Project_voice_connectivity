package vanessa.app.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import vanessa.app.data.crypto.AndroidKeystoreFieldCipher
import vanessa.app.transport.SeqStore
import java.util.UUID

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
class VanessaPrefs(context: Context) : SeqStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    private val tokenCipher by lazy { AndroidKeystoreFieldCipher("vanessa_token_key") }

    /** This phone's stable device identity (generated once, persisted). */
    val phoneDeviceId: String
        get() {
            prefs.getString(KEY_PHONE_ID, null)?.let { return it }
            val generated = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_PHONE_ID, generated).apply()
            return generated
        }

    var pcHost: String
        get() = prefs.getString(KEY_PC_HOST, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PC_HOST, value).apply()

    var pcPort: Int
        get() = prefs.getInt(KEY_PC_PORT, 9847)
        set(value) = prefs.edit().putInt(KEY_PC_PORT, value).apply()

    var pcFingerprint: String
        get() = prefs.getString(KEY_PC_FP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PC_FP, value).apply()

    /** The PC's own device id (from its grants config), used as plan target. */
    var pcDeviceId: String
        get() = prefs.getString(KEY_PC_DEVICE_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PC_DEVICE_ID, value).apply()

    /** Pairing token, encrypted at rest with a Keystore-backed AES key. */
    var pcTokenHex: String?
        get() {
            val enc = prefs.getString(KEY_PC_TOKEN_ENC, null) ?: return null
            return try {
                tokenCipher.decrypt(enc)
            } catch (e: Exception) {
                null
            }
        }
        set(value) {
            val editor = prefs.edit()
            if (value == null) {
                editor.remove(KEY_PC_TOKEN_ENC)
            } else {
                editor.putString(KEY_PC_TOKEN_ENC, tokenCipher.encrypt(value))
            }
            editor.apply()
        }

    override fun nextSeq(): Long {
        val next = prefs.getLong(KEY_FRAME_SEQ, 0L) + 1L
        prefs.edit().putLong(KEY_FRAME_SEQ, next).apply()
        return next
    }

    override fun resetSeq() {
        prefs.edit().putLong(KEY_FRAME_SEQ, 0L).apply()
    }

    fun clearPairing() {
        pcTokenHex = null
        pcHost = ""
        pcFingerprint = ""
        pcDeviceId = ""
        prefs.edit().putString(KEY_DEVICE_ID, null).putString(KEY_DEVICE_NAME, null)
            .putString(KEY_PAIRING_CODE, null).apply()
        resetSeq()
    }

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
        const val KEY_PHONE_ID = "phone_device_id"
        const val KEY_PC_HOST = "pc_host"
        const val KEY_PC_PORT = "pc_port"
        const val KEY_PC_FP = "pc_fingerprint"
        const val KEY_PC_DEVICE_ID = "pc_device_id"
        const val KEY_PC_TOKEN_ENC = "pc_token_enc"
        const val KEY_FRAME_SEQ = "frame_seq"
    }
}
