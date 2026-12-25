package com.recapflow.mm.core

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class ApiKeyVault(context: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "recapflow_secure_keys_v2",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
    fun assemblyKey(): String = prefs.getString("assemblyai", "").orEmpty()
    fun geminiKey(): String = prefs.getString("gemini", "").orEmpty()
    fun saveAssemblyKey(value: String) { prefs.edit().putString("assemblyai", value.trim()).apply() }
    fun saveGeminiKey(value: String) { prefs.edit().putString("gemini", value.trim()).apply() }
}
