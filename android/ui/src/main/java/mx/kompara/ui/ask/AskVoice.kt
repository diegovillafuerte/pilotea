package mx.kompara.ui.ask

import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import androidx.activity.result.ActivityResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject

/**
 * Voice in (S-025): the phone's own speech activity, so Kompara asks for no microphone permission; the dictation is that
 * service's. A phone with no such activity gets no microphone. The manifest's `<queries>` lets Android 11+ see it.
 */
object AskVoice {
    const val LANGUAGE = "es-MX"

    fun intent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        .putExtra(RecognizerIntent.EXTRA_PROMPT, "Pregúntale a Kompara")

    fun available(context: Context): Boolean = context.packageManager.queryIntentActivities(intent(), 0).isNotEmpty()

    /** What the driver said, or null when the activity was cancelled or heard nothing. */
    fun heard(result: ActivityResult): String? = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        ?.firstOrNull()?.takeIf { it.isNotBlank() }
}

/** Voice out: the answer to a spoken question is read aloud; speech stops when asked to. */
interface AskSpeaker {
    fun speak(text: String)
    fun stop()
    fun shutdown()
}

/**
 * Android's [TextToSpeech] in Mexican Spanish, started on the first answer to speak. When the engine's voice for it needs
 * the network, an installed Spanish voice that does not is chosen, so an answer is not sent anywhere to be read. A phone
 * without Spanish speech shows the answer only.
 */
class TtsSpeaker @Inject constructor(@ApplicationContext private val context: Context) : AskSpeaker {
    private var engine: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    override fun speak(text: String) {
        val tts = engine ?: TextToSpeech(context) { status -> started(status) }.also { engine = it }
        if (ready) say(tts, text) else pending = text
    }

    private fun started(status: Int) {
        val tts = engine ?: return
        val language = listOf(Locale.forLanguageTag(LANGUAGE_TAG), Locale.forLanguageTag("es")).firstOrNull {
            status == TextToSpeech.SUCCESS && tts.setLanguage(it) >= TextToSpeech.LANG_AVAILABLE
        }
        if (language == null) { pending = null; return }
        runCatching {
            if (tts.voice?.isNetworkConnectionRequired == true) tts.voices.orEmpty()
                .filter { it.locale.language == "es" && !it.isNetworkConnectionRequired }
                .minByOrNull { if (it.locale.country == "MX") 0 else 1 }?.let { tts.voice = it }
        }
        ready = true
        pending?.let { pending = null; say(tts, it) }
    }

    private fun say(tts: TextToSpeech, text: String) { tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE) }

    override fun stop() { pending = null; engine?.stop() }

    override fun shutdown() { pending = null; ready = false; engine?.shutdown(); engine = null }

    private companion object {
        const val LANGUAGE_TAG = AskVoice.LANGUAGE
        const val UTTERANCE = "kompara-ask"
    }
}
