package com.smartlife.relay

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.smartlife.relay.ui.AppRoot
import com.smartlife.relay.ui.theme.SmartLifeTheme

class MainActivity : ComponentActivity() {
    private val container by lazy { (application as SmartLifeApp).container }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val mode by container.themeMode.collectAsState()
            SmartLifeTheme(mode) { AppRoot(container) }
        }
    }
}
