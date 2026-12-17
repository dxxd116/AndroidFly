package dev.androidfly.ui

import android.Manifest
import android.app.Activity
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.androidfly.FlyApp
import dev.androidfly.FlyService
import dev.androidfly.engine.Phase
import dev.androidfly.engine.live.availableLiveApps
import dev.androidfly.live.LiveLaunch
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.realtime.HttpsSignaling
import dev.androidfly.engine.realtime.Provider
import kotlinx.coroutines.launch

private enum class Page { HOME, SETTINGS, PROVIDER, COMMANDS, LIVE }
private enum class Notice { ACCESS, MICROPHONE }

@Composable
internal fun FlyScreen(app: FlyApp, compact: Boolean, leave: () -> Unit) {
    val context = LocalContext.current
    val service by app.service.collectAsStateWithLifecycle()
    val prefs by app.preferences.collectAsStateWithLifecycle()
    val task = service?.state?.collectAsStateWithLifecycle()?.value ?: TaskState()
    val scope = rememberCoroutineScope()
    val editor = remember { Composer(app, scope) }
    var page by remember { mutableStateOf(Page.HOME) }
    var providerReturn by remember { mutableStateOf(Page.HOME) }
    var providerDraft by remember { mutableStateOf(prefs.selected) }
    var notice by remember { mutableStateOf<Notice?>(null) }
    var lastVoiceProvider by remember { mutableStateOf<String?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { editor.cancelVoice() }
    DisposableEffect(editor) { onDispose { editor.dispose() } }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) editor.startVoice()
        else editor.error = "Microphone access is off. You can still type an instruction."
    }
    fun requestMic() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            editor.startVoice()
        } else permission.launch(Manifest.permission.RECORD_AUDIO)
    }
    fun providerSettings(provider: Provider = prefs.selected) {
        editor.cancelVoice()
        providerReturn = page
        providerDraft = provider
        page = Page.PROVIDER
    }
    fun goBack() {
        page = if (page == Page.PROVIDER) providerReturn else Page.HOME
    }
    var launch by remember { mutableStateOf<LiveLaunch?>(null) }
    var liveError by remember { mutableStateOf<String?>(null) }
    fun startLive(grant: Intent? = null) {
        val request = launch ?: return
        launch = null
        val access = service
        if (access == null) {
            notice = Notice.ACCESS
            return
        }
        val start = if (grant == null) request else LiveLaunch(
            request.instruction, request.feedback, request.profile, grant,
        )
        liveError = access.startLive(start)
        if (liveError == null) {
            editor.text = ""
            page = Page.HOME
            // Leave the editor only once the foreground microphone service is active.
        }
    }
    val screenShare = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) startLive(result.data)
        else {
            launch = null
            liveError = "Screen sharing was cancelled."
        }
    }
    fun afterMic() {
        if (Build.VERSION.SDK_INT >= 34) startLive()
        else screenShare.launch(context.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }
    val liveMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) afterMic() else {
            launch = null
            liveError = "Allow microphone access to hear commands and interruptions."
        }
    }
    fun submit() {
        val current = service
        when {
            current == null -> notice = Notice.ACCESS
            editor.realtime && HttpsSignaling.validationError(prefs.active) != null -> providerSettings()
            editor.submit(current) -> leave()
        }
    }
    val offline = app.localTranscriber != null && !prefs.preferAndroidSpeech
    val micProvider = when {
        editor.realtime && prefs.active.useUsb -> "openai-usb"
        editor.realtime -> prefs.active.endpoint
        offline -> "offline"
        else -> "system"
    }
    fun startSpeech() {
        when {
            editor.mic == Mic.LISTENING -> editor.finishVoice()
            editor.mic != Mic.IDLE -> editor.cancelVoice()
            editor.realtime && HttpsSignaling.validationError(prefs.active) != null -> providerSettings()
            lastVoiceProvider != micProvider -> notice = Notice.MICROPHONE
            else -> requestMic()
        }
    }
    BackHandler(page != Page.HOME || editor.mic != Mic.IDLE || compact) {
        when {
            editor.mic != Mic.IDLE -> editor.cancelVoice()
            page != Page.HOME -> { launch = null; goBack() }
            else -> leave()
        }
    }
    val compactHome = compact && page == Page.HOME
    val colors = MaterialTheme.colorScheme
    val bg = if (compactHome) Color(0x60212845) else colors.background
    Box(Modifier.fillMaxSize().background(bg)) {
        if (compactHome) {
            Box(Modifier.matchParentSize().clickable(interactionSource = null, indication = null, onClick = leave))
        }
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            val scroll = rememberScrollState()
            val root = Modifier.widthIn(max = 620.dp).fillMaxWidth()
            when (page) {
                Page.PROVIDER -> ProviderScreen(app, prefs.copy(selected = providerDraft), ::goBack) { profile ->
                    app.configure(prefs.withProfile(profile))
                    editor.select(true)
                    goBack()
                }
                Page.SETTINGS -> SettingsScreen(app, prefs, service != null, ::goBack, { providerSettings() }) { notice = Notice.ACCESS }
                Page.COMMANDS -> CommandsScreen(::goBack) { sample ->
                    editor.select(false)
                    editor.text = sample
                    goBack()
                }
                Page.LIVE -> {
                    val profile = prefs.active
                    val apps = remember(service) { availableLiveApps(service?.driver?.installedApps().orEmpty()) }
                    val destination = when {
                        profile.useUsb -> "api.openai.com via USB Mac"
                        profile.useApiKey -> "api.openai.com · Saved API key"
                        else -> profile.endpoint.toUri().host.orEmpty()
                    }
                    LiveSetup(apps, profile.label + " · " + profile.model, destination,
                        editor.text, liveError, launch != null || service?.checkingAccess == true, ::goBack, { providerSettings() },
                        onCheckAccess = { target ->
                            editor.cancelVoice()
                            val access = service
                            if (access == null) notice = Notice.ACCESS else liveError = access.checkAccess(target)
                        }) { text, feedback ->
                        when {
                            service == null -> notice = Notice.ACCESS
                            HttpsSignaling.validationError(profile) != null -> providerSettings()
                            else -> {
                                editor.cancelVoice()
                                liveError = null
                                launch = LiveLaunch(text, feedback, profile)
                                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                                    PackageManager.PERMISSION_GRANTED) afterMic()
                                else liveMic.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    }
                }
                Page.HOME -> {
                    Column(
                        root.verticalScroll(scroll).padding(
                            horizontal = if (compactHome) 12.dp else 22.dp,
                            vertical = if (compactHome) 18.dp else 12.dp,
                        ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (!compactHome) {
                            Header(service != null, { notice = Notice.ACCESS }) {
                                editor.cancelVoice()
                                page = Page.SETTINGS
                            }
                            Hero()
                        }
                        if (task.phase.active) {
                            TaskCard(task, service, leave)
                            Spacer(Modifier.height(12.dp))
                        }
                        CommandBox(
                            editor = editor, compact = compactHome, prefs = prefs,
                            onMode = { provider ->
                                if (provider == null) editor.select(false)
                                else {
                                    val next = prefs.copy(selected = provider)
                                    if (HttpsSignaling.validationError(next.active) != null) providerSettings(provider)
                                    else {
                                        app.configure(next)
                                        editor.select(true)
                                    }
                                }
                            },
                            onProvider = { providerSettings() }, onMic = ::startSpeech, onRun = ::submit, close = leave,
                            replying = task.phase == Phase.ASKING,
                        )
                        if (!compactHome) {
                            Spacer(Modifier.height(18.dp))
                            if (service == null) ConnectCard { notice = Notice.ACCESS }
                            if (Build.VERSION.SDK_INT >= 29 && !task.phase.active && editor.mic == Mic.IDLE) {
                                Surface(
                                    onClick = {
                                        editor.cancelVoice()
                                        liveError = null
                                        when {
                                            service == null -> notice = Notice.ACCESS
                                            HttpsSignaling.validationError(prefs.active) != null -> {
                                                page = Page.LIVE
                                                providerSettings()
                                            }
                                            else -> page = Page.LIVE
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                                    shape = RoundedCornerShape(20.dp), color = colors.primaryContainer,
                                ) {
                                    Row(Modifier.padding(horizontal = 18.dp, vertical = 15.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Rounded.GraphicEq, null, tint = colors.primary)
                                        Spacer(Modifier.width(12.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text("Live control", fontWeight = FontWeight.SemiBold)
                                            Text("Speak or type a task. Live picks the app.", fontSize = 13.sp,
                                                lineHeight = 18.sp, color = colors.onPrimaryContainer)
                                        }
                                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, tint = colors.primary)
                                    }
                                }
                            }
                            if (!task.phase.active && task.phase != Phase.IDLE) TaskCard(task, service, leave)
                            if (task.phase != Phase.ASKING) {
                                ExampleList(onAll = { page = Page.COMMANDS }) { example ->
                                    editor.select(false)
                                    editor.text = example
                                    scope.launch { scroll.animateScrollTo(0) }
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                        }
                    }
                }
            }
        }
    }
    when (notice) {
        Notice.ACCESS -> AlertDialog(
            onDismissRequest = { notice = null },
            icon = { Icon(Icons.Rounded.AccessibilityNew, null) },
            title = { Text("Enable phone control") },
            text = {
                Text("AndroidFly needs accessibility access to read visible controls, tap, type and scroll for your instructions. " +
                    "Pause or stop from the floating bar. Local commands stay on this phone. Reviewed tasks ask before sharing labels. " +
                    "Live shares audio and app names with your provider, then shares the screen of the app it selects.\n\n" +
                    "In Android settings, choose AndroidFly under downloaded or installed apps, then turn on the service.")
            },
            confirmButton = {
                TextButton(onClick = {
                    notice = null
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }) { Text("Open accessibility settings") }
            },
            dismissButton = { TextButton(onClick = { notice = null }) { Text("Cancel") } },
        )
        Notice.MICROPHONE -> AlertDialog(
            onDismissRequest = { notice = null },
            icon = { Icon(Icons.Rounded.Mic, null) },
            title = { Text(if (editor.realtime) "Speak over WebRTC" else "Speak a command") },
            text = {
                Text(if (editor.realtime && prefs.active.useUsb)
                    "Your paired Mac sets up the call. While listening, microphone audio streams to OpenAI over WebRTC. Tap Finish to review the transcript. API charges may apply."
                else if (editor.realtime)
                    "Your microphone audio will stream to ${prefs.active.label} at ${prefs.active.endpoint.substringBefore('?')} while listening. Tap Finish to review the transcript. Your provider may charge for this session."
                else if (offline)
                    "Speak in Mandarin or English, then tap Finish. AndroidFly processes up to 20 seconds of audio on this phone. Review or edit the transcript before tapping Run."
                else "AndroidFly uses the phone’s speech recognizer. Depending on its settings and available languages, it may process audio online. Review the transcript before running it.")
            },
            confirmButton = {
                TextButton(onClick = { notice = null; lastVoiceProvider = micProvider; requestMic() }) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { notice = null }) { Text("Cancel") } },
        )
        null -> Unit
    }
}

@Composable
internal fun Header(connected: Boolean, onAccess: () -> Unit, settings: () -> Unit) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < (290 * fontScale).dp) {
            Column(Modifier.fillMaxWidth()) {
                HeaderBrand(Modifier.fillMaxWidth().heightIn(min = 52.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    HeaderActions(connected, onAccess, settings)
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                HeaderBrand(Modifier.weight(1f))
                HeaderActions(connected, onAccess, settings)
            }
        }
    }
}

@Composable
internal fun HeaderBrand(modifier: Modifier = Modifier, compact: Boolean = false) {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val version = remember(context) {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (LocalDensity.current.fontScale < 1.6f) {
            Plane(Modifier.size(if (compact) 22.dp else 30.dp))
            Spacer(Modifier.width(if (compact) 7.dp else 9.dp))
        }
        Text("AndroidFly", fontSize = if (compact) 16.sp else 21.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.7).sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (!version.isNullOrBlank()) {
            Spacer(Modifier.width(6.dp))
            Text("v$version", fontSize = 11.sp, fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun HeaderActions(connected: Boolean, onAccess: () -> Unit, settings: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.clip(CircleShape).clickable(onClick = onAccess).heightIn(min = 46.dp).padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(7.dp).background(if (connected) colors.secondary else colors.outline, CircleShape))
            Spacer(Modifier.width(6.dp))
            Text(if (connected) "Ready" else "Set up",
                fontSize = 12.sp, fontWeight = FontWeight.Medium,
                color = if (connected) colors.secondary else colors.onSurfaceVariant)
        }
        IconButton(onClick = settings) { Icon(Icons.Rounded.Settings, "Settings", tint = colors.onSurface) }
    }
}

@Composable
private fun ConnectCard(open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = open, shape = RoundedCornerShape(20.dp), color = colors.primaryContainer) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(13.dp),
        ) {
            Icon(Icons.Rounded.AccessibilityNew, null, tint = colors.primary)
            Column(Modifier.weight(1f)) {
                Text("Enable phone control", fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = colors.onPrimaryContainer)
                Text("Give AndroidFly accessibility access.", color = colors.onPrimaryContainer, fontSize = 13.sp, lineHeight = 18.sp)
            }
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(19.dp), tint = colors.onPrimaryContainer)
        }
    }
}

@Composable
private fun TaskCard(task: TaskState, service: FlyService?, leave: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.medium, color = colors.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when (task.phase) {
                    Phase.ASKING -> "Reply to continue"
                    Phase.REVIEW -> "Review in the other app"
                    Phase.DONE -> "Last task"
                    Phase.STOPPED -> "Stopped"
                    Phase.FAILED -> "Needs attention"
                    else -> "Current task"
                }, color = colors.primary, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (!task.phase.active) IconButton(onClick = { service?.clear() }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.Close, "Clear task", Modifier.size(18.dp))
                }
            }
            Text(task.review ?: task.message, fontWeight = FontWeight.Medium)
            task.steps.forEach { Text("✓  $it", color = colors.onSurfaceVariant, fontSize = 14.sp) }
            if (task.phase == Phase.ASKING) {
                Note("Your reply goes to the current Realtime provider. Keep passwords and codes private.")
            }
            if (task.phase.active) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = { service?.stop() }) { Text("Stop", color = colors.error) }
                if (task.phase == Phase.PAUSED || task.phase == Phase.REVIEW) {
                    Button(onClick = { service?.continueFromEditor(); leave() }) {
                        Text(if (task.phase == Phase.REVIEW) "Return to app" else "Resume")
                    }
                }
            }
        }
    }
}

internal data class Example(val command: String, val icon: ImageVector)

internal val examples = listOf(
    Example("Open Clock and tap Stopwatch", Icons.Rounded.Timer),
    Example("Open Settings and search for battery", Icons.Rounded.Search),
    Example("Open Settings and point to Display", Icons.Rounded.TouchApp),
    Example("Scroll down", Icons.Rounded.SwipeVertical),
    Example("Go back", Icons.AutoMirrored.Rounded.Reply),
    Example("Type “Hello world”", Icons.Rounded.Keyboard),
    Example("打开设置，然后点击显示", Icons.Rounded.BrightnessMedium),
)

@Composable
private fun ExampleList(onAll: () -> Unit, onExample: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 17.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Try a command", fontWeight = FontWeight.SemiBold, fontSize = 17.sp, letterSpacing = (-.4).sp)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onAll) { Text("View all") }
    }
    Surface(shape = RoundedCornerShape(23.dp), color = MaterialTheme.colorScheme.surface) {
        Column {
            examples.take(3).forEachIndexed { index, example ->
                if (index != 0) HorizontalDivider(Modifier.padding(start = 66.dp), color = MaterialTheme.colorScheme.outlineVariant)
                ExampleRow(example, onExample)
            }
        }
    }
}

@Composable
internal fun ExampleRow(example: Example, onExample: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable { onExample(example.command) }.heightIn(min = 72.dp)
        .padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).background(colors.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
            Icon(example.icon, null, Modifier.size(19.dp), tint = colors.primary)
        }
        Spacer(Modifier.width(14.dp))
        Text(example.command, Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Medium, lineHeight = 21.sp)
        Spacer(Modifier.width(12.dp))
        Icon(Icons.Rounded.NorthWest, null, tint = colors.outline, modifier = Modifier.size(17.dp))
    }
}
