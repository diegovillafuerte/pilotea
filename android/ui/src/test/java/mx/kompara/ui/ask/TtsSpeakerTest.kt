package mx.kompara.ui.ask

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadow.api.Shadow.extract
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech
import java.util.Locale

/**
 * S-025: an answer is read aloud only by an installed Spanish voice that needs no network, set and checked again before
 * every utterance; otherwise it is shown and nothing is said.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TtsSpeakerTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val mexico = Locale.forLanguageTag("es-MX")

    private fun voice(name: String, locale: Locale = mexico, network: Boolean = false, features: Set<String> = emptySet()) =
        Voice(name, locale, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, network, features)

    /** Speak once, let the engine start with [status], and return what it said. */
    private fun spoken(speaker: TtsSpeaker = TtsSpeaker(context), status: Int = TextToSpeech.SUCCESS, text: String = "Hoy llevas $762."): ShadowTextToSpeech {
        speaker.speak(text)
        val shadow = extract<ShadowTextToSpeech>(ShadowTextToSpeech.getLastTextToSpeechInstance())
        shadow.onInitListener.onInit(status)
        return shadow
    }

    @Test fun `an installed Mexican voice reads the answer, never the network one beside it`() {
        val network = voice("es-mx-network", network = true)
        val local = voice("es-mx-local")
        ShadowTextToSpeech.addVoice(network); ShadowTextToSpeech.addVoice(local)
        val shadow = spoken()
        assertEquals(local, shadow.currentVoice)
        assertEquals(listOf("Hoy llevas $762."), shadow.spokenTextList)
    }

    @Test fun `another Spanish voice serves when no Mexican one is installed`() {
        ShadowTextToSpeech.addVoice(voice("en-us", Locale.US))
        ShadowTextToSpeech.addVoice(voice("es-es-local", Locale.forLanguageTag("es-ES")))
        assertEquals(listOf("Hoy llevas $762."), spoken().spokenTextList)
    }

    @Test fun `only network voices, a voice still to download, or no Spanish voice at all is silence`() {
        for (voices in listOf(
            listOf(voice("es-mx-network", network = true)),
            listOf(voice("es-mx-download", features = setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))),
            listOf(voice("es-mx-hybrid", features = setOf(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS))),
            listOf(voice("en-us", Locale.US)),
            emptyList(),
        )) {
            ShadowTextToSpeech.reset()
            voices.forEach(ShadowTextToSpeech::addVoice)
            assertEquals("$voices", emptyList<String>(), spoken().spokenTextList)
        }
    }

    @Test fun `an engine that fails to start stays silent`() {
        ShadowTextToSpeech.addVoice(voice("es-mx-local"))
        assertEquals(emptyList<String>(), spoken(status = TextToSpeech.ERROR).spokenTextList)
    }

    /** The engine keeps a usable Spanish voice active while answering ERROR: only the refused setVoice keeps it silent. */
    @Test fun `a voice the engine refuses to set stays silent`() {
        ShadowTextToSpeech.addVoice(voice("es-mx-local"))
        val refusing = TtsSpeaker(context) { c, listener ->
            object : TextToSpeech(c, listener) { override fun setVoice(voice: Voice?): Int { super.setVoice(voice); return ERROR } }
        }
        val shadow = spoken(refusing)
        assertEquals("es-mx-local", shadow.currentVoice?.name)
        assertEquals(emptyList<String>(), shadow.spokenTextList)
    }

    /** A voice whose features the engine does not give is not known to need no network: silence. */
    @Test fun `a voice with unknown features stays silent`() {
        ShadowTextToSpeech.addVoice(Voice("es-mx-unknown", mexico, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, null))
        assertEquals(emptyList<String>(), spoken().spokenTextList)
    }

    /** The active voice is checked before each utterance: the engine can switch to a network voice, or drop it, at any time. */
    @Test fun `the active voice is checked again before every answer`() {
        val local = voice("es-mx-local")
        ShadowTextToSpeech.addVoice(local)
        val speaker = TtsSpeaker(context)
        val shadow = spoken(speaker, text = "Primera.")
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        engine.setVoice(voice("es-mx-network", network = true))
        speaker.speak("Segunda.")
        engine.setVoice(null)
        speaker.speak("Tercera.")
        engine.setVoice(local)
        speaker.speak("Cuarta.")
        assertEquals(listOf("Primera.", "Cuarta."), shadow.spokenTextList)
    }

    @Test fun `stop and shutdown reach the engine`() {
        ShadowTextToSpeech.addVoice(voice("es-mx-local"))
        val speaker = TtsSpeaker(context)
        val shadow = spoken(speaker)
        speaker.stop(); assertTrue(shadow.isStopped)
        speaker.shutdown(); assertTrue(shadow.isShutdown)
    }
}
