package dev.androidfly.ui

import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.androidfly.FlyService
import dev.androidfly.engine.Box as ScreenBox
import dev.androidfly.engine.LiveReview
import dev.androidfly.engine.Phase
import dev.androidfly.engine.TaskState
import kotlin.math.roundToInt

/** The toolbar is the only touchable window. The target outline never intercepts input. */
internal class FloatingControls(private val service: FlyService) : SavedStateRegistryOwner {
    override val lifecycle = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = savedState.savedStateRegistry
    private val manager = service.getSystemService(WindowManager::class.java)
    private val metrics get() = service.resources.displayMetrics
    private fun dp(value: Int) = (metrics.density * value).roundToInt()

    private var current by mutableStateOf<TaskState?>(null)
    private val content = ComposeView(service)
    private val toolbar = object : FrameLayout(service) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // Android also posts an artificial outside event for ACTION_CLICK (no input device
            // or pointer tool). Only real outside touches should pause a running instruction.
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE &&
                (event.deviceId != 0 || event.getToolType(0) != MotionEvent.TOOL_TYPE_UNKNOWN)
            ) service.onOutsideTouch()
            return super.dispatchTouchEvent(event)
        }
    }.apply { addView(content) }
    private val outline = View(service).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        background = GradientDrawable().apply {
            cornerRadius = dp(13).toFloat()
            setColor(0x22604DF6)
            setStroke(dp(3), 0xFF675CF1.toInt())
        }
    }

    private val params = LayoutParams(
        LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or
            LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }
    private val marker = LayoutParams(
        0, 0, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
            LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }
    private var attached = false
    private var marking = false
    // A review may be much taller than the listening bar. Keep the user's
    // preferred position separate from the temporary position that fits.
    private var draggedTop: Int? = null

    init {
        savedState.performAttach()
        savedState.performRestore(null)
        lifecycle.currentState = Lifecycle.State.RESUMED
        toolbar.setViewTreeLifecycleOwner(this)
        toolbar.setViewTreeSavedStateRegistryOwner(this)
        toolbar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) toolbar.post {
                val state = current ?: return@post
                if (!attached || state.liveDetail == null) return@post
                val y = liveTop(state)
                if (params.y != y) {
                    params.y = y
                    manager.updateViewLayout(toolbar, params)
                }
            }
        }
        content.setContent {
            FlyTheme {
                current?.let { FlyBar(it, service, ::drag) }
            }
        }
    }

    private fun drag(dx: Float, dy: Float) {
        if (!attached) return
        params.x = (params.x + dx.roundToInt()).coerceIn(0, (metrics.widthPixels - toolbar.width).coerceAtLeast(0))
        params.y = (params.y + dy.roundToInt()).coerceIn(dp(30), (metrics.heightPixels - toolbar.height - dp(32)).coerceAtLeast(dp(30)))
        draggedTop = params.y
        manager.updateViewLayout(toolbar, params)
    }

    private fun liveTop(state: TaskState): Int {
        val preferred = draggedTop ?: dp(52)
        return liveBarTop(
            ScreenBox(params.x, preferred, params.x + params.width, preferred + toolbar.height),
            dp(30), metrics.heightPixels - dp(32), dp(18), state.liveTarget,
        )
    }

    fun reposition() {
        if (current?.liveDetail == null) draggedTop = null
        render(current)
    }

    fun render(value: TaskState?) {
        val old = current
        current = value
        val target = value?.highlight
        if (target == null) {
            if (marking) manager.removeViewImmediate(outline)
            marking = false
        } else {
            marker.x = (target.left - dp(3)).coerceAtLeast(0)
            marker.y = (target.top - dp(3)).coerceAtLeast(0)
            marker.width = (target.right + dp(3)).coerceAtMost(metrics.widthPixels) - marker.x
            marker.height = (target.bottom + dp(3)).coerceAtMost(metrics.heightPixels) - marker.y
            if (marker.width > 0 && marker.height > 0) {
                if (marking) manager.updateViewLayout(outline, marker) else manager.addView(outline, marker)
                marking = true
            }
        }
        if (value == null) {
            if (attached) manager.removeViewImmediate(toolbar)
            attached = false
            return
        }
        val pinned = value.phase == Phase.IDLE
        val width = if (pinned) dp(54) else minOf(metrics.widthPixels - dp(20), dp(418))
        val live = value.liveDetail != null
        if (old == null || (old.phase == Phase.IDLE) != pinned ||
            (old.liveDetail != null) != live || (!live && old.review != value.review)
        ) draggedTop = null
        params.width = width
        params.x = when {
            draggedTop != null -> params.x.coerceIn(0, (metrics.widthPixels - width).coerceAtLeast(0))
            pinned -> metrics.widthPixels - width - dp(12)
            else -> (metrics.widthPixels - width) / 2
        }
        params.y = when {
            live -> liveTop(value)
            draggedTop != null -> params.y
            pinned -> metrics.heightPixels / 3
            target != null && target.top < dp(175) && target.bottom < metrics.heightPixels - dp(180) ->
                (target.bottom + dp(18)).coerceAtMost(metrics.heightPixels / 2)
            else -> dp(52)
        }
        if (attached) manager.updateViewLayout(toolbar, params) else manager.addView(toolbar, params)
        attached = true
    }

    fun destroy() {
        render(null)
        content.disposeComposition()
        lifecycle.currentState = Lifecycle.State.DESTROYED
    }
}

@Composable
private fun FlyBar(state: TaskState, service: FlyService, drag: (Float, Float) -> Unit) {
    val phase = state.phase
    val sendReview = state.liveReview == LiveReview.SEND
    val idle = phase == Phase.IDLE
    val paused = phase == Phase.PAUSED
    val running = phase == Phase.RUNNING
    val tint = when (phase) {
        Phase.FAILED -> Color(0xFFFFB1B9)
        Phase.DONE -> mint
        Phase.REVIEW, Phase.ASKING, Phase.PAUSED -> Color(0xFFFFD29F)
        else -> Color.White
    }
    val handle = Modifier.pointerInput(Unit) {
        detectDragGestures { change, offset ->
            change.consume()
            drag(offset.x, offset.y)
        }
    }
    Surface(
        color = if (idle) primary else Color(0xFF1B2140),
        contentColor = Color.White,
        shape = if (idle) CircleShape else RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (idle) {
            Box(Modifier.size(54.dp).then(handle).clip(CircleShape)
                .clickable(onClick = service::showComposer).semantics { contentDescription = "Open AndroidFly" },
                contentAlignment = Alignment.Center) { Plane(Modifier.size(28.dp), true) }
        } else {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).then(handle).padding(start = 7.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (phase == Phase.DONE) Icon(Icons.Rounded.Check, null, Modifier.size(24.dp), tint = mint)
                        else Plane(Modifier.size(24.dp), true)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(when (phase) {
                                Phase.PAUSED -> if (state.liveDetail != null) state.message else "Paused"
                                Phase.REVIEW -> when {
                                    sendReview -> "Send this message?"
                                    state.asksToShare -> "Share with provider?"
                                    else -> "Review this step"
                                }
                                Phase.DONE -> if (state.message.length > 50) "Done" else state.message
                                Phase.ASKING -> if (state.liveDetail != null) "Answer by voice" else "Your input is needed"
                                Phase.FAILED -> "Needs attention"
                                else -> state.message
                            }, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = tint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (paused || running || state.liveDetail != null) Text(state.liveDetail ?: if (paused) state.message else "Step ${state.steps.size + 1}",
                                fontSize = 11.sp, color = Color(0xFFC0C9EB),
                                maxLines = if (state.liveReview != null) 2 else 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    val liveWaiting = state.liveDetail != null && (phase == Phase.ASKING || phase == Phase.REVIEW)
                    LiveAppSwitchButton(service.canSwitchLiveApp, service::showLiveApps)
                    if ((running || paused || liveWaiting) && !service.checkingAccess) IconButton(onClick = if (paused) service::resume else service::pause) {
                        Icon(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, if (paused) "Resume" else "Pause")
                    }
                    if (phase != Phase.REVIEW && state.liveDetail == null) IconButton(onClick = service::showComposer) {
                        Icon(Icons.Rounded.Edit, if (phase == Phase.ASKING) "Reply" else "New instruction", Modifier.size(20.dp))
                    }
                    if (phase != Phase.REVIEW || sendReview) IconButton(onClick = if (phase.active) service::stop else service::clear) {
                        if (phase.active) Box(
                            Modifier.size(36.dp).background(Color(0xFF713249), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Rounded.Stop, "Stop", Modifier.size(22.dp), tint = Color(0xFFFFC0C9)) }
                        else Icon(Icons.Rounded.Close, "Dismiss")
                    }
                }
                val detail = state.review ?: state.message.takeIf {
                    phase == Phase.FAILED || phase == Phase.ASKING || (phase == Phase.DONE && it.length > 50)
                }
                if (detail != null) {
                    Text(detail, color = Color(0xFFE5EAFF), fontSize = 14.sp, lineHeight = 20.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            .heightIn(max = 136.dp).verticalScroll(rememberScrollState()))
                }
                if ((phase == Phase.REVIEW && !sendReview) || (phase == Phase.ASKING && state.liveDetail == null)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
                        if (phase == Phase.REVIEW) {
                            TextButton(onClick = service::stop) { Text("Stop", color = Color(0xFFFFC0C9)) }
                            Spacer(Modifier.width(10.dp))
                        }
                        Button(
                            onClick = { if (phase == Phase.REVIEW) service.approve(state) else service.showComposer() },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE3E7FF), contentColor = midnight),
                        ) { Text(when {
                            state.asksToShare -> "Share"
                            phase == Phase.REVIEW -> "Allow"
                            else -> "Reply"
                        }) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LiveAppSwitchButton(available: Boolean, onClick: () -> Unit) {
    if (!available) return
    IconButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = "Switch app" }) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Rounded.Apps, null, Modifier.size(20.dp))
            Text("Apps", fontSize = 10.sp, lineHeight = 11.sp, maxLines = 1)
        }
    }
}
