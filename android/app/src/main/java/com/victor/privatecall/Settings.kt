package com.victor.privatecall

import android.content.Context

/** Last server IP:port, remembered in SharedPreferences. Nothing else is stored. */
class SettingsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("private-call", Context.MODE_PRIVATE)

    fun lastServer(): String = prefs.getString(KEY_SERVER, "") ?: ""

    fun saveServer(server: String) {
        prefs.edit().putString(KEY_SERVER, server.trim()).apply()
    }

    private companion object { const val KEY_SERVER = "server" }
}
