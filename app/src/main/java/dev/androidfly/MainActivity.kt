package dev.androidfly

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.androidfly.ui.FlyScreen
import dev.androidfly.ui.FlyTheme

class MainActivity : FlyActivity(false)

class CommandActivity : FlyActivity(true)

abstract class FlyActivity(private val compact: Boolean) : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            FlyTheme {
                FlyScreen(fly, compact) {
                    if (compact) finishAndRemoveTask() else moveTaskToBack(true)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        fly.composing.value = true
        fly.service.value?.pause()
    }

    override fun onStop() {
        super.onStop()
        fly.composing.value = false
    }
}
