package mx.kompara.ui.ask

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import mx.kompara.ui.contract.v4.V4Snapshot
import mx.kompara.ui.nav.NavigationHeader
import mx.kompara.ui.screens.ASK_SENDS
import mx.kompara.ui.screens.TusDatosContent
import mx.kompara.ui.stats.TusDatosState
import mx.kompara.ui.theme.KomparaTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Pregúntale a Kompara's screen (S-025): consent first, then the questions; the microphone only where the phone can listen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AskScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val answered = AskUiState(true, listOf(
        AskExchange("¿Cómo me fue hoy?", spoken = true, reply = AskReply(AskReplyKind.ANSWER, "Hoy llevas $762 en 6 viajes, en 4 h 50 min.")),
        AskExchange("¿Me deja más Uber o DiDi?", spoken = false,
            reply = AskReply(AskReplyKind.ANSWER, "En las últimas 4 semanas DiDi te deja $1.67 más por km que Uber.")),
        AskExchange("¿Cuánto llevo para el IMSS?", spoken = false),
    ))

    @Test fun `the consent says what is sent, to whom and what never is, and only Acepto goes on`() {
        var accepted = 0; var declined = 0
        compose.setContent { KomparaTheme { AskContent(AskUiState(consent = false), true, { accepted++ }, { declined++ }, {}, {}) } }
        compose.onNodeWithText("Antes de tu primera pregunta").assertExists()
        // The coordinator's wording, exactly (Codex review, findings 4 and 5).
        val lines = listOf(
            "Qué se envía: tu pregunta, tal como la escribes o la dices, y un resumen de tus números: tus totales, lo que te deja cada app, " +
                "cada día y cada hora, tus costos y gastos fijos, tu meta y tu mínimo, y tu avance para el IMSS.",
            "A quién: a un servicio de inteligencia artificial, Claude, de Anthropic, a través del servidor de Kompara. Kompara usa el " +
                "identificador de tu instalación para contar tus preguntas del día.",
            "Qué no envía Kompara por su cuenta: capturas de pantalla, direcciones ni datos de pasajeros. Tampoco los pongas en tu pregunta.",
            "Quién hace las cuentas: tu teléfono calcula todas las cifras; la inteligencia artificial solo redacta la respuesta.",
            "Si preguntas por voz: el dictado lo hace el servicio de voz de tu teléfono. La respuesta se lee en voz alta solo con una voz " +
                "instalada en tu teléfono.",
            "Puedes retirar tu permiso cuando quieras en Ajustes, Tus datos. Sin él, el resto de Kompara funciona igual.",
        )
        assertEquals(lines, CONSENT_LINES.map { it.text })
        lines.forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Escribe tu pregunta").assertDoesNotExist()
        compose.onNodeWithText("Ahora no").performClick(); assertEquals(1, declined); assertEquals(0, accepted)
        compose.onNodeWithText("Acepto").performClick(); assertEquals(1, accepted)
        compose.onNodeWithText(AskLines.CONSENT_FAILED).assertDoesNotExist()
    }

    /** S-025, Codex finding 7: an "Acepto" the phone could not save keeps the consent up, says so, and tries again. */
    @Test fun `an Acepto that could not be saved stays on the consent with a retry line`() {
        var accepted = 0
        compose.setContent { KomparaTheme { AskContent(AskUiState(consent = false, consentFailed = true), true, { accepted++ }, {}, {}, {}) } }
        compose.onNodeWithText("No pudimos guardar tu respuesta. Inténtalo otra vez.").assertExists()
        compose.onNodeWithText("Escribe tu pregunta").assertDoesNotExist()
        compose.onNodeWithText("Acepto").performClick(); assertEquals(1, accepted)
    }

    /** S-025, Codex finding 8: typing, the field and Enviar sit above the keyboard; the voice footer steps aside. */
    @Test fun `the keyboard never covers the question being typed`() {
        lateinit var view: android.view.View
        compose.setContent {
            view = androidx.compose.ui.platform.LocalView.current
            KomparaTheme { Box(Modifier.width(393.dp).height(852.dp)) { AskContent(AskUiState(consent = true), true, {}, {}, {}, {}) } }
        }
        compose.onNodeWithContentDescription("Preguntar por voz").assertExists()
        compose.runOnIdle {
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(view, androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, 320))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), true).build())
        }
        compose.waitForIdle()
        for (control in listOf("Tu pregunta", "Enviar")) {
            val bottom = compose.onNodeWithContentDescription(control).fetchSemanticsNode().boundsInRoot.bottom
            assertTrue("$control ends at $bottom, under the keyboard", bottom <= 852f - 320f)
        }
        compose.onNodeWithContentDescription("Preguntar por voz").assertDoesNotExist()
        compose.onNodeWithText("Si vas manejando, pregunta por voz.").assertDoesNotExist()
    }

    @Test fun `the three examples ask, the field sends and the microphone listens`() {
        val asked = mutableListOf<String>(); var listened = 0
        var voice by mutableStateOf(true)
        compose.setContent { KomparaTheme { AskContent(AskUiState(consent = true), voice, {}, {}, { asked += it }, { listened++ }) } }
        AskLines.EXAMPLES.forEach { compose.onNodeWithText(it).performClick() }
        assertEquals(listOf("¿Cómo me fue hoy?", "¿A qué hora es mejor salir mañana?", "¿Me deja más Uber o DiDi?"), asked)
        compose.onNodeWithContentDescription("Enviar").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Tu pregunta").performTextInput("¿Cuánto me cuesta el km?")
        compose.onNodeWithContentDescription("Enviar").assertIsEnabled().performClick()
        assertEquals("¿Cuánto me cuesta el km?", asked.last())
        compose.onNodeWithText("Escribe tu pregunta").assertExists() // the field is empty again
        compose.onNodeWithContentDescription("Preguntar por voz").assertHeightIsAtLeast(88.dp).performClick()
        assertEquals(1, listened)
        compose.onNodeWithText("Si vas manejando, pregunta por voz.").assertExists()
        // A phone with no speech activity shows no microphone, and no line about it.
        compose.runOnIdle { voice = false }
        compose.onNodeWithContentDescription("Preguntar por voz").assertDoesNotExist()
        compose.onNodeWithText("Si vas manejando, pregunta por voz.").assertDoesNotExist()
    }

    @Test fun `while a reply is on its way nothing else can be asked`() {
        val asked = mutableListOf<String>(); var listened = 0
        compose.setContent { KomparaTheme { AskContent(answered, true, {}, {}, { asked += it }, { listened++ }) } }
        compose.onNodeWithText(AskLines.WAITING).assertExists()
        compose.onNodeWithText("Hoy llevas $762 en 6 viajes, en 4 h 50 min.").assertExists()
        compose.onNodeWithContentDescription("Tu pregunta").performTextInput("¿Y ayer?")
        compose.onNodeWithContentDescription("Enviar").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Preguntar por voz").performClick()
        assertEquals(emptyList<String>(), asked); assertEquals(0, listened)
    }

    /** TD-V4-91: switched off on the server, the screen keeps what was said and shows no field, Enviar or microphone. */
    @Test fun `a closed screen takes no more questions`() {
        val closed = AskUiState(true, listOf(AskExchange("¿Cómo me fue hoy?", spoken = false,
            reply = AskReply(AskReplyKind.UNAVAILABLE, AskLines.UNAVAILABLE))), closed = true)
        compose.setContent { KomparaTheme { AskContent(closed, true, {}, {}, {}, {}) } }
        compose.onNodeWithText("¿Cómo me fue hoy?").assertExists()
        compose.onNodeWithText(AskLines.UNAVAILABLE).assertExists()
        for (control in listOf("Tu pregunta", "Enviar", "Preguntar por voz")) compose.onNodeWithContentDescription(control).assertDoesNotExist()
        compose.onNodeWithText("Si vas manejando, pregunta por voz.").assertDoesNotExist()
    }

    /** S-025 (h): a typed question is not kept in the screen's saved state either. */
    @Test fun `a question being typed does not survive the screen being restored`() {
        val restore = StateRestorationTester(compose)
        restore.setContent { KomparaTheme { AskContent(AskUiState(consent = true), true, {}, {}, {}, {}) } }
        compose.onNodeWithContentDescription("Tu pregunta").performTextInput("¿Cuánto llevo esta semana?")
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("¿Cuánto llevo esta semana?", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Escribe tu pregunta").assertExists()
    }

    @Test fun `the phone's speech activity decides the microphone`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertFalse(AskVoice.available(context))
        val component = ComponentName("com.google.android.googlequicksearchbox", "VoiceSearch")
        shadowOf(context.packageManager).apply {
            addActivityIfNotPresent(component)
            addIntentFilterForActivity(component, IntentFilter(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply { addCategory(Intent.CATEGORY_DEFAULT) })
        }
        assertTrue(AskVoice.available(context))
        val intent = AskVoice.intent()
        assertEquals("es-MX", intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertEquals(RecognizerIntent.LANGUAGE_MODEL_FREE_FORM, intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL))
    }

    /** S-025 (d): withdrawn in Tus datos, where the app's other data choices live. */
    @Test fun `Tus datos withdraws the consent after confirming, and shows nothing until it is given`() {
        var withdrawn = 0
        var state by mutableStateOf(TusDatosState(loaded = true, ask = false))
        compose.setContent { KomparaTheme { TusDatosContent(state, withdrawAsk = { withdrawn++ }) } }
        compose.onNodeWithText("Pregúntale a Kompara").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(ask = true) }
        compose.onNodeWithText("Aceptaste enviar tus preguntas y un resumen de tus números").assertExists()
        compose.onNodeWithText("Pregúntale a Kompara").performClick()
        compose.onNodeWithText("¿Dejar de usar Pregúntale a Kompara?").assertExists()
        compose.onNodeWithText("Kompara deja de enviar tus preguntas. Si vuelves a preguntar, te pedirá permiso otra vez.").assertExists()
        compose.onNodeWithText("Retirar").performClick()
        assertEquals(1, withdrawn)
        compose.onNodeWithText("Qué sale del teléfono").performClick()
        assertEquals("Pregúntale a Kompara manda tu pregunta, tal como la haces, y un resumen de tus números a Claude, de Anthropic, " +
            "por el servidor de Kompara. Kompara no agrega capturas, direcciones ni datos de pasajeros.", ASK_SENDS)
        compose.onNodeWithText(ASK_SENDS).assertExists()
    }

    /** S-025: Kompara asks for no new permission; the manifest only lets Android 11+ see the speech and speech-out services. */
    @Test fun `the manifest adds two queries and no permission`() {
        val manifest = File(File("..").canonicalFile, "app/src/main/AndroidManifest.xml").readText()
        val permissions = Regex("<uses-permission\\s+android:name=\"([^\"]+)\"").findAll(manifest).map { it.groupValues[1] }.toList()
        assertEquals(listOf("android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE", "android.permission.POST_NOTIFICATIONS",
            "android.permission.VIBRATE"), permissions)
        assertFalse("RECORD_AUDIO" in manifest)
        val queries = Regex("<queries>(.*?)</queries>", RegexOption.DOT_MATCHES_ALL).find(manifest)!!.groupValues[1]
        for (action in listOf("android.speech.action.RECOGNIZE_SPEECH", "android.intent.action.TTS_SERVICE")) {
            assertTrue(action, Regex("<intent><action android:name=\"${Regex.escape(action)}\" /></intent>").containsMatchIn(queries))
        }
    }

    @Test fun `consent, the empty screen and answers match their baselines and nothing clips at 2x on 360 dp`() {
        var frame by mutableStateOf("consent")
        var dark by mutableStateOf(false)
        var font by mutableFloatStateOf(1f)
        var width by mutableIntStateOf(393)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, font)) {
                KomparaTheme(darkTheme = dark) {
                    // The shell's Scaffold paints the page under every screen.
                    androidx.compose.material3.Surface(Modifier.width(width.dp).height(852.dp),
                        color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
                        key(frame) {
                            Column {
                                NavigationHeader(AskLines.TITLE, onBack = {}, onSettings = null)
                                val state = when (frame) {
                                    "consent" -> AskUiState(consent = false)
                                    "empty" -> AskUiState(consent = true)
                                    else -> answered
                                }
                                AskContent(state, true, {}, {}, {}, {})
                            }
                        }
                    }
                }
            }
        }
        val cases = listOf("consent", "empty", "answers").flatMap { listOf(Triple(it, false, 1f), Triple(it, true, 2f)) }
        for ((id, night, scale) in cases) {
            val size = if (scale == 2f) 360 else 393
            compose.runOnIdle { frame = id; dark = night; font = scale; width = size }
            compose.waitForIdle()
            val name = V4Snapshot.name("ask", id, night, size, scale)
            V4Snapshot.assertNothingClipped(compose, name)
            V4Snapshot.assertMatchesBaseline(name, compose.runOnIdle { V4Snapshot.capture(compose.activity, size) })
        }
    }
}
