package com.reneclaus.x3dled.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.reneclaus.x3dled.app.ui.X3dLedApp
import com.reneclaus.x3dled.app.ui.theme.X3dLedTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            X3dLedTheme {
                X3dLedApp()
            }
        }
    }
}
