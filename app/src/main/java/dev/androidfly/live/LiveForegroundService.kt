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
import android.util.Log
import dev.androidfly.FlyService
import dev.androidfly.R
import dev.androidfly.engine.Action
import dev.androidfly.engine.AppInfo
import dev.androidfly.engine.Execution
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Screen
import dev.androidfly.engine.TaskState
import dev.androidfly.engine.live.LiveDevice
import dev.androidfly.engine.live.LiveFrame
import dev.androidfly.engine.live.LiveModelFactory
import dev.androidfly.engine.live.LiveOperation
import dev.androidfly.engine.live.LiveRealtime
import dev.androidfly.engine.live.LiveRunner
import dev.androidfly.engine.live.liveScreenBlock
import dev.androidfly.engine.realtime.RealtimeProfile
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
            val capture = AppFrames(access, projection) { stop("Screen sharing ended") }
            frames = capture
            scope.launch { open(access, request, capture) }
        } catch (_: RuntimeException) {
            finishEarly("Android couldn’t start Live. Check microphone and screen access.")
        }
        return START_NOT_STICKY
    }

    private suspend fun open(access: FlyService, request: LiveLaunch, capture: AppFrames) {
        val driver = access.driver
        try {
            if (!access.unlocked() || request.profile != fly.preferences.value.active) {
                return finishEarly("The session changed. Start Live again.")
            }
            if (driver.perform(Screen("", emptyList()), Action.Open(request.target)) != Execution.Applied) {
                return finishEarly("The selected app could not open.")
            }
            Log.i("AndroidFlyLive", "Waiting for the selected app")
            val first = withTimeoutOrNull(8_000) {
                // Do not request a root from the activity we are still leaving. Its
                // accessibility callbacks need the same main looper as this service.
                fly.composing.first { !it }
                delay(350)
                var screen: Screen?
                do {
                    screen = driver.observe()
                    if (screen?.packageName == request.target.packageName && !driver.liveGestureInProgress) break
                    delay(160)
                } while (true)
                screen
            } ?: return finishEarly("The selected app did not become visible.")
            liveScreenBlock(request.target, first)?.let { return finishEarly(it) }
            Log.i("AndroidFlyLive", "Selected app ready for Live")
            val device = object : LiveDevice {
                override val captureIssue get() = capture.issue
                override fun observe(): Screen? {
                    // Some launchers and tab bars change selection without invalidating
                    // the cached nodes. Compare the image against a fresh accessibility tree.
                    if (Build.VERSION.SDK_INT >= 33) access.clearCache()
                    return driver.observe()
                }
                override suspend fun capture(screen: Screen) = capture.capture(screen)
                override suspend fun execute(screen: Screen, frame: LiveFrame, operation: LiveOperation): Execution {
                    if (driver.liveGestureInProgress || !access.unlocked() || stopped) return Execution.Stale
                    return when (operation) {
                        is LiveOperation.Semantic -> driver.perform(screen, operation.action)
                        is LiveOperation.Gesture -> driver.performLiveGesture(screen, frame.bounds, operation)
                    }
                }
            }
            // The built-in OpenAI and compatible custom endpoints share one wire dialect.
            // Other providers can replace this factory without gaining control of the driver.
            val factory = LiveModelFactory { profile, feedback ->
                val peer = AndroidRealtimePeer(applicationContext, profile.dataChannel)
                peer.detectSpeech { runner?.localSpeechStarted() }
                LiveRealtime(scope, profile, fly.signaling, peer, feedback, peer::playout)
            }
            val model = factory.create(request.profile, request.feedback)
            val active = LiveRunner(scope, request.target, device, model, fly.preferences.value.pace,
                { !stopped && access.unlocked() && fly.service.value === access && request.profile == fly.preferences.value.active },
                { access.liveState(this, it) }, ::release)
            runner = active
            active.start(request.instruction)
            // Speech must also stop if the app changes while waiting for an instruction.
            while (scope.isActive) {
                delay(550)
                val current = driver.observe()
                if (current == null || !access.unlocked() || liveScreenBlock(request.target, current) != null) {
                    stop("Live stopped when the selected app became unavailable")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            finishEarly("Live could not open this app safely.")
        }
    }

    internal fun outsideTouch() {
        if (runner?.dispatching != true && owner?.driver?.liveGestureInProgress != true) pause()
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
