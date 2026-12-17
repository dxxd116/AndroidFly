package dev.androidfly.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.androidfly.FlyApp
import dev.androidfly.Preferences
import dev.androidfly.engine.realtime.HttpsSignaling
import dev.androidfly.engine.realtime.OfferFormat
import dev.androidfly.engine.realtime.OpenAiApiKey
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.engine.realtime.UsbSignaling
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

@Composable
internal fun ProviderScreen(
    app: FlyApp,
    prefs: Preferences,
    back: () -> Unit,
    save: (RealtimeProfile) -> Unit,
) {
    var draft by remember { mutableStateOf(prefs) }
    val profile = draft.active
    val openAi = profile.provider == Provider.OPENAI
    val personal = openAi && !profile.useUsb
    var replacing by remember(personal) { mutableStateOf(false) }
    val enteringKey = personal && (!app.hasSavedKey || replacing)
    // Deliberately avoid rememberSaveable, including rememberTextFieldState's saved-state copy.
    val entry = remember(enteringKey) { TextFieldState() }
    var confirmingRemoval by remember { mutableStateOf(false) }
    var writing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var success by remember { mutableStateOf(false) }
    var probe by remember { mutableStateOf<Job?>(null) }
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val testing = probe != null
    fun resetResult() {
        probe?.cancel()
        probe = null
        error = null
        success = false
    }
    fun update(next: RealtimeProfile) {
        resetResult()
        draft = draft.withProfile(next)
    }
    fun submit(test: Boolean) {
        if (writing || testing) return
        focus.clearFocus()
        val key = if (enteringKey) OpenAiApiKey.parse(entry.text.toString().trim()) else null
        // An unconfigured profile opens the key form without activating a saved key.
        val connection = if (personal) profile.copy(useApiKey = true) else profile
        error = when {
            enteringKey && key == null -> "Enter an OpenAI project API key beginning with sk-."
            else -> HttpsSignaling.validationError(connection)
        }
        if (error != null) return
        if (test) {
            success = false
            probe = scope.launch(Dispatchers.Main) {
                val problem = app.session(connection, testKey = key).use { it.checkConnection() }
                error = problem
                success = problem == null
                probe = null
            }
        } else if (key != null) {
            writing = true
            scope.launch {
                if (app.updateOpenAiKey(key)) {
                    entry.clearText()
                    save(connection)
                } else {
                    error = "Couldn’t securely save the key. Unlock your phone and try again."
                }
                writing = false
            }
        } else save(connection)
    }
    if (personal) {
        val window = LocalActivity.current?.window
        DisposableEffect(window) {
            val flag = WindowManager.LayoutParams.FLAG_SECURE
            val alreadySecure = window != null && window.attributes.flags and flag != 0
            window?.addFlags(flag)
            onDispose { if (!alreadySecure) window?.clearFlags(flag) }
        }
    }
    if (enteringKey) {
        DisposableEffect(entry) { onDispose { entry.clearText() } }
        LaunchedEffect(entry) {
            snapshotFlow { entry.text }.drop(1).collect { resetResult() }
        }
    }
    BackHandler(enabled = writing) {}
    if (confirmingRemoval) {
        AlertDialog(
            onDismissRequest = { confirmingRemoval = false },
            title = { Text("Remove API key?") },
            text = { Text("This removes the saved key from this phone. The key remains valid at OpenAI.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmingRemoval = false
                    resetResult()
                    writing = true
                    scope.launch {
                        if (!app.updateOpenAiKey(null)) error = "Couldn’t remove the saved key. Try again."
                        writing = false
                    }
                }) { Text("Remove key", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingRemoval = false }) { Text("Cancel") }
            },
        )
    }
    if (openAi && profile.useUsb && !testing) {
        val context = LocalContext.current
        // Only the foreground USB screen can receive a pairing from the authorized ADB shell.
        LifecycleResumeEffect(context) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val current = draft.active
                    if (current.provider != Provider.OPENAI || !current.useUsb || probe != null) return
                    val code = intent.getStringExtra("code") ?: return
                    if (UsbSignaling.fromCode(code) == null) return
                    update(current.copy(token = code))
                    if (isOrderedBroadcast) resultCode = 42
                }
            }
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter("dev.androidfly.PAIR_USB"), "android.permission.DUMP",
                null, ContextCompat.RECEIVER_EXPORTED,
            )
            onPauseOrDispose { context.unregisterReceiver(receiver) }
        }
    }
    SubPage("Realtime provider", { if (!writing) back() }) {
        Choices(listOf("OpenAI Realtime", "Custom WebRTC"), profile.provider.ordinal) { position ->
            if (!writing) update(if (position == 0) draft.openAi else draft.custom)
        }
        Section(if (openAi) "OpenAI connection" else "WebRTC connection") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (openAi) {
                    Choices(listOf("API key", "USB Mac"), if (profile.useUsb) 1 else 0) { index ->
                        val usb = index == 1
                        if (!writing && profile.useUsb != usb) {
                            update(profile.copy(token = "", useUsb = usb, useApiKey = false))
                        }
                    }
                    Note(if (personal) "Connect directly to OpenAI. Android Keystore protects your saved key. Use this option only on a trusted phone. A compromised phone could still use the key."
                        else "Connect by USB to a trusted Mac. Keep this screen open and run the AndroidFly helper on the Mac. Your API key stays on the Mac.")
                } else {
                    Note("Use an HTTPS endpoint that accepts a WebRTC offer and speaks OpenAI Realtime events on the data channel.")
                    ConfigField("WebRTC endpoint", profile.endpoint, "https://example.org/realtime/calls", url = true) {
                        update(profile.copy(endpoint = it.trim(), token = ""))
                    }
                    Choices(listOf("Raw SDP", "Multipart"), profile.format.ordinal) {
                        update(profile.copy(format = OfferFormat.entries[it]))
                    }
                    Note(if (profile.format == OfferFormat.SDP) "Place {model} in the path or query if your endpoint selects the model by URL."
                    else "The request sends sdp and session fields, including the selected model.")
                }
                ConfigField("Model", profile.model, "Model ID", enabled = !writing) { update(profile.copy(model = it.trim())) }
                if (!openAi) {
                    ConfigField("Data channel label", profile.dataChannel, "oai-events") {
                        update(profile.copy(dataChannel = it.trim()))
                    }
                }
                if (enteringKey) {
                    OutlinedSecureTextField(
                        state = entry,
                        modifier = Modifier.fillMaxWidth().testTag("OpenAI API key").maskCredential(entry.text.length),
                        enabled = !writing, textObfuscationMode = TextObfuscationMode.Hidden,
                        label = { Text(if (replacing) "New OpenAI API key" else "OpenAI API key") },
                        placeholder = { Text("sk-…") }, shape = MaterialTheme.shapes.small,
                        leadingIcon = { Icon(Icons.Rounded.Lock, null) },
                    )
                    if (replacing) TextButton(enabled = !writing, onClick = {
                        resetResult()
                        replacing = false
                    }) { Text("Cancel replacement") }
                } else if (personal) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Icon(Icons.Rounded.Lock, null, tint = MaterialTheme.colorScheme.primary)
                        Text("Saved on this phone", fontWeight = FontWeight.Medium)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !writing, onClick = {
                            resetResult()
                            replacing = true
                        }) { Text("Replace") }
                        TextButton(enabled = !writing, onClick = { confirmingRemoval = true }) {
                            Text("Remove", color = MaterialTheme.colorScheme.error)
                        }
                    }
                } else if (profile.useUsb) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.Link, null, tint = MaterialTheme.colorScheme.primary)
                        Text(if (profile.token.isBlank()) "Waiting for Mac…" else "Pairing code received",
                            fontWeight = FontWeight.Medium)
                    }
                    Note("Pairing is temporary. Keep the Mac helper running until your task is complete.")
                } else {
                    ConfigField("Bearer token (optional)", profile.token, "Token", secret = true) {
                        update(profile.copy(token = it.trim()))
                    }
                    Note("Tokens and URLs containing query parameters stay in memory until the app process ends.")
                }
            }
        }
        if (personal) {
            Note("Only api.openai.com receives the key. Testing opens a separate session without saving a new key or sharing audio or screen content. API charges may apply.")
        } else {
            if (profile.useUsb) Note("Your paired Mac sets up each call with OpenAI. Audio and commands travel directly over WebRTC.")
            Note("Reviewed tasks share your instruction, launchable app names and filtered screen labels after approval. Live sends available app names so the model can choose an app, then shares its images and controls. Microphone audio streams while listening. A connection test opens a session without sending audio or screen content. Provider charges may apply.")
        }
        error?.let { message ->
            val requester = remember { BringIntoViewRequester() }
            Text(message, Modifier.bringIntoViewRequester(requester), color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
            LaunchedEffect(message) { requester.bringIntoView() }
        }
        if (success) Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.secondary)
            Spacer(Modifier.width(9.dp))
            Text("WebRTC test passed", color = MaterialTheme.colorScheme.secondary)
        }
        OutlinedButton(
            enabled = !writing,
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            onClick = {
                if (testing) {
                    probe?.cancel()
                    probe = null
                } else submit(test = true)
            },
        ) {
            if (testing) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
            else Icon(Icons.Rounded.Link, null, Modifier.size(20.dp))
            Spacer(Modifier.width(9.dp))
            Text(if (testing) "Cancel connection test" else "Test connection")
        }
        Button(
            onClick = { submit(test = false) },
            enabled = !testing && !writing, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        ) {
            if (writing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Text(if (enteringKey) "Save key & use OpenAI" else "Use ${profile.label}", fontWeight = FontWeight.SemiBold)
        }
        if (prefs != prefs.withoutCredentials()) {
            Note("This clears USB pairing, the custom bearer token and URLs with query parameters. Your saved API key is kept.")
            TextButton(enabled = !writing, onClick = {
                app.configure(app.preferences.value.withoutCredentials())
                app.useRealtime = false
                back()
            }) { Text("Clear temporary credentials", color = MaterialTheme.colorScheme.error) }
        }
    }
}

// SecureTextField obscures glyphs, but its default accessibility node can still contain
// the raw input. Keep the text length for cursor navigation and conceal both text values.
private fun Modifier.maskCredential(length: Int) = semantics {
    val masked = AnnotatedString("•".repeat(length))
    inputText = masked
    editableText = masked
    password()
}

@Composable
private fun ConfigField(
    label: String,
    value: String,
    hint: String,
    secret: Boolean = false,
    url: Boolean = false,
    enabled: Boolean = true,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, enabled = enabled, singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag(label).then(if (secret) Modifier.maskCredential(value.length) else Modifier),
        label = { Text(label) }, placeholder = { Text(hint) }, shape = MaterialTheme.shapes.small,
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            keyboardType = when {
                secret -> KeyboardType.Password
                url -> KeyboardType.Uri
                else -> KeyboardType.Ascii
            },
        ),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    )
}
