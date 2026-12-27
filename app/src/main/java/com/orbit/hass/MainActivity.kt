package com.orbit.hass

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.orbit.hass.data.HassRepository
import com.orbit.hass.ui.DialPagerView
import com.orbit.hass.ui.SettingsOverlay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity(), DialPagerView.Listener {

    private lateinit var repo: HassRepository
    private lateinit var dial: DialPagerView
    private lateinit var overlay: SettingsOverlay
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (::dial.isInitialized) dial.invalidate()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = (application as OrbitApp).repo

        dial = DialPagerView(this).apply {
            attach(repo, this@MainActivity)
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF070A0E.toInt())
        }
        root.addView(dial, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = SettingsOverlay(this, repo)
        root.addView(overlay.root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        setupFullScreen()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.states.collect { dial.invalidate() } }
                launch { repo.connection.collect { dial.invalidate() } }
                launch { repo.bindings.collect { dial.invalidate() } }
                launch {
                    repo.events.collect {
                        Toast.makeText(this@MainActivity, it, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        if (!repo.isConfigured) {
            handler.postDelayed({ if (!isFinishing) overlay.show() }, 500)
        }
    }

    private fun setupFullScreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        if (::overlay.isInitialized) overlay.onHostResume()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::overlay.isInitialized) overlay.release()
        super.onDestroy()
    }

    override fun onOpenSettings() {
        overlay.show()
    }

    override fun onToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::overlay.isInitialized && overlay.isShowing) {
            overlay.hide()
        } else if (::dial.isInitialized && dial.handleBack()) {
            // handled by dial
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }
}
