package dev.androidfly.voice

import android.content.Context

/** Small builds rely on the user's selected Android recognizer. */
internal fun Context.bundledTranscriber(): LocalTranscriber? = null
