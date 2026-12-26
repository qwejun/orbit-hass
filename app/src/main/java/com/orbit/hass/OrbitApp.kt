package com.orbit.hass

import android.app.Application
import com.orbit.hass.data.HassRepository

class OrbitApp : Application() {
    lateinit var repo: HassRepository
        private set

    override fun onCreate() {
        super.onCreate()
        repo = HassRepository(this)
        repo.start()
    }
}
