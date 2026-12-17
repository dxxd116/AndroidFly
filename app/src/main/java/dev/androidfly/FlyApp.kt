package dev.androidfly

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import dev.androidfly.engine.Pace
import dev.androidfly.engine.realtime.HttpsSignaling
import dev.androidfly.engine.realtime.OfferFormat
import dev.androidfly.engine.realtime.OpenAiApiKey
import dev.androidfly.engine.realtime.Provider
import dev.androidfly.engine.realtime.RealtimeProfile
import dev.androidfly.engine.realtime.RealtimeSession
import dev.androidfly.rtc.AndroidRealtimePeer
import dev.androidfly.voice.bundledTranscriber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

data class Preferences(
    val pace: Pace = Pace.BALANCED,
    val language: String? = null,
    val preferAndroidSpeech: Boolean = false,
    val pinned: Boolean = false,
    val selected: Provider = Provider.OPENAI,
    val openAi: RealtimeProfile = RealtimeProfile(),
    val custom: RealtimeProfile = RealtimeProfile(Provider.CUSTOM, "", ""),
) {
    val active: RealtimeProfile get() = if (selected == Provider.OPENAI) openAi else custom
    fun withProfile(profile: RealtimeProfile) = when (profile.provider) {
        Provider.OPENAI -> copy(selected = Provider.OPENAI, openAi = profile)
        Provider.CUSTOM -> copy(selected = Provider.CUSTOM, custom = profile)
    }

    // Query strings may carry credentials. Do not reuse a URL with its query removed,
    // as that could select a different service or model.
    fun withoutCredentials() = copy(
        openAi = openAi.copy(token = ""),
        custom = custom.copy(token = "", endpoint = custom.endpoint.takeUnless { '?' in it }.orEmpty()),
    )
}

class FlyApp : Application() {
    private val storage by lazy { getSharedPreferences("controls", MODE_PRIVATE) }
    private val keys by lazy { OpenAiKeyStore(this) }
    internal val signaling = HttpsSignaling.withOpenAiKey { keys.read() }
    internal var hasSavedKey by mutableStateOf(false)
        private set
    internal val localTranscriber by lazy { bundledTranscriber() }
    val service = MutableStateFlow<FlyService?>(null)
    val preferences = MutableStateFlow(Preferences())
    val composing = MutableStateFlow(false)
    internal val leaveForLive = MutableSharedFlow<Unit>()
    private var realtime by mutableStateOf(false)
    var useRealtime: Boolean
        get() = realtime
        set(value) {
            // A paused request or pending clarification still owns its outgoing connection.
            if (realtime && !value) service.value?.onProviderChanged()
            realtime = value
            storage.edit { putBoolean("resumeOpenAi", value && preferences.value.active.useApiKey) }
        }

    override fun onCreate() {
        super.onCreate()
        // Previous versions could save a credential service address. Discard it without reading it.
        if (storage.contains("broker")) storage.edit { remove("broker") }
        hasSavedKey = keys.hasKey()
        val defaults = Preferences()
        preferences.value = defaults.copy(
            pace = Pace.entries.firstOrNull { it.name == storage.getString("pace", null) } ?: Pace.BALANCED,
            language = storage.getString("language", null),
            preferAndroidSpeech = storage.getBoolean("preferAndroidSpeech", false),
            pinned = storage.getBoolean("pinned", false),
            selected = Provider.entries.firstOrNull { it.name == storage.getString("provider", null) } ?: Provider.OPENAI,
            openAi = defaults.openAi.copy(
                model = storage.getString("openAiModel", null) ?: defaults.openAi.model,
                useUsb = storage.getBoolean("openAiUsb", false),
                useApiKey = hasSavedKey && storage.getBoolean("openAiApiKey", false),
            ),
            custom = defaults.custom.copy(
                endpoint = storage.getString("endpoint", null).orEmpty(),
                model = storage.getString("customModel", null).orEmpty(),
                dataChannel = storage.getString("channel", null) ?: defaults.custom.dataChannel,
                format = OfferFormat.entries.firstOrNull { it.name == storage.getString("format", null) } ?: OfferFormat.SDP,
            ),
        )
        // Reopen the explicitly selected personal profile. No call starts on launch.
        realtime = preferences.value.active.useApiKey && storage.getBoolean("resumeOpenAi", false)
    }

    fun configure(value: Preferences) {
        if (value.active != preferences.value.active) service.value?.onProviderChanged()
        preferences.value = value
        val saved = value.withoutCredentials()
        storage.edit {
            putString("pace", value.pace.name)
            putString("language", value.language)
            putBoolean("preferAndroidSpeech", value.preferAndroidSpeech)
            putBoolean("pinned", value.pinned)
            putString("provider", value.selected.name)
            putString("openAiModel", value.openAi.model)
            putBoolean("openAiUsb", saved.openAi.useUsb)
            putBoolean("openAiApiKey", saved.openAi.useApiKey)
            putBoolean("resumeOpenAi", realtime && saved.active.useApiKey)
            putString("endpoint", saved.custom.endpoint.ifBlank { null })
            putString("customModel", value.custom.model)
            putString("channel", value.custom.dataChannel)
            putString("format", value.custom.format.name)
        }
    }

    /** Complete an explicit save or removal even if the settings activity is recreated during IO. */
    internal suspend fun updateOpenAiKey(key: OpenAiApiKey?): Boolean = withContext(NonCancellable) {
        val changed = withContext(Dispatchers.IO) {
            if (key == null) keys.delete() else keys.save(key)
        }
        if (changed) {
            hasSavedKey = key != null
            val current = preferences.value
            if (current.active.useApiKey) service.value?.onProviderChanged()
            if (key == null && current.openAi.useApiKey) {
                if (current.active.useApiKey) useRealtime = false
                configure(current.copy(openAi = current.openAi.copy(useApiKey = false)))
            }
        }
        changed
    }

    fun session(profile: RealtimeProfile, testKey: OpenAiApiKey? = null) = RealtimeSession(
        profile,
        if (testKey == null) signaling else HttpsSignaling.withOpenAiKey { testKey },
        { AndroidRealtimePeer(this, profile.dataChannel) },
    )
}

internal val Context.fly: FlyApp get() = applicationContext as FlyApp
