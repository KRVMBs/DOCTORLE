package com.example.looper

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val engine = LooperEngine()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize().background(Color(0xFF121212))) {
                    LooperScreen(engine)
                }
            }
        }
    }

    override fun onDestroy() {
        engine.stop()
        super.onDestroy()
    }
}

private enum class Panel { SETTINGS, LOOPS, MIXER, FX }

private val SIGS = listOf(4 to 4, 3 to 4, 5 to 4, 7 to 4, 6 to 8, 5 to 8, 7 to 8, 9 to 8)
private val FX_NAMES = listOf(
    "DISTORT", "LO-FI", "FLANGER", "PHASER", "FILTER", "DELAY",
    "REVERB", "RING", "TREM", "GRAIN", "VOX", "STEREO"
)
private const val FX_READY = 9   // los primeros 9 funcionan; el resto vendrá después

private val Orange = Color(0xFFFF9800)
private val Green = Color(0xFF2E7D32)
private val Red = Color(0xFFD32F2F)
private val Gray = Color(0xFF2A2A2A)
private val Btn = Color(0xFF37474F)

private fun hasHeadphones(ctx: Context): Boolean {
    val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
    }
}

@Composable
fun LooperScreen(e: LooperEngine) {
    val ctx = LocalContext.current
    var hasMic by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasMic = it }

    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(40); tick++ } }
    val frame = tick
    val phones = remember(frame / 25) { hasHeadphones(ctx) }

    var selected by remember { mutableIntStateOf(0) }
    var panel by remember { mutableStateOf<Panel?>(null) }
    var masterVol by remember { mutableFloatStateOf(1f) }

    fun needMic(action: () -> Unit) {
        if (hasMic) action() else launcher.launch(Manifest.permission.RECORD_AUDIO)
    }

    Column(
        Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // ---- Franja superior: tempo, pulsos, play y pistas ----
        val bf = e.barFrames()
        val cur = if (e.running)
            ((e.position % bf) / (bf.toDouble() / e.beats)).toInt().coerceAtMost(e.beats - 1) else -1
        Text(
            "${e.bpm} BPM  ·  ${e.beats}/${e.denom}", color = Color.White, fontSize = 18.sp,
            fontWeight = FontWeight.Bold, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            repeat(e.beats) { i ->
                Box(
                    Modifier.weight(1f).height(14.dp).clip(RoundedCornerShape(4.dp))
                        .background(if (i == cur) (if (i == 0) Orange else Color(0xFF66BB6A)) else Gray)
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BigButton(if (e.running) "■" else "▶", Modifier.weight(1.2f), height = 52.dp) {
                if (e.running) e.stop() else needMic { e.start(countIn = false) }
            }
            for (i in 0 until LooperEngine.TRACKS) {
                val st = e.trackState(i)
                val bg = when {
                    e.armedTrack == i -> Orange
                    st == 2 -> Red
                    st == 3 && e.trackMute[i] -> Color(0xFF6D6A2A)
                    st == 3 -> Green
                    else -> Gray
                }
                Box(
                    Modifier.weight(1f).height(52.dp).clip(RoundedCornerShape(10.dp)).background(bg)
                        .border(if (selected == i) 3.dp else 0.dp, Color.White, RoundedCornerShape(10.dp))
                        .clickable { selected = i },
                    contentAlignment = Alignment.Center
                ) { Text("${i + 1}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 20.sp) }
            }
        }

        // ---- Zona principal ----
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (panel) {
                null -> BigPad(
                    e, selected,
                    onTap = {
                        val st = e.trackState(selected)
                        when {
                            e.armedTrack == selected -> e.cancelArm()
                            st == 2 -> {}
                            st == 0 -> needMic { e.arm(selected, false) }
                            else -> needMic { e.arm(selected, true) }
                        }
                    },
                    onHold = { e.undo() }
                )
                Panel.SETTINGS -> SettingsPanel(e, phones)
                Panel.LOOPS -> LoopsPanel(e, selected) { selected = it }
                Panel.MIXER -> MixerPanel(e)
                Panel.FX -> FxPanel(e)
            }
        }

        // ---- Volumen ----
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("VOLUMEN", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Slider(
                value = masterVol, valueRange = 0f..1.5f,
                onValueChange = { masterVol = it; e.masterVol = it },
                modifier = Modifier.weight(1f).padding(start = 10.dp)
            )
        }

        // ---- Botonera ----
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val items = listOf("Settings" to Panel.SETTINGS, "Loops" to Panel.LOOPS, "Mixer" to Panel.MIXER, "FX" to Panel.FX)
            items.forEach { (label, p) ->
                val on = panel == p
                val color = when {
                    on -> Color(0xFF1976D2)
                    p == Panel.FX && e.fx.active -> Orange
                    else -> Btn
                }
                BigButton(label, Modifier.weight(1f), color = color) { panel = if (on) null else p }
            }
        }
    }
}

@Composable
fun BigButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = Btn,
    height: androidx.compose.ui.unit.Dp = 64.dp,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(height),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = color)
    ) { Text(text, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White) }
}

@Composable
fun BigPad(e: LooperEngine, selected: Int, onTap: () -> Unit, onHold: () -> Unit) {
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val st = e.trackState(selected)
    val armed = e.armedTrack == selected
    val bg: Color
    val title: String
    val sub: String
    when {
        armed -> { bg = Orange; title = "ARMADA"; sub = "empieza en el próximo compás" }
        st == 2 -> { bg = Red; title = "● GRABANDO"; sub = "pista ${selected + 1}" }
        st == 0 -> { bg = Color(0xFFC62828); title = "REC"; sub = "pista ${selected + 1} · ${e.trackBars[selected]} compases" }
        else -> { bg = Green; title = "OVERDUB"; sub = "pista ${selected + 1} · ${e.trackBars[selected]} compases" }
    }
    Box(
        Modifier.fillMaxSize().clip(RoundedCornerShape(24.dp)).background(bg)
            .pointerInput(selected) {
                detectTapGestures(onTap = { tap() }, onLongPress = { hold() })
            },
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, fontSize = 44.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text(sub, fontSize = 16.sp, color = Color.White.copy(alpha = 0.85f))
            Text(
                "toque: grabar / overdub   ·   mantener: deshacer",
                fontSize = 12.sp, color = Color.White.copy(alpha = 0.7f),
                modifier = Modifier.padding(top = 16.dp)
            )
        }
    }
}

@Composable
fun SettingsPanel(e: LooperEngine, phones: Boolean) {
    val locked = e.hasContent()
    var metroVol by remember { mutableFloatStateOf(e.metroVol) }
    var latency by remember { mutableFloatStateOf(e.latencyMs.toFloat()) }
    var monitor by remember { mutableStateOf(e.monitorOn) }
    val taps = remember { mutableListOf<Long>() }

    fun setBpm(v: Int) { if (!locked) e.bpm = v.coerceIn(30, 300) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton("−", Modifier.weight(1f), enabled = !locked) { setBpm(e.bpm - 1) }
            BigButton("TAP", Modifier.weight(1f), enabled = !locked) {
                val now = System.currentTimeMillis()
                if (taps.isNotEmpty() && now - taps.last() > 2000) taps.clear()
                taps.add(now)
                while (taps.size > 6) taps.removeAt(0)
                if (taps.size >= 2) {
                    val avg = (taps.last() - taps.first()) / (taps.size - 1).toDouble()
                    setBpm((60000.0 / avg).toInt())
                }
            }
            BigButton("+", Modifier.weight(1f), enabled = !locked) { setBpm(e.bpm + 1) }
        }
        if (locked) Text("Borra las pistas (Loops) para cambiar tempo o compás", color = Orange, fontSize = 12.sp)

        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SIGS.forEach { (n, d) ->
                FilterChip(
                    selected = e.beats == n && e.denom == d, enabled = !locked,
                    onClick = { e.beats = n; e.denom = d },
                    label = { Text("$n/$d") }
                )
            }
        }

        BigButton(
            if (e.metroOn) "🔔 METRÓNOMO: ENCENDIDO" else "🔕 METRÓNOMO: APAGADO",
            Modifier.fillMaxWidth(),
            color = if (e.metroOn) Green else Color(0xFF616161)
        ) { e.metroOn = !e.metroOn }
        Text("Volumen del metrónomo", color = Color.Gray, fontSize = 12.sp)
        Slider(value = metroVol, onValueChange = { metroVol = it; e.metroVol = it })

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Escucharme (monitoreo)", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = monitor, onCheckedChange = { monitor = it; e.monitorOn = it })
        }
        Text("Compensación de latencia: ${latency.toInt()} ms", color = Color.Gray, fontSize = 12.sp)
        Slider(value = latency, valueRange = 0f..300f, onValueChange = { latency = it; e.latencyMs = it.toInt() })

        Text("Nivel de entrada", color = Color.Gray, fontSize = 12.sp)
        LinearProgressIndicator(
            progress = { e.inputLevel.coerceIn(0f, 1f) },
            color = if (e.inputLevel > 0.95f) Red else Color(0xFF66BB6A),
            modifier = Modifier.fillMaxWidth().height(10.dp)
        )
        if (!phones) Text("⚠ Conecta audífonos para evitar acoples", color = Orange)
        e.error?.let { Text(it, color = Red) }
    }
}

@Composable
fun LoopsPanel(e: LooperEngine, selected: Int, onSelect: (Int) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        for (i in 0 until LooperEngine.TRACKS) {
            val st = e.trackState(i)
            val canEdit = st == 0 && e.armedTrack != i
            val label = when {
                e.armedTrack == i -> "armada"
                st == 2 -> "grabando"
                st == 3 && e.trackMute[i] -> "muteada"
                st == 3 -> "sonando"
                else -> "vacía"
            }
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Gray)
                    .border(if (selected == i) 2.dp else 0.dp, Color.White, RoundedCornerShape(12.dp))
                    .clickable { onSelect(i) }.padding(10.dp)
            ) {
                Text("PISTA ${i + 1} · $label", color = Color.White, fontWeight = FontWeight.Bold)
                Text("Duración en compases", color = Color.Gray, fontSize = 11.sp)
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(1, 2, 4, 8).forEach { b ->
                        val on = e.trackBars[i] == b
                        Box(
                            Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(8.dp))
                                .background(if (on) Color.White else Color(0xFF444444))
                                .clickable(enabled = canEdit) { e.setTrackBars(i, b) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "$b", fontWeight = FontWeight.Bold, fontSize = 16.sp,
                                color = if (on) Color.Black else if (canEdit) Color.White else Color.Gray
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BigButton(
                        if (e.trackMute[i]) "SONIDO" else "MUTE", Modifier.weight(1f), height = 44.dp
                    ) { e.trackMute[i] = !e.trackMute[i] }
                    BigButton("BORRAR", Modifier.weight(1f), height = 44.dp) { e.clear(i) }
                }
            }
        }
        BigButton("BORRAR TODO", Modifier.fillMaxWidth(), color = Red) { e.clearAll() }
    }
}

@Composable
fun MixerPanel(e: LooperEngine) {
    val vols = remember { mutableStateListOf<Float>().apply { addAll(e.trackVol.toList()) } }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for (i in 0 until LooperEngine.TRACKS) {
            Text("Pista ${i + 1}", color = Color.White, fontWeight = FontWeight.Bold)
            Slider(value = vols[i], onValueChange = { vols[i] = it; e.trackVol[i] = it })
        }
        Text("Nivel de entrada", color = Color.Gray, fontSize = 12.sp)
        LinearProgressIndicator(
            progress = { e.inputLevel.coerceIn(0f, 1f) },
            color = if (e.inputLevel > 0.95f) Red else Color(0xFF66BB6A),
            modifier = Modifier.fillMaxWidth().height(10.dp)
        )
        Text("Nivel de salida", color = Color.Gray, fontSize = 12.sp)
        LinearProgressIndicator(
            progress = { e.outputLevel.coerceIn(0f, 1f) },
            color = if (e.outputLevel > 0.95f) Red else Color(0xFF42A5F5),
            modifier = Modifier.fillMaxWidth().height(10.dp)
        )
    }
}

@Composable
fun FxPanel(e: LooperEngine) {
    var fxIdx by remember { mutableIntStateOf(e.fx.effect) }
    var hold by remember { mutableStateOf(false) }
    var px by remember { mutableFloatStateOf(0.5f) }
    var py by remember { mutableFloatStateOf(0.5f) }
    var touching by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(14.dp))
                .background(Color(0xFFB71C1C))
                .drawBehind {
                    val w = size.width
                    val h = size.height
                    for (k in 1 until 8) {
                        drawLine(Color.White.copy(alpha = 0.12f), Offset(w * k / 8f, 0f), Offset(w * k / 8f, h))
                        drawLine(Color.White.copy(alpha = 0.12f), Offset(0f, h * k / 8f), Offset(w, h * k / 8f))
                    }
                    if (touching || e.fx.active) {
                        val cx = px * w
                        val cy = (1f - py) * h
                        drawLine(Color(0xFFFFEB3B), Offset(cx, 0f), Offset(cx, h), strokeWidth = 3f)
                        drawLine(Color(0xFFFFEB3B), Offset(0f, cy), Offset(w, cy), strokeWidth = 3f)
                        drawCircle(Color(0xFFFFEB3B), 28f, Offset(cx, cy))
                    }
                }
                .pointerInput(hold) {
                    awaitPointerEventScope {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull() ?: continue
                            if (ch.pressed) {
                                val nx = (ch.position.x / size.width).coerceIn(0f, 1f)
                                val ny = 1f - (ch.position.y / size.height).coerceIn(0f, 1f)
                                px = nx; py = ny
                                e.fx.x = nx; e.fx.y = ny
                                e.fx.active = true
                                touching = true
                            } else {
                                touching = false
                                if (!hold) e.fx.active = false
                            }
                            ch.consume()
                        }
                    }
                },
            contentAlignment = Alignment.TopStart
        ) {
            Text(
                FX_NAMES[fxIdx], color = Color.White.copy(alpha = 0.8f),
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(10.dp)
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("HOLD (el efecto sigue al soltar)", color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Switch(checked = hold, onCheckedChange = {
                hold = it
                if (!it) e.fx.active = false
            })
        }

        for (row in 0 until 3) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (col in 0 until 4) {
                    val idx = row * 4 + col
                    val ready = idx < FX_READY
                    val on = fxIdx == idx
                    Box(
                        Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(8.dp))
                            .background(if (on) Color(0xFF26C6DA) else Color(0xFF333333))
                            .clickable(enabled = ready) { fxIdx = idx; e.fx.effect = idx },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            FX_NAMES[idx], fontSize = 11.sp, fontWeight = FontWeight.Bold,
                            color = if (!ready) Color(0xFF666666) else if (on) Color.Black else Color.White
                        )
                    }
                }
            }
        }
    }
}
