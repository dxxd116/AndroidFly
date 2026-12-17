package dev.androidfly

import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.androidfly.engine.Pace
import dev.androidfly.engine.Phase
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.rtc.LocalRealtimeServer
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires the standalone Browser fixture, a muted emulator and an explicit opt-in. */
@RunWith(AndroidJUnit4::class)
class LiveBarTest {
    @Test fun reviewClearsAnActualTapAndKeepsADraggedPositionAcrossTheNextReview() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("liveBar") == "true" && args.getString("testMutedMicrophone") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 34 && (Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish")))
        val app = ApplicationProvider.getApplicationContext<FlyApp>()
        val original = app.preferences.value
        val oldMode = app.useRealtime
        val browser = "dev.androidfly.keyboardfixture"
        val tapY = AtomicInteger()
        fun plan(context: JSONObject): String = when {
            context.optString("mode") == "choose_app" -> """{"choice":"use_screen"}"""
            context.getJSONArray("verified_steps").length() == 0 ->
                """{"choice":"tap_at","x":500,"y":${tapY.get()}}"""
            else -> """{"choice":"done","answer":"Blue target verified"}"""
        }
        LocalRealtimeServer(::plan).use { server ->
            val profile = RealtimeProfile(Provider.CUSTOM, server.endpoint, "local-live", dataChannel = "bar-live")
            try {
                val access = withTimeout(25_000) { app.service.filterNotNull().first() }
                withContext(Dispatchers.Main) {
                    app.preferences.value = original.withProfile(profile).copy(pace = Pace.DELIBERATE)
                    app.useRealtime = true
                    app.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(browser, "$browser.Browser")
                        .putExtra("liveBar", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                }
                withTimeout(12_000) {
                    while (!withContext(Dispatchers.Main) {
                            access.driver.observe()?.elements?.any { "Blue taps 0" in it.labels } == true
                        }) delay(100)
                }
                ActivityScenario.launch(MainActivity::class.java).use {
                    val driver = withContext(Dispatchers.Main) {
                        access.clear()
                        val fixture = access.driver.installedApps().single { it.packageName == browser }
                        access.startLiveWithPicker(fixture, profile)
                        access.driver.forLive(fixture)
                    }
                    withTimeout(30_000) { access.state.first { it.message == "Listening…" } }
                    val remote = server.peers.single()
                    val initial = bar(access)
                    val bounds = withContext(Dispatchers.Main) {
                        val window = checkNotNull(driver.liveWindows?.current())
                        window.recycle()
                        window.info.bounds
                    }
                    tapY.set((initial.centerY() - bounds.top) * 1000 / (bounds.bottom - bounds.top - 1))
                    suspend fun tapBlue(count: Int, preferred: Rect?) {
                        remote.userSpeech = if (count == 1) "Tap the blue area" else "Tap the blue area again"
                        assertTrue(remote.send("""{"type":"input_audio_buffer.speech_started","item_id":"blue$count"}"""))
                        delay(180)
                        assertTrue(remote.send("""{"type":"input_audio_buffer.committed","item_id":"blue$count"}"""))
                        val review = withTimeout(25_000) { access.state.first { it.phase == Phase.REVIEW } }
                        val target = checkNotNull(review.liveTarget)
                        assertTrue("Test tap was outside the original bar", initial.contains(target.left, target.top))
                        val expanded = bar(access) { it.height() > initial.height() && !it.contains(target.left, target.top) }
                        if (preferred != null) assertEquals(preferred.top, expanded.top)
                        // Let a full preview interval elapse. Moving the bar must
                        // neither approve the action nor send it to the other app.
                        delay(Pace.DELIBERATE.previewMs + 150)
                        assertSame(review, access.state.value)
                        assertTrue(withContext(Dispatchers.Main) {
                            driver.observe()?.elements?.any { "Blue taps ${count - 1}" in it.labels } == true
                        })
                        assertTrue(access.clickLiveControl(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "Allow"))
                        val preview = bar(access) { it.height() == initial.height() }
                        assertFalse("The bar moved back over the approved tap", preview.contains(target.left, target.top))
                        if (preferred != null) assertEquals(preferred.top, preview.top)
                        val done = withTimeout(30_000) {
                            access.state.first { it.message == "Blue target verified" || it.phase != Phase.RUNNING }
                        }
                        assertEquals("Blue target verified", done.message)
                        assertEquals(1, done.steps.size)
                        assertTrue("The other app must receive exactly one tap per approval", withContext(Dispatchers.Main) {
                            driver.observe()?.elements?.any { "Blue taps $count" in it.labels } == true
                        })
                    }
                    tapBlue(1, null)
                    val restored = bar(access) { it.top == initial.top && it.height() == initial.height() }
                    val x = restored.left + restored.width() * 0.14f
                    val y = restored.exactCenterY()
                    val path = Path().apply { moveTo(x, y); lineTo(x, (bounds.top + bounds.bottom) * 0.45f) }
                    val drag = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 600)).build()
                    assertTrue(withContext(Dispatchers.Main) { access.dispatchGesture(drag, null, null) })
                    delay(900)
                    val dragged = bar(access) { it.top > initial.bottom + initial.height() }
                    tapBlue(2, dragged)
                    assertEquals(dragged.top, bar(access).top)
                    assertEquals(1, server.requests.size)
                    withContext(Dispatchers.Main) { access.stop() }
                    withTimeout(5_000) { access.state.first { it.phase == Phase.STOPPED } }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    app.service.value?.stop()
                    app.preferences.value = original
                    app.useRealtime = oldMode
                }
            }
        }
    }

    private suspend fun bar(access: FlyService, accept: (Rect) -> Boolean = { true }): Rect {
        repeat(60) {
            val overlay = access.windows.firstOrNull { window ->
                window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    window.root?.packageName?.toString() == access.packageName
            }
            if (overlay != null) {
                val bounds = Rect().also(overlay::getBoundsInScreen)
                if (!bounds.isEmpty && accept(bounds)) return bounds
            }
            delay(80)
        }
        error("No matching Live bar in ${access.state.value}")
    }
}
