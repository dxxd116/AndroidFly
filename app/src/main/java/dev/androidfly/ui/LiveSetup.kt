package dev.androidfly.ui

import android.os.Build
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.MAX_INSTRUCTION_LENGTH
import dev.androidfly.engine.live.matchesLiveAppSearch

/** Review the provider and sharing before a live session starts. */
@Composable
internal fun LiveSetup(
    apps: List<AppInfo>,
    providerName: String,
    destination: String,
    initialInstruction: String,
    error: String?,
    busy: Boolean,
    onBack: () -> Unit,
    onProvider: () -> Unit,
    onCheckAccess: ((AppInfo) -> Unit)? = null,
    onStart: (String, Boolean) -> Unit,
) {
    var instruction by remember(initialInstruction) { mutableStateOf(initialInstruction.take(MAX_INSTRUCTION_LENGTH)) }
    var spokenFeedback by rememberSaveable { mutableStateOf(true) }
    var checkingApp by rememberSaveable { mutableStateOf(false) }

    if (checkingApp) {
        LiveAppPicker(apps, null, { checkingApp = false }) {
            checkingApp = false
            onCheckAccess?.invoke(it)
        }
    }

    Column(Modifier.widthIn(max = 620.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
            Spacer(Modifier.width(8.dp))
            Text("Live control", Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.6).sp)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
                .padding(top = 6.dp, bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.large) {
                Column(Modifier.fillMaxWidth().padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Text("Describe what you need", color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text("Your Realtime model chooses the app. You can also name one or tap Apps during Live.",
                        color = MaterialTheme.colorScheme.onPrimaryContainer, fontSize = 14.sp, lineHeight = 20.sp)
                }
            }

            Section("Realtime provider") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(providerName, Modifier.weight(1f).testTag("live-provider"), fontWeight = FontWeight.SemiBold)
                        TextButton(onClick = onProvider, enabled = !busy) { Text("Change") }
                    }
                    Text("Connection", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    Text(destination.ifBlank { "No endpoint configured" }, Modifier.testTag("live-destination"),
                        fontSize = 14.sp, lineHeight = 20.sp)
                }
            }

            Section("Starting instruction") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Optional. Leave this blank to speak after Live starts.", fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = instruction,
                        onValueChange = { if (it.length <= MAX_INSTRUCTION_LENGTH) instruction = it },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("live-instruction"),
                        placeholder = { Text("Show me my alarms") },
                        minLines = 2,
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                        supportingText = { Text("${instruction.length} / $MAX_INSTRUCTION_LENGTH") },
                    )
                }
            }

            Section("Spoken feedback") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Rounded.Mic, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f)) {
                        Text("Speak responses", fontWeight = FontWeight.SemiBold)
                        Text("The microphone still listens for your instructions when this is off.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, lineHeight = 18.sp)
                    }
                    Switch(checked = spokenFeedback, onCheckedChange = { spokenFeedback = it }, enabled = !busy,
                        modifier = Modifier.testTag("live-spoken-feedback").semantics { contentDescription = "Speak responses" })
                }
            }

            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant) {
                Column(Modifier.fillMaxWidth().padding(17.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Before you start", fontWeight = FontWeight.SemiBold)
                    LiveSetupNote(Icons.Rounded.Mic,
                        "Live keeps streaming microphone audio to the provider between requests. " +
                            "Tap Pause to mute or Stop to end Live.")
                    LiveSetupNote(Icons.Rounded.Apps,
                        "Available app names are sent to the provider so it can choose apps. " +
                            "The provider sees the selected app’s screenshots and filtered accessibility tree. Usage charges may apply.")
                    LiveSetupNote(Icons.Rounded.TouchApp,
                        "Navigation is automatic. Review the chat and draft before saying “Send it”. You can pause or redirect by voice.")
                    if (Build.VERSION.SDK_INT < 34) {
                        Text("Android will ask to capture the display. AndroidFly crops to the app, but brief pop-ups can still appear in shared images.",
                            fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            if (error != null) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 14.sp,
                modifier = Modifier.testTag("live-error"))

            Button(
                onClick = { onStart(instruction.trim(), spokenFeedback) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("start-live"),
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(10.dp))
                }
                Text(if (busy) "Starting…" else "Start Live", fontWeight = FontWeight.SemiBold)
            }

            if (onCheckAccess != null) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    TextButton(onClick = { checkingApp = true }, enabled = !busy && apps.isNotEmpty(),
                        modifier = Modifier.testTag("check-app-access")) { Text("Check app access") }
                    Text("Optional 20-second local check. No microphone or screen sharing.",
                        fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun LiveSetupNote(icon: androidx.compose.ui.graphics.vector.ImageVector, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Text(value, fontSize = 13.sp, lineHeight = 19.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun LiveAppPicker(
    apps: List<AppInfo>, selectedPackage: String?, dismiss: () -> Unit,
    switching: Boolean = false, select: (AppInfo) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val matches = remember(apps, search) {
        apps.filter { matchesLiveAppSearch(it, search) }
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().padding(horizontal = 20.dp).heightIn(max = 560.dp),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (switching) "Switch app" else "Choose an app", Modifier.weight(1f),
                        fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, "Close app picker") }
                }
                if (switching) Text(
                    "Microphone is muted. Choosing an app resumes Live and shares its screen while working. " +
                        "Cancel leaves Live paused.",
                    fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(value = search, onValueChange = { search = it },
                    modifier = Modifier.fillMaxWidth().testTag("live-app-search"), singleLine = true,
                    label = { Text("Search apps") }, leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search))
                if (matches.isEmpty()) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 20.dp), contentAlignment = Alignment.Center) {
                        Text("No apps found", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 350.dp).testTag("live-app-list")) {
                        items(matches, key = { it.packageName }) { app ->
                            Surface(onClick = { select(app) }, modifier = Modifier.fillMaxWidth().testTag("live-app-${app.packageName}"),
                                color = if (app.packageName == selectedPackage) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.small) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                                    Text(app.name, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(app.packageName, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
                if (switching) TextButton(onClick = dismiss, modifier = Modifier.align(Alignment.End)) { Text("Cancel") }
            }
        }
    }
}
