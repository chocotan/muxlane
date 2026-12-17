package com.muxlane.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import muxlane.session.Pairing
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PersistedSettings(
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val terminalThemeMode: TerminalThemeMode = TerminalThemeMode.MATCH_APP,
    val chatTextScale: Float = 1.0f,
    val terminalTextScale: Float = 1.0f,
    val browseMode: WorkspaceBrowseMode = WorkspaceBrowseMode.TREE,
    val emptyProjectsExpanded: Boolean = false,
    val notificationPromptDismissed: Boolean = false,
    val quickCommands: List<QuickCommandItem> = defaultQuickCommands(),
)

class PrefsStore(context: Context) {
    private val prefs = context.getSharedPreferences("muxlane", Context.MODE_PRIVATE)

    fun loadAll(): List<Pairing> {
        val stored = prefs.getString(PAIRINGS, null)
        if (stored == null) return migrateLegacy()
        return runCatching {
            val array = JSONArray(stored)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    val token = runCatching { decrypt(item.getString("token")) }.getOrNull() ?: continue
                    add(
                        Pairing(
                            relayUrl = item.getString("relay_url"),
                            hostId = item.getString("host_id"),
                            token = token,
                            machineName = item.optString("machine_name", item.getString("host_id")),
                            lanUrl = item.optString("lan_url").takeIf { it.isNotBlank() },
                        ),
                    )
                }
            }
        }.getOrElse { emptyList() }
    }

    fun save(pairing: Pairing) {
        writeAll(loadAll().filterNot { it.hostId == pairing.hostId } + pairing)
    }

    fun remove(hostId: String) {
        writeAll(loadAll().filterNot { it.hostId == hostId })
        if (activeHostId() == hostId) setActiveHost(null)
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    fun activeHostId(): String? = prefs.getString(ACTIVE_HOST, null)

    fun setActiveHost(hostId: String?) {
        prefs.edit().apply {
            if (hostId == null) remove(ACTIVE_HOST) else putString(ACTIVE_HOST, hostId)
        }.apply()
    }

    fun loadSettings(): PersistedSettings {
        val customCmds = prefs.getString(QUICK_COMMANDS, null)?.let(::decodeQuickCommands)
        return PersistedSettings(
            themeMode = AppThemeMode.fromKey(prefs.getString(THEME_MODE, null)),
            terminalThemeMode = TerminalThemeMode.fromKey(prefs.getString(TERMINAL_THEME_MODE, null)),
            chatTextScale = prefs.getFloat(CHAT_TEXT_SCALE, 1.0f).coerceIn(0.85f, 1.4f),
            terminalTextScale = prefs.getFloat(TERMINAL_TEXT_SCALE, 1.0f).coerceIn(0.7f, 1.65f),
            browseMode = WorkspaceBrowseMode.fromKey(prefs.getString(BROWSE_MODE, null)),
            emptyProjectsExpanded = prefs.getBoolean(EMPTY_PROJECTS_EXPANDED, false),
            notificationPromptDismissed = prefs.getBoolean(NOTIFICATION_PROMPT_DISMISSED, false),
            quickCommands = customCmds ?: defaultQuickCommands(),
        )
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.edit().putString(THEME_MODE, mode.storageKey).apply()
    }

    fun setTerminalThemeMode(mode: TerminalThemeMode) {
        prefs.edit().putString(TERMINAL_THEME_MODE, mode.storageKey).apply()
    }

    fun setChatTextScale(scale: Float) {
        prefs.edit().putFloat(CHAT_TEXT_SCALE, scale.coerceIn(0.85f, 1.4f)).apply()
    }

    fun setTerminalTextScale(scale: Float) {
        prefs.edit().putFloat(TERMINAL_TEXT_SCALE, scale.coerceIn(0.7f, 1.65f)).apply()
    }

    fun setBrowseMode(mode: WorkspaceBrowseMode) {
        prefs.edit().putString(BROWSE_MODE, mode.storageKey).apply()
    }

    fun setEmptyProjectsExpanded(expanded: Boolean) {
        prefs.edit().putBoolean(EMPTY_PROJECTS_EXPANDED, expanded).apply()
    }

    fun setNotificationPromptDismissed(dismissed: Boolean) {
        prefs.edit().putBoolean(NOTIFICATION_PROMPT_DISMISSED, dismissed).apply()
    }

    fun saveQuickCommands(items: List<QuickCommandItem>) {
        prefs.edit().putString(QUICK_COMMANDS, encodeQuickCommands(items)).apply()
    }

    fun resetQuickCommands() {
        prefs.edit().remove(QUICK_COMMANDS).apply()
    }

    private fun writeAll(pairings: List<Pairing>) {
        val array = JSONArray()
        pairings.forEach { pairing ->
            array.put(
                JSONObject()
                    .put("relay_url", pairing.relayUrl)
                    .put("host_id", pairing.hostId)
                    .put("machine_name", pairing.machineName)
                    .put("lan_url", pairing.lanUrl ?: "")
                    .put("token", encrypt(pairing.token)),
            )
        }
        prefs.edit()
            .putString(PAIRINGS, array.toString())
            .remove("relay_url")
            .remove("host_id")
            .remove("machine_name")
            .remove("token")
            .remove("token_enc")
            .apply()
    }

    private fun migrateLegacy(): List<Pairing> {
        val relayUrl = prefs.getString("relay_url", null) ?: return emptyList()
        val hostId = prefs.getString("host_id", null) ?: return emptyList()
        val encrypted = prefs.getString("token_enc", null)
        val token = when {
            encrypted != null -> runCatching { decrypt(encrypted) }.getOrNull()
            else -> prefs.getString("token", null)
        } ?: return emptyList()
        val pairing = Pairing(
            relayUrl = relayUrl,
            hostId = hostId,
            token = token,
            machineName = prefs.getString("machine_name", hostId) ?: hostId,
        )
        writeAll(listOf(pairing))
        setActiveHost(hostId)
        return listOf(pairing)
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val body = Base64.encodeToString(cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
        return "$iv.$body"
    }

    private fun decrypt(value: String): String {
        val parts = value.split('.', limit = 2)
        require(parts.size == 2) { "invalid encrypted token" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)),
        )
        return cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)).toString(Charsets.UTF_8)
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val PAIRINGS = "pairings_v2"
        const val ACTIVE_HOST = "active_host_id"
        const val THEME_MODE = "ui_theme_mode"
        const val TERMINAL_THEME_MODE = "ui_terminal_theme_mode"
        const val CHAT_TEXT_SCALE = "ui_chat_text_scale"
        const val TERMINAL_TEXT_SCALE = "ui_terminal_text_scale"
        const val BROWSE_MODE = "ui_browse_mode"
        const val EMPTY_PROJECTS_EXPANDED = "ui_empty_projects_expanded"
        const val NOTIFICATION_PROMPT_DISMISSED = "ui_notification_prompt_dismissed"
        const val QUICK_COMMANDS = "ui_quick_commands_v1"
        const val KEY_ALIAS = "muxlane-pairing-token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

internal fun encodeQuickCommands(items: List<QuickCommandItem>): String {
    val array = JSONArray()
    items.forEach { item ->
        array.put(
            JSONObject()
                .put("id", item.id)
                .put("label", item.label)
                .put("command", item.command)
                .put("for_chat", item.forChat)
                .put("for_terminal", item.forTerminal),
        )
    }
    return array.toString()
}

internal fun decodeQuickCommands(raw: String): List<QuickCommandItem>? = runCatching {
    val array = JSONArray(raw)
    buildList {
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
            val label = obj.optString("label").takeIf { it.isNotBlank() } ?: continue
            val command = obj.optString("command").takeIf { it.isNotBlank() } ?: continue
            add(
                QuickCommandItem(
                    id = id,
                    label = label,
                    command = command,
                    forChat = obj.optBoolean("for_chat", false),
                    forTerminal = obj.optBoolean("for_terminal", false),
                ),
            )
        }
    }
}.getOrNull()
