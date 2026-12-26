package io.sholdon.tgwsproxy

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.sholdon.tgwsproxy.service.ProxyController
import io.sholdon.tgwsproxy.ui.App

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ProxyController.init(applicationContext)
        setContent {
            App()
        }
    }
}
