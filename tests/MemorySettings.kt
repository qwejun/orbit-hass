package com.orbit.hass.settings

import android.content.Context
import com.orbit.hass.data.EntityBindings

data class AppSettings(
    val baseUrl: String = "",
    val token: String = "",
    val bindings: EntityBindings = EntityBindings(),
    val insecureTls: Boolean = false,
    val refreshToken: String = "",
    val tokenExpiresAt: Long = 0L,
    val authUser: String = ""
)
class SettingsStore(@Suppress("UNUSED_PARAMETER") context: Context) {
    private var value = AppSettings()
    fun save(s: AppSettings) { value = s }
    fun saveBindings(b: EntityBindings) { value = value.copy(bindings = b) }
    fun load() = value
    var printerSeeded = false
    fun printerPageSeeded() = printerSeeded
    fun markPrinterPageSeeded() { printerSeeded = true }
    var vacuumSeeded = false
    fun vacuumPageSeeded() = vacuumSeeded
    fun markVacuumPageSeeded() { vacuumSeeded = true }
}
