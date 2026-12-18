package com.obsidian.drivesync.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Shown by Health Connect ("privacy policy" link) to explain why the app reads steps. */
class HealthRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AppTheme {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Step data", style = MaterialTheme.typography.headlineSmall)
                    Text("This app reads your daily step count from Health Connect only to show it to you on this device. " +
                        "It is never uploaded or shared. You can revoke access at any time in Health Connect → App permissions.")
                    Button(onClick = { finish() }) { Text("OK") }
                }
            }
        }
    }
}
