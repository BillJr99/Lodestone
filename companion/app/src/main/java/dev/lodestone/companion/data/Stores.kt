// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * The optional GitHub access token for updates from a private repository. Held encrypted (Android Keystore master
 * key). It is never logged, never shown after entry and never sent anywhere but api.github.com over HTTPS.
 */
interface TokenStore {
    val hasToken: Boolean
    fun get(): String?
    fun set(token: String)
    fun clear()
}

class EncryptedTokenStore(context: Context) : TokenStore {
    private val prefs: SharedPreferences = run {
        val key = MasterKey.Builder(context.applicationContext).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context.applicationContext, "secure_updates", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV, EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }
    override val hasToken: Boolean get() = prefs.contains(KEY)
    override fun get(): String? = prefs.getString(KEY, null)
    override fun set(token: String) { prefs.edit().putString(KEY, token.trim()).apply() }
    override fun clear() { prefs.edit().remove(KEY).apply() }
    private companion object { const val KEY = "github_token" }
}

/** An in-memory store for tests and screenshots. */
class MemoryTokenStore(private var token: String? = null) : TokenStore {
    override val hasToken get() = token != null
    override fun get() = token
    override fun set(token: String) { this.token = token.trim() }
    override fun clear() { token = null }
}

enum class ThemeChoice { System, Light, Dark }

/** Plain preferences (nothing secret). */
class AppPrefs(context: Context) : dev.lodestone.companion.update.UpdatePrefs {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var theme: ThemeChoice
        get() = runCatching { ThemeChoice.valueOf(p.getString("theme", "System")!!) }.getOrDefault(ThemeChoice.System)
        set(v) = p.edit().putString("theme", v.name).apply()
    var fastLink: Boolean
        get() = p.getBoolean("fastLink", false)
        set(v) = p.edit().putBoolean("fastLink", v).apply()
    var demo: Boolean
        get() = p.getBoolean("demo", false)
        set(v) = p.edit().putBoolean("demo", v).apply()
    override var dailyCheck: Boolean
        get() = p.getBoolean("dailyCheck", true)
        set(v) = p.edit().putBoolean("dailyCheck", v).apply()
    override var lastCheckAt: Long
        get() = p.getLong("lastCheckAt", 0L)
        set(v) = p.edit().putLong("lastCheckAt", v).apply()
    override var lastAttemptAt: Long
        get() = p.getLong("lastAttemptAt", 0L)
        set(v) = p.edit().putLong("lastAttemptAt", v).apply()
    override var skippedVersion: String?
        get() = p.getString("skippedVersion", null)
        set(v) = p.edit().putString("skippedVersion", v).apply()
}
