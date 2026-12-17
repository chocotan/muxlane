package com.muxlane.android

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

class MainActivity : ComponentActivity() {
    private val model by viewModels<MuxlaneViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        if (savedInstanceState == null) handlePairLink(intent)
        handleNotification(intent)
        setContent {
            val state by model.state.collectAsState()
            val isDark = resolveDarkTheme(state.themeMode)
            SideEffect {
                val barStyle = if (isDark) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }
            MuxlaneTheme(
                themeMode = state.themeMode,
                terminalThemeMode = state.terminalThemeMode,
            ) {
                MuxlaneRoot(model)
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePairLink(intent)
        handleNotification(intent)
    }

    private fun handlePairLink(intent: android.content.Intent?) {
        val (relay, hostId) = parsePairLink(intent?.dataString ?: return) ?: return
        model.beginAddMachine(
            relayUrl = relay,
            hostId = hostId,
        )
    }

    private fun handleNotification(intent: android.content.Intent?) {
        val host = intent?.getStringExtra(RelayService.EXTRA_HOST)
        val agent = intent?.getStringExtra(RelayService.EXTRA_AGENT)
        if (!host.isNullOrBlank() && !agent.isNullOrBlank()) model.openNotification(host, agent)
    }
}
