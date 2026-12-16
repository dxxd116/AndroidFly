package dev.androidfly.ui

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon as AndroidIcon
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.androidfly.FlyApp
import dev.androidfly.FlyTile
import dev.androidfly.Preferences
import dev.androidfly.R
import dev.androidfly.engine.Pace

@Composable
internal fun SubPage(title: String, back: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.widthIn(max = 620.dp).fillMaxSize()) {
        Row(Modifier.height(64.dp).fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
            Spacer(Modifier.width(8.dp))
            Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.6).sp)
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(top = 6.dp, bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

@Composable
internal fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Text(title, Modifier.padding(start = 6.dp, bottom = 8.dp), fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
            color = MaterialTheme.colorScheme.primary)
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
            Column(content = content)
        }
    }
}

@Composable
internal fun Choices(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup()
        .background(colors.surfaceVariant, MaterialTheme.shapes.large).padding(4.dp)) {
        options.forEachIndexed { index, label ->
            val chosen = index == selected
            Surface(selected = chosen, onClick = { onSelect(index) },
                color = if (chosen) colors.primary else colors.surfaceVariant, shape = MaterialTheme.shapes.medium,
                modifier = Modifier.weight(1f).fillMaxHeight()) {
                Box(Modifier.heightIn(min = 44.dp).padding(6.dp), contentAlignment = Alignment.Center) {
                    Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 17.sp,
                        color = if (chosen) colors.onPrimary else colors.onSurfaceVariant, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun SettingRow(
    icon: ImageVector,
    title: String,
    detail: String,
    enabled: Boolean? = null,
    onClick: () -> Unit,
) {
    val action = if (enabled == null) Modifier.clickable(onClick = onClick)
    else Modifier.toggleable(value = enabled, role = Role.Switch, onValueChange = { onClick() })
    Row(Modifier.fillMaxWidth().then(action).padding(horizontal = 16.dp, vertical = 17.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(23.dp))
        Spacer(Modifier.width(15.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, lineHeight = 18.sp)
        }
        Spacer(Modifier.width(5.dp))
        if (enabled != null) Switch(checked = enabled, onCheckedChange = null)
        else Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
    }
}

@Composable
internal fun SettingsScreen(
    app: FlyApp,
    prefs: Preferences,
    connected: Boolean,
    back: () -> Unit,
    provider: () -> Unit,
    access: () -> Unit,
) {
    val context = LocalContext.current
    var tileStatus by remember { mutableStateOf("Open the command box from Quick Settings.") }
    SubPage("Settings", back) {
        Section("Phone control") {
            SettingRow(Icons.Rounded.AccessibilityNew, "Accessibility access",
                if (connected) "Connected · Manage in Android settings" else "Set up AndroidFly to control apps.", onClick = access)
            HorizontalDivider(Modifier.padding(start = 54.dp))
            SettingRow(Icons.Rounded.Layers, "Floating shortcut",
                "Keep a draggable shortcut above other apps.", prefs.pinned) {
                app.configure(prefs.copy(pinned = !prefs.pinned))
                if (!connected && !prefs.pinned) access()
            }
            if (Build.VERSION.SDK_INT >= 33) {
                HorizontalDivider(Modifier.padding(start = 54.dp))
                SettingRow(Icons.Rounded.AddBox, "Add quick tile", tileStatus) {
                    context.getSystemService(StatusBarManager::class.java).requestAddTileService(
                        ComponentName(context, FlyTile::class.java), "AndroidFly",
                        AndroidIcon.createWithResource(context, R.drawable.ic_tile), context.mainExecutor,
                    ) { result ->
                        tileStatus = when (result) {
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Tile added."
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Tile already added."
                            else -> "Add AndroidFly from the Quick Settings editor."
                        }
                    }
                }
            }
        }
        Section("Realtime") {
            SettingRow(Icons.Rounded.GraphicEq, "Model provider", prefs.active.label, onClick = provider)
        }
        Section("Action speed") {
            Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Choices(listOf("Slow", "Balanced", "Fast"), prefs.pace.ordinal) {
                    app.configure(prefs.copy(pace = Pace.entries[it]))
                }
                Note("Controls how long AndroidFly highlights a target before acting.")
            }
        }
        Section("Local voice input") {
            val offline = app.localTranscriber != null && !prefs.preferAndroidSpeech
            val languages = listOf(null, "en-US", "zh-CN")
            Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (app.localTranscriber != null) {
                    Choices(listOf("On device", "Android service"), if (offline) 0 else 1) {
                        app.configure(prefs.copy(preferAndroidSpeech = it == 1))
                    }
                }
                Note(if (offline) "SenseVoice-Small understands Mandarin and English. Audio stays on this phone."
                    else "The Android speech service may send audio online. The service must be enabled in Android settings.")
                Choices(listOf(if (offline) "Auto" else "System", "English", "中文"), languages.indexOf(prefs.language)) {
                    app.configure(prefs.copy(language = languages[it]))
                }
            }
        }
        Note("AndroidFly keeps the latest task in memory. Clear it from the home screen. To stop phone control entirely, turn off AndroidFly in accessibility settings.")
    }
}

@Composable
internal fun Note(text: String) {
    Text(text, fontSize = 14.sp, lineHeight = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun CommandsScreen(back: () -> Unit, use: (String) -> Unit) {
    SubPage("Local commands", back) {
        Note("Tap an example to edit it. Use the app name on your launcher and the labels you see on the screen.")
        Section("Try a command") {
            examples.forEach { ExampleRow(it, use) }
        }
        Section("Combine steps") {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Open Clock, tap Stopwatch, then tap Start", fontWeight = FontWeight.SemiBold)
                Note("Use “then” or commas between steps. Put text and labels that contain commas or “and” in quotes.")
                Text("Open Settings and point to Display", fontWeight = FontWeight.SemiBold)
                Note("Point to highlights a visible label so you can tap it yourself. Wait for pauses until a label appears.")
            }
        }
        Note("For a command in your current app, use the Quick Settings tile or floating shortcut. For free-form requests, set up a Realtime provider.")
    }
}
