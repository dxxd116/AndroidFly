package dev.androidfly.live

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import dev.androidfly.FlyService
import dev.androidfly.R
import dev.androidfly.driver.AndroidDriver
import dev.androidfly.driver.LiveWindowMute
import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Screen
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.live.LiveDevice
import dev.androidfly.engine.live.LiveFrame
import dev.androidfly.engine.live.LiveHold
import dev.androidfly.engine.live.LiveModelFactory
import dev.androidfly.engine.live.LiveOperation
import dev.androidfly.engine.live.LiveRealtime
import dev.androidfly.engine.live.LiveRunner
import dev.androidfly.engine.live.liveScreenBlock
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.engine.realtime.SignalResult
import dev.androidfly.engine.realtime.Signaling
import dev.androidfly.fly
import dev.androidfly.rtc.AndroidRealtimePeer
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Kept in process. No credentials or projection grants are placed in a start intent. */
internal class LiveLaunch(
    val target: AppInfo,
    val instruction: String,
    val feedback: Boolean,
    val profile: RealtimeProfile,
    val projectionGrant: Intent? = null,
) {
    val id: String = UUID.randomUUID().toString()
}

/** Visible Android lifetime of a single foreground microphone and optional display projection. */
class LiveForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var owner: FlyService? = null
    private var runner: LiveRunner? = null
    private var frames: AppFrames? = null
    private var mediaThreads: LiveMediaThreads? = null
    private var stopped = false
    private var sessionId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (sessionId == null || intent.getStringExtra(SESSION) == sessionId) stop("Live stopped")
            return START_NOT_STICKY
        }
        if (owner != null) return START_NOT_STICKY
        val access = fly.service.value
        val request = access?.claimLive(intent?.getStringExtra(SESSION), this)
        if (request == null || Build.VERSION.SDK_INT < 29) {
            stopSelf()
            return START_NOT_STICKY
        }
        owner = access
        sessionId = request.id
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Live control", NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(this, startId,
                Intent(this, LiveForegroundService::class.java).setAction(STOP).putExtra(SESSION, request.id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notice = Notification.Builder(this, CHANNEL)
                .setContentTitle("AndroidFly Live")
                .setContentText("Microphone and app sharing · " + request.target.name)
                .setSmallIcon(R.drawable.ic_tile).setOngoing(true).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(Notification.Action.Builder(null, "Stop", stop).build())
                .build()
            val mic = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            val share = if (request.projectionGrant != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            startForeground(NOTIFICATION, notice, mic or share)
            val projection = request.projectionGrant?.let {
                getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, it)
            }
            if (projection == null && Build.VERSION.SDK_INT < 34) {
                finishEarly("Screen sharing was not granted.")
                return START_NOT_STICKY
            }
            val driver = access.driver.forLive(request.target)
            val media = LiveMediaThreads()
            mediaThreads = media
            val capture = AppFrames(access, driver, projection, media.video) { stop("Screen sharing ended") }
            frames = capture
            scope.launch { open(access, driver, request, capture, media) }
        } catch (_: RuntimeException) {
            finishEarly("Android couldn’t start Live. Check microphone and screen access.")
        }
        return START_NOT_STICKY
    }

    private suspend fun open(
        access: FlyService, driver: AndroidDriver, request: LiveLaunch, capture: AppFrames, media: LiveMediaThreads,
    ) {
        val windows = requireNotNull(driver.liveWindows)
        fun observePhone() = access.readLiveScreen(driver, request.target)
        try {
            if (!access.unlocked() || request.profile != fly.preferences.value.active) {
                return finishEarly("The session changed. Start Live again.")
            }
            if (driver.perform(Screen("", emptyList()), Action.Open(request.target)) != Execution.Applied) {
                return finishEarly("The selected app could not open.")
            }
            Log.i("AndroidFlyLive", "Waiting for the selected app")
            val first = withTimeoutOrNull(20_000) {
                // Do not request a root from the activity we are still leaving. Its
                // accessibility callbacks need the same main looper as this service.
                fly.composing.first { !it }
                delay(350)
                var screen: Screen?
                do {
                    screen = observePhone()
                    if (screen?.packageName == request.target.packageName && !driver.liveGestureInProgress) break
                    delay(160)
                } while (true)
                screen
            } ?: run {
                Log.i("AndroidFlyLive", "Timed out waiting for the selected phone window")
                return finishEarly("The selected app did not become visible.")
            }
            liveScreenBlock(request.target, first)?.let { return finishEarly(it) }
            Log.i("AndroidFlyLive", "Selected app ready for Live")
            val device = object : LiveDevice {
                override val captureIssue get() = capture.issue
                override val windowInterrupted get() = windows.interrupted
                override val requiresHiddenKeyboard = request.projectionGrant != null
                override fun observe(): Screen? = observePhone()
                override suspend fun capture(screen: Screen) = capture.capture(screen)
                private var lastHold: LiveHold? = null
                override fun holdFor(screen: Screen, operation: LiveOperation): LiveHold? {
                    val hold = windows.holdFor(screen, operation)
                    if (hold != lastHold) {
                        Log.i("AndroidFlyLive", "Action hold=${hold ?: "cleared"}")
                        lastHold = hold
                    }
                    return hold
                }
                override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
                    if (driver.liveGestureInProgress || !access.unlocked() || stopped) return Execution.Stale
                    val result = when (operation) {
                        is LiveOperation.Semantic -> driver.perform(screen, operation.action)
                        is LiveOperation.Gesture -> driver.performLiveGesture(screen, frame.bounds, operation)
                    }
                    Log.i("AndroidFlyLive", "Phone action applied=${result == Execution.Applied}")
                    return result
                }
            }
            // The built-in OpenAI and compatible custom endpoints share one wire dialect.
            // Other providers can replace this factory without gaining control of the driver.
            val factory = LiveModelFactory { profile, feedback ->
                media.model(scope) { speechScope ->
                    val peer = AndroidRealtimePeer(applicationContext, profile.dataChannel, owner = media.speech)
                    peer.detectSpeech { scope.launch { runner?.localSpeechStarted() } }
                    val signaling = Signaling { config, offer ->
                        fly.signaling.exchange(config, offer).also { result ->
                            Log.i("AndroidFlyLive", "WebRTC answer received=${result is SignalResult.Answer}")
                        }
                    }
                    LiveRealtime(speechScope, profile, signaling, peer, feedback, peer::playout, media.videoDispatcher)
                }
            }
            val model = factory.create(request.profile, request.feedback)
            var lastPhase: Phase? = null
            var lastCount = -1
            val active = LiveRunner(scope, request.target, device, model, fly.preferences.value.pace,
                { !stopped && access.unlocked() && fly.service.value === access && request.profile == fly.preferences.value.active },
                {
                    if (lastPhase != it.phase || lastCount != it.steps.size) {
                        lastPhase = it.phase
                        lastCount = it.steps.size
                        Log.i("AndroidFlyLive", "Live phase=$lastPhase verified=$lastCount")
                    }
                    access.liveState(this, it)
                }, ::release, { event -> Log.i("AndroidFlyLive", "Voice event=$event") })
            runner = active
            active.start(request.instruction)
            // Window/IME animations can briefly leave no usable accessibility tree. Never
            // dispatch through a gap. Mute longer obstructions until the target is verified.
            val mute = LiveWindowMute()
            while (scope.isActive) {
                delay(550)
                if (!access.unlocked() || fly.service.value !== access || request.profile != fly.preferences.value.active) {
                    stop("The phone or Live session changed")
                    break
                }
                val current = observePhone()
                if (current == null && windows.interrupted) {
                    if (mute.shouldMute(windows.muteWhileWaiting, SystemClock.elapsedRealtime())) {
                        active.windowObscured(true)
                    }
                    continue
                }
                val block = current?.let { liveScreenBlock(request.target, it) }
                if (current == null || block != null) {
                    Log.i("AndroidFlyLive", "Selected phone window unavailable or restricted: ${block ?: "no window"}")
                    stop("Live stopped when the selected app became unavailable")
                    break
                }
                mute.reset()
                active.windowObscured(false)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            finishEarly("Live could not open this app safely.")
        }
    }

    internal fun outsideTouch() {
        if (owner?.driver?.liveGestureInProgress != true) runner?.outsideTouch()
    }

    internal fun pause() = runner?.pause() ?: stop("Live setup paused")
    internal fun resume() { runner?.resume() }
    internal fun approve(visible: TaskState) { runner?.approve(visible) }

    internal fun stop(reason: String) {
        if (stopped) return
        runner?.stop(reason) ?: finishEarly(reason, Phase.STOPPED)
    }

    private fun finishEarly(reason: String, phase: Phase = Phase.FAILED) {
        if (stopped) return
        if (runner != null) return stop(reason)
        owner?.liveState(this, TaskState(phase, reason))
        release()
    }

    private fun release() {
        if (stopped) return
        Log.i("AndroidFlyLive", "Closing Live")
        stopped = true
        scope.cancel()
        frames?.close()
        frames = null
        mediaThreads?.close()
        mediaThreads = null
        runner = null
        owner?.liveEnded(this)
        owner = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stop("Live service stopped")
        super.onDestroy()
    }

    internal companion object {
        const val SESSION = "live_session"
        private const val CHANNEL = "androidfly-live"
        private const val NOTIFICATION = 121
        private const val STOP = "dev.androidfly.STOP_LIVE"
    }
}
