package com.pp.jiocall.data

import android.content.Context
import com.pp.jiocall.sip.CallRecorder
import com.pp.jiocall.update.UpdateInfo
import org.json.JSONArray
import org.json.JSONObject

/** Accounts, settings and the call log, kept in the app's private preferences. */
class Store(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("jiocall", Context.MODE_PRIVATE)
    private val lock = Any()

    fun loadSettings(): AppSettings = synchronized(lock) {
        val raw = prefs.getString(KEY_SETTINGS, null) ?: return AppSettings()
        runCatching { AppSettings.fromJson(JSONObject(raw)) }.getOrElse { AppSettings() }
    }

    fun saveSettings(settings: AppSettings) = synchronized(lock) {
        prefs.edit().putString(KEY_SETTINGS, settings.toJson().toString()).apply()
    }

    fun loadAccounts(): List<Account> = synchronized(lock) {
        val raw = prefs.getString(KEY_ACCOUNTS, null) ?: return emptyList()
        runCatching { Account.fromArray(JSONArray(raw)) }.getOrElse { emptyList() }
    }

    fun saveAccounts(accounts: List<Account>) = synchronized(lock) {
        val array = JSONArray()
        accounts.forEach { array.put(it.toJson()) }
        prefs.edit().putString(KEY_ACCOUNTS, array.toString()).apply()
    }

    /** Puts the account in place: by id if it has one and exists, else new. */
    fun upsert(accounts: List<Account>, account: Account): List<Account> {
        if (accounts.any { it.id == account.id && account.id != 0L }) {
            return accounts.map { if (it.id == account.id) account else it }
        }
        val id = (accounts.maxOfOrNull { it.id } ?: 0L) + 1L
        return accounts + account.copy(id = id)
    }

    fun loadCalls(): List<CallLogEntry> = synchronized(lock) {
        val raw = prefs.getString(KEY_CALLS, null) ?: return emptyList()
        runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                (array.opt(index) as? JSONObject)?.let { runCatching { CallLogEntry.fromJson(it) }.getOrNull() }
            }
        }.getOrElse { emptyList() }
    }

    fun addCall(entry: CallLogEntry): List<CallLogEntry> = synchronized(lock) {
        val calls = (listOf(entry) + loadCalls()).take(MAX_CALLS)
        val array = JSONArray()
        calls.forEach { array.put(it.toJson()) }
        prefs.edit().putString(KEY_CALLS, array.toString()).apply()
        calls
    }

    /** Removes one call log entry and its recording file if no other entry uses it. */
    fun deleteCall(id: String): List<CallLogEntry> {
        val next: List<CallLogEntry>
        val path: String?
        synchronized(lock) {
            val current = loadCalls()
            val removed = current.firstOrNull { it.id == id }
            next = current.filterNot { it.id == id }
            val array = JSONArray()
            next.forEach { array.put(it.toJson()) }
            prefs.edit().putString(KEY_CALLS, array.toString()).apply()
            path = removed?.recordingPath
        }
        // File I/O stays outside the store lock so other reads are not blocked.
        if (path != null && next.none { it.recordingPath == path }) {
            CallRecorder.deleteRecordingFile(appContext, path)
        }
        return next
    }

    /** Marks every unread missed call as seen. Set [sync] when persisting from a BroadcastReceiver. */
    fun markMissedSeen(sync: Boolean = false): List<CallLogEntry> = synchronized(lock) {
        val current = loadCalls()
        if (current.none { it.unread }) return current
        val next = current.map { if (it.unread) it.copy(unread = false) else it }
        val array = JSONArray()
        next.forEach { array.put(it.toJson()) }
        val editor = prefs.edit().putString(KEY_CALLS, array.toString())
        if (sync) editor.commit() else editor.apply()
        next
    }

    fun isFullScreenPromptDismissed(): Boolean = synchronized(lock) {
        prefs.getBoolean(KEY_FULL_SCREEN_ASK_DISMISSED, false)
    }

    fun setFullScreenPromptDismissed(dismissed: Boolean = true) = synchronized(lock) {
        prefs.edit().putBoolean(KEY_FULL_SCREEN_ASK_DISMISSED, dismissed).apply()
    }

    fun isStoragePromptDismissed(): Boolean = synchronized(lock) {
        prefs.getBoolean(KEY_STORAGE_ASK_DISMISSED, false)
    }

    fun setStoragePromptDismissed(dismissed: Boolean = true) = synchronized(lock) {
        prefs.edit().putBoolean(KEY_STORAGE_ASK_DISMISSED, dismissed).apply()
    }

    fun isBatteryPromptDismissed(): Boolean = synchronized(lock) {
        prefs.getBoolean(KEY_BATTERY_ASK_DISMISSED, false)
    }

    fun setBatteryPromptDismissed(dismissed: Boolean = true) = synchronized(lock) {
        prefs.edit().putBoolean(KEY_BATTERY_ASK_DISMISSED, dismissed).apply()
    }

    fun clearCalls() {
        val paths = synchronized(lock) {
            val saved = loadCalls().mapNotNull { it.recordingPath }.distinct()
            prefs.edit().remove(KEY_CALLS).apply()
            saved
        }
        paths.forEach { path ->
            CallRecorder.deleteRecordingFile(appContext, path)
        }
    }

    fun loadContacts(): List<ContactItem> = synchronized(lock) {
        val raw = prefs.getString(KEY_CONTACTS, null) ?: return emptyList()
        runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                (array.opt(index) as? JSONObject)?.let { runCatching { ContactItem.fromJson(it) }.getOrNull() }
            }
        }.getOrElse { emptyList() }
    }

    fun saveContacts(contacts: List<ContactItem>) = synchronized(lock) {
        val array = JSONArray()
        contacts.forEach { array.put(it.toJson()) }
        prefs.edit().putString(KEY_CONTACTS, array.toString()).apply()
    }

    fun clearContacts() = synchronized(lock) {
        prefs.edit().remove(KEY_CONTACTS).apply()
    }

    // ------------------------------------------------------------ app updates

    fun updateLastCheckAt(): Long = synchronized(lock) {
        prefs.getLong(KEY_UPDATE_LAST_CHECK_AT, 0L)
    }

    fun setUpdateLastCheckAt(value: Long) = synchronized(lock) {
        prefs.edit().putLong(KEY_UPDATE_LAST_CHECK_AT, value).apply()
    }

    fun notifiedUpdateVersion(): String? = synchronized(lock) {
        prefs.getString(KEY_UPDATE_NOTIFIED_VERSION, null)
    }

    fun setNotifiedUpdateVersion(version: String?) = synchronized(lock) {
        val editor = prefs.edit()
        if (version.isNullOrBlank()) {
            editor.remove(KEY_UPDATE_NOTIFIED_VERSION)
        } else {
            editor.putString(KEY_UPDATE_NOTIFIED_VERSION, version)
        }
        editor.apply()
    }

    fun savePendingUpdate(info: UpdateInfo) = synchronized(lock) {
        val json = JSONObject()
            .put("versionName", info.versionName)
            .put("title", info.title)
            .put("releaseNotes", info.releaseNotes)
            .put("apkUrl", info.apkUrl)
            .put("apkSize", info.apkSize)
            .put("apkSha256", info.apkSha256 ?: JSONObject.NULL)
        prefs.edit().putString(KEY_UPDATE_PENDING, json.toString()).apply()
    }

    fun loadPendingUpdate(): UpdateInfo? = synchronized(lock) {
        val raw = prefs.getString(KEY_UPDATE_PENDING, null) ?: return null
        runCatching {
            val json = JSONObject(raw)
            UpdateInfo(
                versionName = json.getString("versionName"),
                title = json.optString("title", ""),
                releaseNotes = json.optString("releaseNotes", ""),
                apkUrl = json.getString("apkUrl"),
                apkSize = json.optLong("apkSize", 0L),
                apkSha256 = if (json.has("apkSha256") && !json.isNull("apkSha256")) {
                    json.optString("apkSha256").takeIf { it.isNotBlank() }
                } else {
                    null
                },
            )
        }.getOrNull()
    }

    fun clearPendingUpdate() = synchronized(lock) {
        prefs.edit().remove(KEY_UPDATE_PENDING).apply()
    }

    private companion object {
        const val KEY_ACCOUNTS = "accounts"
        const val KEY_SETTINGS = "settings"
        const val KEY_CALLS = "calls"
        const val KEY_CONTACTS = "contacts"
        const val KEY_FULL_SCREEN_ASK_DISMISSED = "full_screen_ask_dismissed"
        const val KEY_STORAGE_ASK_DISMISSED = "storage_ask_dismissed"
        const val KEY_BATTERY_ASK_DISMISSED = "battery_ask_dismissed"
        const val KEY_UPDATE_LAST_CHECK_AT = "update_last_check_at"
        const val KEY_UPDATE_NOTIFIED_VERSION = "update_notified_version"
        const val KEY_UPDATE_PENDING = "update_pending"
        const val MAX_CALLS = 200
    }
}
