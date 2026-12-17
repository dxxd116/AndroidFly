package dev.androidfly

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import dev.androidfly.ui.FlyTheme
import dev.androidfly.ui.LiveAppPicker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The user can override the model directly here. The microphone is already muted. */
class LiveAppActivity : ComponentActivity() {
    private var current: LivePicker? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = fly.service.value ?: return finish()
        val picker = service.livePicker.value ?: return finish()
        current = picker
        picker.shown = true
        lifecycleScope.launch {
            service.livePicker.first { it !== picker }
            finishAndRemoveTask()
        }
        setContent {
            FlyTheme {
                LiveAppPicker(picker.apps, picker.target?.packageName,
                    dismiss = { service.dismissLivePicker(picker) }, switching = true,
                    select = { app -> service.chooseLiveApp(picker, app) })
            }
        }
    }

    override fun onStop() {
        if (!isChangingConfigurations) current?.let { fly.service.value?.dismissLivePicker(it) }
        super.onStop()
    }
}
