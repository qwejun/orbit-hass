package com.orbit.hass.settings

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.orbit.hass.data.EntityBindings
import com.orbit.hass.data.StandbyTimer
import com.orbit.hass.data.DialPage
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AppSettings(
    val baseUrl: String = "",
    val token: String = "",
    val bindings: EntityBindings = EntityBindings(),
    val insecureTls: Boolean = false,
    // 账号密码登录时：token 是短期 access_token，用 refreshToken 自动续期；长期令牌登录时这两项为空
    val refreshToken: String = "",
    val tokenExpiresAt: Long = 0L,
    val authUser: String = ""
)

class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("orbit_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun load(): AppSettings = AppSettings(
        baseUrl = prefs.getString(KEY_BASE_URL, "") ?: "",
        token = decrypt(prefs.getString(KEY_TOKEN, "") ?: ""),
        bindings = parseBindings(prefs.getString(KEY_BINDINGS, null)),
        insecureTls = prefs.getBoolean(KEY_INSECURE_TLS, false),
        refreshToken = decrypt(prefs.getString(KEY_REFRESH_TOKEN, "") ?: ""),
        tokenExpiresAt = prefs.getLong(KEY_TOKEN_EXPIRES, 0L),
        authUser = prefs.getString(KEY_AUTH_USER, "") ?: ""
    )

    fun save(settings: AppSettings) {
        prefs.edit()
            .putString(KEY_BASE_URL, settings.baseUrl)
            .putString(KEY_TOKEN, encrypt(settings.token))
            .putString(KEY_BINDINGS, gson.toJson(settings.bindings))
            .putBoolean(KEY_INSECURE_TLS, settings.insecureTls)
            .putString(KEY_REFRESH_TOKEN, encrypt(settings.refreshToken))
            .putLong(KEY_TOKEN_EXPIRES, settings.tokenExpiresAt)
            .putString(KEY_AUTH_USER, settings.authUser)
            .apply()
    }

    fun saveBindings(bindings: EntityBindings) {
        prefs.edit().putString(KEY_BINDINGS, gson.toJson(bindings)).apply()
    }

    /** 发现拓竹打印机后自动补入「打印机」页只做一次，之后尊重用户在网页上的增删。 */
    fun printerPageSeeded(): Boolean = prefs.getBoolean(KEY_PRINTER_SEEDED, false)

    fun markPrinterPageSeeded() {
        prefs.edit().putBoolean(KEY_PRINTER_SEEDED, true).apply()
    }

    /** 发现扫地机实体后自动补入「扫地机」页只做一次。 */
    fun vacuumPageSeeded(): Boolean = prefs.getBoolean(KEY_VACUUM_SEEDED, false)

    fun markVacuumPageSeeded() {
        prefs.edit().putBoolean(KEY_VACUUM_SEEDED, true).apply()
    }

    private fun parseBindings(raw: String?): EntityBindings {
        if (raw.isNullOrBlank()) return EntityBindings()
        return try {
            val o = JsonParser.parseString(raw).asJsonObject
            fun str(k: String, d: String = ""): String? {
                val v = o.get(k) ?: return null
                return if (v.isJsonPrimitive) v.asString else d
            }
            fun list(k: String, fallback: List<String?>): List<String?> {
                val v = o.get(k) ?: return fallback
                if (!v.isJsonArray) return fallback
                return v.asJsonArray.map { if (it.isJsonPrimitive) it.asString else null }
            }
            fun padded(k: String, n: Int): List<String?> {
                val entries = list(k, List(n) { null })
                return if (entries.size >= n) entries else entries + List(n - entries.size) { null }
            }
            EntityBindings(
                pages = DialPage.read(o.get("pages")) ?: DialPage.defaults(),
                standbySeconds = StandbyTimer.decode(o.get("standbySeconds")),
                standbyWeather = o.get("standbyWeather")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: true,
                standbyIndoor = o.get("standbyIndoor")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: true,
                weatherEntity = str("weatherEntity")?.takeIf { it.contains('.') },
                weatherBackupEntity = str("weatherBackupEntity")?.takeIf { it.contains('.') },
                roomName = str("roomName") ?: "客厅",
                home = EntityBindings.readHome(o.get("home")),
                aliases = EntityBindings.readAliases(o.get("aliases")),
                favorites = list("favorites", emptyList()).filterNotNull().distinct(),
                lights = padded("lights", 4),
                climate = null,
                climates = padded("climates", 4).toMutableList().apply {
                    val legacy = str("climate")
                    if (!legacy.isNullOrBlank() && legacy !in this && legacy !in padded("blankets", 2)) {
                        val free = indexOf(null)
                        if (free >= 0) this[free] = legacy else add(legacy)
                    }
                },
                blankets = padded("blankets", 2),
                cover = str("cover"),
                mediaPlayer = str("mediaPlayer"),
                scenes = padded("scenes", 3),
                tempSensor = str("tempSensor"),
                humiditySensor = str("humiditySensor"),
                pm25Sensor = str("pm25Sensor"),
                co2Sensor = str("co2Sensor"),
                luxSensor = str("luxSensor")
            )
        } catch (e: Exception) {
            EntityBindings()
        }
    }

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val key = getOrCreateKey()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key)
                val iv = cipher.iv
                val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
                val out = ByteArray(iv.size + ct.size)
                System.arraycopy(iv, 0, out, 0, iv.size)
                System.arraycopy(ct, 0, out, iv.size, ct.size)
                return "v1:" + Base64.encodeToString(out, Base64.NO_WRAP)
            } catch (e: Exception) {
                // Keystore unavailable (some ROMs) -> fall back to private prefs obfuscation.
            }
        }
        return "b64:" + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        try {
            if (stored.startsWith("v1:")) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return ""
                val raw = Base64.decode(stored.removePrefix("v1:"), Base64.NO_WRAP)
                val iv = raw.copyOfRange(0, 12)
                val ct = raw.copyOfRange(12, raw.size)
                val key = getOrCreateKey()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                return String(cipher.doFinal(ct), Charsets.UTF_8)
            }
            if (stored.startsWith("b64:")) {
                return String(Base64.decode(stored.removePrefix("b64:"), Base64.NO_WRAP), Charsets.UTF_8)
            }
            return stored
        } catch (e: Exception) {
            return ""
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_TOKEN = "token_enc"
        private const val KEY_BINDINGS = "bindings"
        private const val KEY_INSECURE_TLS = "insecure_tls"
        private const val KEY_REFRESH_TOKEN = "refresh_token_enc"
        private const val KEY_TOKEN_EXPIRES = "token_expires_at"
        private const val KEY_AUTH_USER = "auth_user"
        private const val KEY_ALIAS = "orbit_token_key"
        private const val KEY_PRINTER_SEEDED = "printer_page_seeded"
        private const val KEY_VACUUM_SEEDED = "vacuum_page_seeded"
    }
}
