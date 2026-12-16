package dev.androidfly.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.androidfly.FlyApp
import dev.androidfly.FlyService
import dev.androidfly.engine.LocalPlanner
import dev.androidfly.engine.MAX_INSTRUCTION_LENGTH
import dev.androidfly.engine.Phase
import dev.androidfly.engine.Plan
import dev.androidfly.engine.Task
import dev.androidfly.engine.model.ScreenPlanner
import dev.androidfly.engine.realtime.HttpsSignaling
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.engine.realtime.RealtimeSession
import dev.androidfly.engine.realtime.TextReply
import dev.androidfly.voice.AndroidVoiceDispatcher
import dev.androidfly.voice.PcmVoiceBackend
import dev.androidfly.voice.VoiceInput
import dev.androidfly.voice.VoiceState
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val RealtimeProfile.label: String
    get() = if (provider == Provider.OPENAI) "OpenAI Realtime" else "Custom WebRTC"

internal enum class Mic { IDLE, CONNECTING, LISTENING, FINISHING }

/** The editor owns the microphone. Only a muted session can transfer to the accessibility service. */
internal class Composer(private val app: FlyApp, private val scope: CoroutineScope) {
    var text by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    val realtime: Boolean get() = app.useRealtime
    var mic by mutableStateOf(Mic.IDLE)
        private set
    var partial by mutableStateOf("")
        private set
    var level by mutableFloatStateOf(0f)
        private set

    private var live: RealtimeSession? = null
    private var speechJob: Job? = null
    private val androidVoice = VoiceInput(app, ::onVoiceUpdate)
    private val offlineVoice = app.localTranscriber?.let {
        VoiceInput(PcmVoiceBackend(it), AndroidVoiceDispatcher(), ::onVoiceUpdate)
    }
    private var local = androidVoice

    private fun onVoiceUpdate(update: VoiceState) {
        when (update) {
            is VoiceState.Listening -> {
                if (mic != Mic.FINISHING) mic = Mic.LISTENING
                partial = update.partial
                level = update.level
            }
            VoiceState.Processing -> {
                level = 0f
                mic = Mic.FINISHING
            }
            is VoiceState.Error -> {
                mic = Mic.IDLE
                error = update.message
            }
            is VoiceState.Result -> acceptTranscript(update.text)
            VoiceState.Idle -> mic = Mic.IDLE
        }
    }

    fun select(liveMode: Boolean) {
        cancelVoice()
        error = null
        app.useRealtime = liveMode
    }

    private fun acceptTranscript(value: String) {
        val draft = listOf(text.trim(), value.trim()).filter { it.isNotEmpty() }.joinToString(" ")
        if (draft.length <= MAX_INSTRUCTION_LENGTH) text = draft
        else error = "Use a shorter instruction."
        partial = ""
        mic = Mic.IDLE
        level = 0f
    }

    fun startVoice() {
        cancelVoice()
        error = null
        val preferences = app.preferences.value
        if (!realtime) {
            mic = Mic.CONNECTING
            local = if (preferences.preferAndroidSpeech) androidVoice else offlineVoice ?: androidVoice
            local.start(preferences.language)
            return
        }
        val session = app.session(preferences.active)
        live = session
        mic = Mic.CONNECTING
        speechJob = scope.launch(Dispatchers.Main) {
            val failure = session.startVoice()
            if (failure != null) {
                mic = Mic.IDLE
                error = failure
                live = null
            } else {
                mic = Mic.LISTENING
                delay(45_000)
                finishVoice()
            }
        }
    }

    fun finishVoice() {
        if (mic != Mic.LISTENING) return
        mic = Mic.FINISHING
        if (!realtime) {
            local.finish()
            return
        }
        val session = live ?: return
        speechJob?.cancel()
        speechJob = scope.launch(Dispatchers.Main) {
            when (val result = session.finishVoice()) {
                is TextReply.Content -> {
                    acceptTranscript(result.text)
                    delay(90_000)
                    if (live === session) {
                        session.close()
                        live = null
                    }
                }
                is TextReply.Failure -> {
                    error = result.message
                    mic = Mic.IDLE
                    live = null
                }
            }
        }
    }

    fun cancelVoice() {
        speechJob?.cancel()
        speechJob = null
        live?.close()
        live = null
        local.cancel()
        partial = ""
        level = 0f
        mic = Mic.IDLE
    }

    fun dispose() {
        cancelVoice()
        androidVoice.destroy()
        offlineVoice?.destroy()
    }

    fun submit(service: FlyService): Boolean {
        val goal = text.trim()
        if (mic != Mic.IDLE || goal.isBlank()) return false
        if (service.state.value.phase == Phase.ASKING) {
            cancelVoice()
            service.continueFromEditor(goal)
        } else if (realtime) {
            val profile = app.preferences.value.active
            HttpsSignaling.validationError(profile)?.let { error = it; return false }
            val session = live ?: app.session(profile)
            live = null
            val host = URI(profile.endpoint.replace("{model}", "model")).authority
            service.run(Task.Assisted(goal, ScreenPlanner(session::propose), host, session::close))
        } else {
            when (val plan = LocalPlanner.parse(goal)) {
                is Plan.Unsupported -> {
                    error = plan.reason
                    return false
                }
                is Plan.Commands -> service.run(Task.Local(plan.steps))
            }
        }
        error = null
        text = ""
        return true
    }
}
