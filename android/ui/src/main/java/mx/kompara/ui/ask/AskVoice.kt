package mx.kompara.ui.ask

import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.activity.result.ActivityResult
import dagger.hilt.android.qualifiers.ApplicationContext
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
 * Voice out only through an installed Spanish voice that needs no network (S-025): a voice whose
 * [Voice.isNetworkConnectionRequired] is false and whose features are known (a voice without them is not known to need no
 * network) and name neither a download still owed ([TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED]) nor network
 * synthesis, Mexican first. Anything else — no such voice, a
 * null voice, a voice the engine will not set — and the answer is shown and nothing is said.
 */
internal object SpanishVoice {
    fun choose(voices: Collection<Voice>): Voice? = voices.filter(::usable).minByOrNull { if (it.locale.country == "MX") 0 else 1 }

    fun usable(voice: Voice?): Boolean {
        if (voice == null) return false
        val features: Set<String> = voice.features ?: return false
        return voice.locale.language == "es" && !voice.isNetworkConnectionRequired &&
            features.none { it == TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED || it == TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS }
    }
}

/**
 * Android's [TextToSpeech], started on the first answer to speak, with the voice [SpanishVoice] allows, set once and checked
 * again before every utterance: the engine can switch voices at any time. [create] is the engine's constructor (a seam for
 * tests).
 */
class TtsSpeaker internal constructor(
    private val context: Context,
    private val create: (Context, TextToSpeech.OnInitListener) -> TextToSpeech,
) : AskSpeaker {
    @Inject constructor(@ApplicationContext context: Context) : this(context, { c, listener -> TextToSpeech(c, listener) })

    private var engine: TextToSpeech? = null
    /** The engine's start result, kept if it arrives before [engine] is assigned. */
    private var status: Int? = null
    private var ready = false
    private var pending: String? = null

    override fun speak(text: String) {
        val tts = engine ?: create(context) { result -> status = result; engine?.let { started(it, result) } }.also { tts ->
            engine = tts
            status?.let { started(tts, it) }
        }
        if (ready) say(tts, text) else pending = text
    }

    private fun started(tts: TextToSpeech, result: Int) {
        val text = pending.also { pending = null }
        val voice = if (result == TextToSpeech.SUCCESS) runCatching { SpanishVoice.choose(tts.voices.orEmpty()) }.getOrNull() else null
        ready = voice != null && runCatching { tts.setVoice(voice) == TextToSpeech.SUCCESS }.getOrDefault(false)
        if (ready && text != null) say(tts, text)
    }

    private fun say(tts: TextToSpeech, text: String) {
        if (runCatching { SpanishVoice.usable(tts.voice) }.getOrDefault(false)) tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE)
    }

    override fun stop() { pending = null; engine?.stop() }

    override fun shutdown() { pending = null; ready = false; status = null; engine?.shutdown(); engine = null }

    private companion object {
        const val UTTERANCE = "kompara-ask"
    }
}
