package mx.kompara.ui.ask

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import mx.kompara.sync.ask.AskFact
import mx.kompara.ui.R
import mx.kompara.ui.components.*
import mx.kompara.ui.screens.Chevron
import mx.kompara.ui.screens.emphasis
import mx.kompara.ui.stats.Emphasis
import mx.kompara.ui.theme.KomparaTheme
import mx.kompara.ui.theme.KomparaType

/** Pregúntale a Kompara (S-025), under the shell's header: the consent screen until "Acepto", then the questions. */
@Composable
fun AskScreen(onBack: () -> Unit, modifier: Modifier = Modifier, viewModel: AskViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val voice = remember { AskVoice.available(context) }
    val listen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        AskVoice.heard(result)?.let { viewModel.ask(it, spoken = true) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { viewModel.shown(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.shown(false) }
    DisposableEffect(Unit) { onDispose { viewModel.stopSpeaking() } }
    AskContent(state, voice, viewModel::accept, onBack, { viewModel.ask(it, spoken = false) },
        { viewModel.stopSpeaking(); runCatching { listen.launch(AskVoice.intent()) } }, modifier)
}

/**
 * What the consent screen says, plainly: what is sent (the question as given, and the summary), to whom and with which
 * identifier, what Kompara does not add, who computes, who listens and who reads aloud.
 */
internal val CONSENT_LINES = listOf(
    Emphasis("", "Qué se envía: ", "tu pregunta, tal como la escribes o la dices, y un resumen de tus números: tus totales, lo que te " +
        "deja cada app, cada día y cada hora, tus costos y gastos fijos, tu meta y tu mínimo, y tu avance para el IMSS."),
    Emphasis("", "A quién: ", "a un servicio de inteligencia artificial, Claude, de Anthropic, a través del servidor de Kompara. " +
        "Kompara usa el identificador de tu instalación para contar tus preguntas del día."),
    Emphasis("", "Qué no envía Kompara por su cuenta: ", "capturas de pantalla, direcciones ni datos de pasajeros. Tampoco los " +
        "pongas en tu pregunta."),
    Emphasis("", "Quién hace las cuentas: ", "tu teléfono calcula todas las cifras; la inteligencia artificial solo redacta la respuesta."),
    Emphasis("", "Si preguntas por voz: ", "el dictado lo hace el servicio de voz de tu teléfono. La respuesta se lee en voz alta " +
        "solo con una voz instalada en tu teléfono."),
    Emphasis("Puedes retirar tu permiso cuando quieras en Ajustes, Tus datos. Sin él, el resto de Kompara funciona igual."),
)

/** [voice]: this phone has a speech activity; without one there is no microphone. */
@Composable
internal fun AskContent(state: AskUiState, voice: Boolean, onAccept: () -> Unit, onDecline: () -> Unit, onAsk: (String) -> Unit,
    onVoice: () -> Unit, modifier: Modifier = Modifier) {
    when (state.consent) {
        null -> Box(modifier.fillMaxSize())
        false -> AskConsent(state.consentFailed, onAccept, onDecline, modifier)
        true -> AskChat(state, voice, onAsk, onVoice, modifier)
    }
}

@Composable
private fun AskConsent(failed: Boolean, onAccept: () -> Unit, onDecline: () -> Unit, modifier: Modifier) {
    val c = KomparaTheme.colors
    val scroll = rememberScrollState()
    Column(modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).scrollEndFade(scroll, c.paper, 16.dp).verticalScroll(scroll).padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Text("Antes de tu primera pregunta", Modifier.padding(top = 20.dp, bottom = 8.dp), style = KomparaType.headline)
            CONSENT_LINES.forEach { line ->
                Text(emphasis(line), Modifier.padding(vertical = 12.dp), style = KomparaType.body, color = c.ink)
                Rule()
            }
        }
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 18.dp)) {
            // "Acepto" could not be saved: the screen stays, and the same button tries again.
            if (failed) InkNotice(AskLines.CONSENT_FAILED, Modifier.padding(bottom = 12.dp))
            PrimaryButton("Acepto", onAccept)
            KomparaButton("Ahora no", onDecline, Modifier.padding(top = 4.dp), variant = ButtonVariant.TEXT, fullWidth = true, contentColor = c.ink)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AskChat(state: AskUiState, voice: Boolean, onAsk: (String) -> Unit, onVoice: () -> Unit, modifier: Modifier) {
    val c = KomparaTheme.colors
    val scroll = rememberScrollState()
    // Kept for this visit only: a question is never saved, not even in the screen's saved state.
    var text by remember { mutableStateOf("") }
    val ready = !state.waiting
    fun send() { if (ready && text.isNotBlank()) { onAsk(text); text = "" } }
    // The newest question and its reply stay in view as they come in; an earlier one scrolled back to stays put.
    val talking = state.exchanges.isNotEmpty()
    LaunchedEffect(talking, scroll.maxValue) { if (talking) scroll.animateScrollTo(scroll.maxValue) }
    // While the keyboard is up the field and Enviar sit above it, and the voice footer steps aside.
    val typing = WindowInsets.isImeVisible
    Column(modifier.fillMaxSize().imePadding()) {
        Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            if (state.exchanges.isEmpty()) {
                Text("Pregúntame sobre tus viajes, tus ganancias, tus horas y tus costos.", Modifier.padding(top = 16.dp),
                    style = KomparaType.body, color = c.inkSecondary)
                Text("Por ejemplo", Modifier.padding(top = 20.dp, bottom = 4.dp), style = KomparaType.small, color = c.inkSecondary)
                AskLines.EXAMPLES.forEach { example ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = ready, role = Role.Button) { onAsk(example) }
                        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(example, Modifier.weight(1f), style = KomparaType.body)
                        Chevron()
                    }
                    Rule()
                }
            } else state.exchanges.forEach { exchange ->
                Text(exchange.question, Modifier.padding(top = 18.dp), style = KomparaType.bodyStrong)
                Text(exchange.reply?.text ?: AskLines.WAITING, Modifier.padding(top = 6.dp, bottom = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = KomparaType.body, color = if (exchange.reply == null) c.inkSecondary else c.ink)
                Rule()
            }
        }
        // TD-V4-91: switched off on the server, what was said stays and nothing more can be asked.
        if (!state.closed) Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Rule()
            Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                BasicTextField(text, { text = it.take(AskFact.MAX_QUESTION) },
                    Modifier.weight(1f).heightIn(min = 56.dp).clip(RoundedCornerShape(8.dp)).background(c.paperSecondary)
                        .border(1.5.dp, c.rule, RoundedCornerShape(8.dp)).semantics { contentDescription = "Tu pregunta" },
                    textStyle = KomparaType.body.copy(color = c.ink), cursorBrush = SolidColor(c.ink), maxLines = 4,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    decorationBox = { field ->
                        Box(Modifier.padding(horizontal = 14.dp, vertical = 16.dp)) {
                            if (text.isEmpty()) Text("Escribe tu pregunta", style = KomparaType.body, color = c.inkSecondary)
                            field()
                        }
                    })
                IconButton(::send, Modifier.size(48.dp), enabled = ready && text.isNotBlank()) {
                    DrawnIcon(R.drawable.v5_send, description = "Enviar", tint = if (ready && text.isNotBlank()) c.ink else c.inkTertiary)
                }
            }
            if (voice && !typing) {
                Box(Modifier.padding(top = 16.dp).size(88.dp).align(Alignment.CenterHorizontally).alpha(if (ready) 1f else .45f)
                    .clip(CircleShape).background(c.brand).clickable(enabled = ready, role = Role.Button, onClick = onVoice)
                    .semantics { contentDescription = "Preguntar por voz" }, contentAlignment = Alignment.Center) {
                    DrawnIcon(R.drawable.v5_mic, Modifier.size(40.dp), tint = c.onBrand)
                }
                Text("Si vas manejando, pregunta por voz.", Modifier.fillMaxWidth().padding(top = 10.dp), style = KomparaType.small,
                    color = c.inkSecondary, textAlign = TextAlign.Center)
            }
        }
    }
}
