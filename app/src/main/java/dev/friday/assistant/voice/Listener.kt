package dev.friday.assistant.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import dev.friday.assistant.Settings
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Listens once and returns what was said, or null if nothing usable was heard. Main thread only. */
class Listener(private val context: Context, private val settings: Settings) {

    private var lastError = 0

    /**
     * One recogniser kept for the next time, instead of a new one for every question. A new one has to connect to the speech service
     * first, and that connection dropping right at the start was the "Speech error code 11": the words were never heard. It is made
     * again only after an error, and then the phone's on-device recogniser is tried if there is one, which needs no connection.
     */
    private var shared: SpeechRecognizer? = null
    private var onDevice = false

    private fun obtain(): SpeechRecognizer = shared ?: (
        if (onDevice && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
    ).also { shared = it }

    fun release() {
        runCatching { shared?.destroy() }
        shared = null
    }

    /**
     * Listens, and tries again (up to twice) when the speech service drops the connection right at the start.
     * That happens when the recogniser is started while the earbuds are still switching to their microphone.
     */
    suspend fun listen(): String? {
        repeat(3) { attempt ->
            lastError = 0
            val text = listenOnce()
            if (text != null) return text
            val transient = lastError == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                lastError == SpeechRecognizer.ERROR_CLIENT || lastError == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
            if (!transient || attempt == 2) return null
            release()
            if (attempt == 1 && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) onDevice = true
            VoiceLog.add(context, "Speech dobara try ($lastError, ${if (onDevice) "phone par" else "network"})")
            delay(150)
        }
        return null
    }

    private suspend fun listenOnce(): String? = suspendCancellableCoroutine { cont ->
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            VoiceLog.add(context, "Is phone pe speech recognition service nahi mili")
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        val recognizer = obtain()
        var done = false
        fun finish(text: String?) {
            if (done) return
            done = true
            if (cont.isActive) cont.resume(text)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                finish(
                    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.takeIf { it.isNotBlank() },
                )
            }

            override fun onError(error: Int) {
                lastError = error
                // 6 (no speech) and 7 (nothing recognised) are ordinary; anything else is worth a look.
                if (error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT && error != SpeechRecognizer.ERROR_NO_MATCH) {
                    VoiceLog.add(context, "Speech error code $error")
                }
                finish(null)
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) = VoiceState.hear(rmsdB)
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        cont.invokeOnCancellation {
            if (!done) {
                done = true
                runCatching { recognizer.cancel() }
            }
        }
        recognizer.startListening(request(context, settings))
    }

    companion object {
        /** Which language the speech engine listens for: "en-IN", "hi-IN", "gu-IN", or "auto". */
        val LANGUAGES = listOf("en-IN", "hi-IN", "gu-IN", "auto")

        /** The recognition request, shared by the voice service and the app's own microphone button. */
        fun request(context: Context, settings: Settings): Intent {
            val choice = settings.listenLanguage
            val primary = if (choice == "auto") "hi-IN" else choice // Hindi recognition copes with English words mixed in
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, primary)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                // Wait a little for a pause mid-sentence, but not for long once the sentence is over.
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_100L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_100L)
            if (Build.VERSION.SDK_INT >= 33) {
                if (choice == "auto") {
                    // Experimental: lets the engine pick between the three languages itself, if it supports that.
                    intent.putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    intent.putStringArrayListExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
                        arrayListOf("hi-IN", "en-IN", "gu-IN"),
                    )
                }
                // Hints for the commands Friday really gets, so "flash off" is not heard as "clash of".
                intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(hints(primary) + contactHints(context)))
            }
            return intent
        }

        @Volatile private var cachedNames: List<String> = emptyList()
        @Volatile private var cachedAt = 0L

        /**
         * The names of the user's contacts, so "call Pranshu" is heard as Pranshu and not as the nearest common word. Starred contacts first,
         * emoji and punctuation removed, refreshed every ten minutes.
         */
        private fun contactHints(context: Context): List<String> {
            val now = System.currentTimeMillis()
            if (now - cachedAt < 10 * 60_000L && cachedNames.isNotEmpty()) return cachedNames
            if (context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return emptyList()
            val names = linkedSetOf<String>()
            runCatching {
                context.contentResolver.query(
                    android.provider.ContactsContract.Contacts.CONTENT_URI,
                    arrayOf(android.provider.ContactsContract.Contacts.DISPLAY_NAME),
                    "${android.provider.ContactsContract.Contacts.HAS_PHONE_NUMBER} = 1", null,
                    "${android.provider.ContactsContract.Contacts.STARRED} DESC, ${android.provider.ContactsContract.Contacts.TIMES_CONTACTED} DESC",
                )?.use { c ->
                    while (c.moveToNext() && names.size < 90) {
                        val clean = (c.getString(0) ?: continue).replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()
                        if (clean.length < 2) continue
                        names += clean
                        clean.substringBefore(' ').takeIf { it.length >= 3 }?.let { names += it }
                    }
                }
            }
            cachedNames = names.take(120)
            cachedAt = now
            return cachedNames
        }

        private fun hints(language: String): ArrayList<String> = when (language) {
            "hi-IN" -> arrayListOf("टॉर्च ऑन", "टॉर्च ऑफ", "फ्लैशलाइट ऑन", "फ्लैशलाइट ऑफ", "कॉल करो", "अलार्म लगाओ")
            "gu-IN" -> arrayListOf("ટોર્ચ ચાલુ", "ટોર્ચ બંધ", "કોલ કરો", "એલાર્મ મૂકો")
            else -> arrayListOf(
                "torch on", "torch off", "flashlight on", "flashlight off", "flash on", "flash off",
                "call", "set an alarm", "cancel the alarm",
            )
        }
    }
}
