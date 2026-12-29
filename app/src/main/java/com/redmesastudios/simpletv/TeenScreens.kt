package com.redmesastudios.simpletv

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.redmesastudios.simpletv.ui.theme.Ground
import com.redmesastudios.simpletv.ui.theme.Ink
import com.redmesastudios.simpletv.ui.theme.InkSoft
import com.redmesastudios.simpletv.ui.theme.OnInk
import com.redmesastudios.simpletv.ui.theme.Outline
import com.redmesastudios.simpletv.ui.theme.SimpleTVType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.format.DateTimeFormatter
import kotlin.random.Random

// Teenager Mode's screens (rules in TeenMode.kt): the lock screen, the parent's PIN, and
// what the PIN opens.

const val OpenParent = "com.redmesastudios.simpletv.OPEN_PARENT"
private const val AskExtra = "ask"

// What a parent's PIN is wanted for.
enum class ParentAsk { AppStore, TvSettings, Changes, MoreTime, Menu }

fun parentAskFrom(intent: Intent?): ParentAsk =
    ParentAsk.entries.firstOrNull { it.name == intent?.getStringExtra(AskExtra) } ?: ParentAsk.Menu

fun Context.askParent(ask: ParentAsk) {
    startActivity(Intent(OpenParent).setClass(this, MainActivity::class.java).putExtra(AskExtra, ask.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

// How long the PIN keeps installs, removals and settings open.
const val ParentMinutes = 15

private val Clock = DateTimeFormatter.ofPattern("h:mm a")

@Composable
fun rememberTeenStatus(): State<TeenStatus> {
    val context = LocalContext.current.applicationContext
    return produceState<TeenStatus>(TeenStatus.Open) {
        if (!TeenMode.available(context)) return@produceState
        while (true) {
            value = withContext(Dispatchers.IO) { runCatching { TeenMode.status(context) }.getOrDefault(value) }
            delay(1_000)
        }
    }
}

// Whether installs, removals and settings are put away right now, so nothing on the home
// screen offers them. The remote's Settings button and the PIN bring them back for a while.
@Composable
fun rememberParentLocked(): State<Boolean> {
    val context = LocalContext.current.applicationContext
    // Known from the first frame, so the buttons never flash up and vanish.
    return produceState(remember { TeenMode.needsParent(context) }) {
        if (!TeenMode.available(context)) return@produceState
        while (true) {
            value = withContext(Dispatchers.IO) { runCatching { TeenMode.needsParent(context) }.getOrDefault(value) }
            delay(1_000)
        }
    }
}

private val NightTop = Color(0xFF141B33)
private val NightBottom = Color(0xFF2B3357)
private val Moon = Color(0xFFF6E9C8)
private val NightInk = Color(0xFFF4ECE1)
private val NightSoft = Color(0xFFB9BDD6)

private data class Star(val x: Float, val y: Float, val size: Float, val phase: Float)

// Over everything while the TV is locked: a quiet night sky, why, and when it's back.
@Composable
fun LockScreen(lock: TeenStatus.Locked, onAsk: () -> Unit) {
    val stars = remember { Random(7).let { r -> List(70) { Star(r.nextFloat(), r.nextFloat() * 0.85f, 1f + r.nextFloat() * 2.2f, r.nextFloat()) } } }
    val time by rememberInfiniteTransition(label = "stars").animateFloat(0f, 1f, infiniteRepeatable(tween(6_000, easing = LinearEasing), RepeatMode.Restart), label = "twinkle")
    val button = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { button.requestFocus() } }
    BackHandler { }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(NightTop, NightBottom))), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            stars.forEach { star ->
                val glow = 0.45f + 0.4f * kotlin.math.sin((time + star.phase) * 2 * Math.PI).toFloat()
                drawCircle(NightInk.copy(alpha = glow.coerceIn(0.05f, 0.9f)), star.size.dp.toPx() / 2, Offset(star.x * size.width, star.y * size.height))
            }
            val center = Offset(size.width * 0.8f, size.height * 0.24f)
            val radius = 52.dp.toPx()
            drawCircle(Brush.radialGradient(listOf(Moon.copy(alpha = 0.22f), Color.Transparent), center, radius * 2.4f), radius * 2.4f, center)
            fun disc(at: Offset, r: Float) = Path().apply { addOval(Rect(at, r)) }
            drawPath(Path.combine(PathOperation.Difference, disc(center, radius), disc(center + Offset(-radius * 0.42f, -radius * 0.18f), radius * 0.88f)), Moon)
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val title = when (lock.reason) {
                LockReason.Bedtime -> "Good night"
                LockReason.Paused -> "The TV is paused"
                LockReason.DailyLimit -> "That's all the TV for today"
            }
            BasicText(title, style = SimpleTVType.heroTitle.copy(color = NightInk, fontSize = 44.sp, lineHeight = 48.sp))
            BasicText(
                lock.until?.let { "The TV is back at ${it.format(Clock)}." } ?: "A parent can turn it back on.",
                style = SimpleTVType.heroBody.copy(color = NightSoft, fontSize = 18.sp, lineHeight = 26.sp),
            )
            Spacer(Modifier.height(20.dp))
            TeenButton(if (lock.until == null) "Turn back on" else "More time", Modifier.focusRequester(button), night = true, onClick = onAsk)
        }
    }
}

private enum class PinStep { Phone, Enter, Choose, Confirm, Done }

// Asks for a parent, then does what they were wanted for. It shows a code to scan, so the PIN is
// typed on the parent's phone (ParentServer.kt) where nobody can watch; the keypad is there
// for when there's no phone. The first visit sets the PIN, which turns Teenager Mode on.
@Composable
fun ParentScreen(ask: ParentAsk, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(TeenStore.read(context)) }
    val address = remember { localAddress(context)?.let { "http://$it:$ParentPort" } }
    var step by remember { mutableStateOf(if (state.pinHash.isEmpty()) PinStep.Choose else if (address == null) PinStep.Enter else PinStep.Phone) }
    var chosen by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    BackHandler { onClose() }

    fun save(then: () -> Unit = {}, change: (TeenState) -> TeenState) {
        scope.launch {
            state = withContext(Dispatchers.IO) { TeenStore.update(context, change).also { TeenMode.apply(context) } }
            then()
        }
    }
    fun openForParent(then: () -> Unit) =
        save(then) { it.copy(parentUntil = System.currentTimeMillis() + ParentMinutes * 60_000L) }

    fun opened() {
        when (ask) {
            ParentAsk.AppStore -> openForParent { onClose(); context.openAppStore() }
            ParentAsk.TvSettings -> openForParent { onClose(); context.openSystemSettings() }
            ParentAsk.Changes -> openForParent(onClose)
            ParentAsk.MoreTime -> if (state.paused) save(onClose) { it.copy(paused = false) } else step = PinStep.Done
            ParentAsk.Menu -> step = PinStep.Done
        }
    }

    if (step == PinStep.Phone) LaunchedEffect(Unit) {
        val began = state
        while (true) {
            delay(500)
            val answered = withContext(Dispatchers.IO) {
                runCatching { phoneAnswered(ask, began, TeenStore.read(context), TeenMode.status(context)) }.getOrDefault(false)
            }
            if (!answered) continue
            onClose()
            if (ask == ParentAsk.AppStore) context.openAppStore()
            if (ask == ParentAsk.TvSettings) context.openSystemSettings()
            break
        }
    }

    fun entered(pin: String) {
        when (step) {
            PinStep.Enter -> scope.launch {
                var right = false
                state = withContext(Dispatchers.IO) {
                    TeenStore.update(context) { now -> now.tryPin(pin, System.currentTimeMillis()).let { (ok, next) -> right = ok; next } }
                }
                when {
                    right -> { note = ""; opened() }
                    System.currentTimeMillis() < state.pinWaitUntil -> note = "Too many tries. Wait five minutes."
                    else -> note = "That's not it. Try again."
                }
            }
            PinStep.Choose -> { chosen = pin; note = ""; step = PinStep.Confirm }
            PinStep.Confirm -> if (pin == chosen) {
                // The first time, what the other TVs watched goes; from here on this one keeps its own.
                if (!state.ownHistory) WatchHistory.clear(context)
                save({ note = ""; step = PinStep.Done }) { it.withPin(pin).copy(on = true, known = it.known + context.installedTvApps().keys) }
            } else {
                note = "Those didn't match. Start again."
                step = PinStep.Choose
            }
            PinStep.Phone, PinStep.Done -> Unit
        }
    }

    Box(Modifier.fillMaxSize().background(Ground), contentAlignment = Alignment.Center) {
        HomeScene(modifier = Modifier.fillMaxSize())
        Box(Modifier.background(Ground, RoundedCornerShape(20.dp)).border(1.dp, Outline, RoundedCornerShape(20.dp)).padding(36.dp)) {
            AnimatedContent(step, transitionSpec = { fadeIn(tween(250)) togetherWith fadeOut(tween(250)) }, label = "parentStep") { shown ->
                if (shown == PinStep.Phone) {
                    Choices(
                        "Ask a parent",
                        "$address/?ask=${ask.name}",
                        "Scan this with a parent's phone, on the same Wi-Fi, to ${aboutPhone(ask)}.",
                        listOf("Use the remote instead" to { step = PinStep.Enter }),
                    )
                } else if (shown != PinStep.Done) {
                    PinPad(
                        title = when (shown) {
                            PinStep.Enter -> "Parent PIN"
                            PinStep.Choose -> "Choose a parent PIN"
                            else -> "Type it once more"
                        },
                        about = if (shown == PinStep.Enter) aboutAsk(ask) else "Six digits. It opens installs, settings and extra TV time.",
                        note = note,
                        onPin = ::entered,
                    )
                } else if (ask == ParentAsk.MoreTime) {
                    Choices("How much longer?", null, null, listOf(30, 60).map { minutes ->
                        "$minutes minutes" to { save(onClose) { it.copy(extraUntil = System.currentTimeMillis() + minutes * 60_000L) } }
                    })
                } else {
                    if (state.on) {
                        Choices(
                            "Teenager Mode is on",
                            address,
                            "Scan this with your phone, on the same Wi-Fi, to pause the TV, give extra time, and set bedtimes and apps. Save the page to come back to it: $address\n\n" +
                                "Get Apps and Settings are hidden. The remote's settings button shows a code for your phone to bring them back.",
                            listOf(
                                "Show Get Apps and Settings for $ParentMinutes minutes" to { openForParent(onClose) },
                                "Change the PIN" to { step = PinStep.Choose },
                                "Turn off Teenager Mode" to { save(onClose) { it.copy(on = false, paused = false) } },
                            ),
                        )
                    } else {
                        Choices("Teenager Mode is off", null, null, listOf("Turn it on" to { save { it.copy(on = true, known = it.known + context.installedTvApps().keys) } }))
                    }
                }
            }
        }
    }
}

private fun aboutPhone(ask: ParentAsk) = when (ask) {
    ParentAsk.AppStore -> "open the app store"
    ParentAsk.TvSettings -> "open the TV's settings"
    ParentAsk.Changes -> "let apps be removed"
    ParentAsk.MoreTime -> "turn the TV back on"
    ParentAsk.Menu -> "change Teenager Mode or open installs and settings"
}

private fun aboutAsk(ask: ParentAsk) = when (ask) {
    ParentAsk.AppStore -> "A parent's PIN opens the app store for $ParentMinutes minutes."
    ParentAsk.TvSettings -> "A parent's PIN opens the TV's settings for $ParentMinutes minutes."
    ParentAsk.Changes -> "A parent's PIN lets apps be removed for $ParentMinutes minutes."
    ParentAsk.MoreTime -> "A parent's PIN turns the TV back on."
    ParentAsk.Menu -> "A parent's PIN opens Teenager Mode."
}

@Composable
private fun PinPad(title: String, about: String, note: String, onPin: (String) -> Unit) {
    var typed by remember { mutableStateOf("") }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    // The last digit sends it, after a moment to see the last dot fill.
    LaunchedEffect(typed) {
        if (typed.length == PinDigits) {
            delay(180)
            onPin(typed)
            typed = ""
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(44.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(320.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText(title, style = SimpleTVType.heroTitle.copy(fontSize = 30.sp, lineHeight = 34.sp))
            BasicText(about, style = SimpleTVType.heroBody.copy(fontSize = 16.sp, lineHeight = 23.sp))
            Row(Modifier.padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                repeat(PinDigits) { i ->
                    val fill by animateFloatAsState(if (i < typed.length) 1f else 0f, tween(150), label = "dot")
                    Box(Modifier.size(20.dp).border(2.dp, Ink, CircleShape).padding(4.dp).graphicsLayer { alpha = fill; scaleX = fill; scaleY = fill }.background(Ink, CircleShape))
                }
            }
            AnimatedContent(note, transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(200)) }, label = "pinNote") {
                BasicText(it.ifEmpty { "Back to leave" }, style = SimpleTVType.heroMeta.copy(fontSize = 14.sp, color = if (it.isEmpty()) InkSoft else Color(0xFFA84B3A)))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("", "0", "⌫")).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { key ->
                        if (key.isEmpty()) Spacer(Modifier.size(62.dp, 50.dp))
                        else PinKey(key, if (key == "5") Modifier.focusRequester(first) else Modifier) {
                            typed = if (key == "⌫") typed.dropLast(1) else (typed + key).take(PinDigits)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PinKey(label: String, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val fill by animateColorAsState(if (focused) Ink else Ground, tween(150), label = "keyFill")
    val text by animateColorAsState(if (focused) OnInk else Ink, tween(150), label = "keyText")
    Box(
        modifier.size(62.dp, 50.dp).onFocusChanged { focused = it.isFocused }
            .background(fill, RoundedCornerShape(12.dp)).border(1.5.dp, Outline, RoundedCornerShape(12.dp))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { BasicText(label, style = SimpleTVType.button.copy(color = text, fontSize = 20.sp)) }
}

// A short list of things to pick, with a code to scan beside it when there is one.
@Composable
private fun Choices(title: String, scan: String?, about: String?, choices: List<Pair<String, () -> Unit>>) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    Row(horizontalArrangement = Arrangement.spacedBy(36.dp), verticalAlignment = Alignment.CenterVertically) {
        scan?.let { QrCode(it, Modifier.size(220.dp)) }
        Column(Modifier.width(430.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText(title, style = SimpleTVType.heroTitle.copy(fontSize = 30.sp, lineHeight = 34.sp))
            about?.let { BasicText(it, style = SimpleTVType.heroBody.copy(fontSize = 15.sp, lineHeight = 22.sp)) }
            choices.forEachIndexed { i, (label, act) -> TeenButton(label, if (i == 0) Modifier.focusRequester(first) else Modifier, onClick = act) }
            BasicText("Back to leave", style = SimpleTVType.hint.copy(color = InkSoft))
        }
    }
}

@Composable
private fun TeenButton(label: String, modifier: Modifier, night: Boolean = false, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val strong = if (night) NightInk else Ink
    val fill by animateColorAsState(if (focused) strong else Color.Transparent, tween(200), label = "teenFill")
    val text by animateColorAsState(if (focused) (if (night) NightTop else OnInk) else strong, tween(200), label = "teenText")
    Box(
        modifier.onFocusChanged { focused = it.isFocused }
            .background(fill, RoundedCornerShape(50)).border(1.5.dp, strong, RoundedCornerShape(50))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 10.dp),
    ) { BasicText(label, style = SimpleTVType.button.copy(color = text, fontSize = 15.sp)) }
}
