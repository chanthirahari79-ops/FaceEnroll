package com.example.faceenroll

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Keystore-backed storage for server URL, pinned cert fingerprint and device credential. */
class Store(ctx: Context) {
    private val sp = EncryptedSharedPreferences.create(
        ctx, "secure",
        MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
    var baseUrl: String? get() = sp.getString("url", null); set(v) = sp.edit().putString("url", v).apply()
    var pin: String? get() = sp.getString("pin", null); set(v) = sp.edit().putString("pin", v).apply()
    var credential: String? get() = sp.getString("cred", null); set(v) = sp.edit().putString("cred", v).apply()
    fun clear() = sp.edit().clear().apply()
}
