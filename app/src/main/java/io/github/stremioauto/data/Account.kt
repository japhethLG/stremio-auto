package io.github.stremioauto.data

import android.content.Context
import android.content.SharedPreferences

class Account(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE))

    val authKey: String?
        get() = prefs.getString(KEY_AUTH_KEY, null)?.takeIf { it.isNotBlank() }

    val email: String?
        get() = prefs.getString(KEY_EMAIL, null)?.takeIf { it.isNotBlank() }

    val isSignedIn: Boolean
        get() = authKey != null

    fun save(authKey: String, email: String) {
        prefs.edit()
            .putString(KEY_AUTH_KEY, authKey)
            .putString(KEY_EMAIL, email)
            .apply()
    }

    fun clear() {
        prefs.edit()
            .remove(KEY_AUTH_KEY)
            .remove(KEY_EMAIL)
            .apply()
    }

    companion object {
        private const val KEY_AUTH_KEY = "account_auth_key"
        private const val KEY_EMAIL = "account_email"
    }
}
