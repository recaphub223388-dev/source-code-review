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
    fun maleVoice(): String = prefs.getString("male_voice", "Puck").orEmpty()
    fun femaleVoice(): String = prefs.getString("female_voice", "Kore").orEmpty()
    fun saveVoices(male: String, female: String) { prefs.edit().putString("male_voice",male).putString("female_voice",female).apply() }
    fun ttsProvider(): String = prefs.getString("tts_provider","GEMINI").orEmpty()
    fun edgeServerUrl(): String = prefs.getString("edge_tts_url","https://recapflow-edge-tts.onrender.com").orEmpty()
    fun saveTtsConfig(provider:String,url:String){prefs.edit().putString("tts_provider",provider).putString("edge_tts_url",url.trim()).apply()}
    fun backgroundVolume():Float=prefs.getFloat("background_volume",0.15f).coerceIn(0f,1f)
    fun saveBackgroundVolume(value:Float){prefs.edit().putFloat("background_volume",value.coerceIn(0f,1f)).apply()}
}
