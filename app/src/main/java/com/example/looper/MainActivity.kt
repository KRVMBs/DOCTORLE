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
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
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

private val SIGS = listOf(4 to 4, 3 to 4, 5 to 4, 7 to 4, 6 to 8, 5 to 8, 7 to 8, 9 to 8)
private val BARS = listOf(1, 2, 4, 8)

private val Orange = Color(0xFFFF9800)
private val Green = Color(0xFF43A047)
private val Red = Color(0xFFE53935)
private val Gray = Color(0xFF2A2A2A)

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

    // Refresco de la UI ~25 veces por segundo
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(40); tick++ } }
    val frame = tick
    val phones = remember(frame / 25) { hasHeadphones(ctx) }

    var selected by remember { mutableIntStateOf(0) }
    var bpm by remember { mutableIntStateOf(e.bpm) }
    var sigIdx by remember { mutableIntStateOf(0) }
    var bars by remember { mutableIntStateOf(e.bars) }
    var metro by remember { mutableStateOf(true) }
    var monitor by remember { mutableStateOf(true) }
    var latency by remember { mutableFloatStateOf(0f) }
    val taps = remember { mutableListOf<Long>() }

    val locked = e.hasContent()

    fun setBpm(v: Int) {
        if (locked) return
        bpm = v.coerceIn(30, 300)
        e.bpm = bpm
    }

    fun needMic(action: () -> Unit) {
        if (hasMic) action() else launcher.launch(Manifest.permission.RECORD_AUDIO)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ---- Pulsos ----
        val beatF = e.beatFrames()
        val cur = if (e.running) (e.position / beatF).toInt() % e.beats else -1
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            repeat(e.beats) { i ->
                Box(
                    Modifier.weight(1f).height(26.dp).clip(RoundedCornerShape(6.dp))
                        .background(if (i == cur) (if (i == 0) Orange else Green) else Gray)
                )
            }
        }

        // ---- BPM ----
        Text(
            "$bpm", fontSize = 84.sp, fontWeight = FontWeight.Bold, color = Color.White,
            modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Text(
            "${e.beats}/${e.denom}  ·  ${e.bars} compás(es)  ·  BPM",
            color = Color.Gray, modifier = Modifier.fillMaxWidth(),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton("−", Modifier.weight(1f), enabled = !locked) { setBpm(bpm - 1) }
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
            BigButton("+", Modifier.weight(1f), enabled = !locked) { setBpm(bpm + 1) }
        }
        if (locked) Text("Borra las pistas para cambiar tempo o compás", color = Orange, fontSize = 12.sp)

        // ---- Compás y duración ----
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SIGS.forEachIndexed { i, (n, d) ->
                FilterChip(selected = sigIdx == i, enabled = !locked, onClick = {
                    sigIdx = i; e.beats = n; e.denom = d
                }, label = { Text("$n/$d") })
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BARS.forEach { b ->
                FilterChip(selected = bars == b, enabled = !locked, onClick = {
                    bars = b; e.bars = b
                }, label = { Text("$b comp.") })
            }
        }

        // ---- Pistas ----
        for (row in 0 until 2) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (col in 0 until 2) {
                    val i = row * 2 + col
                    TrackPad(e, i, selected == i, Modifier.weight(1f)) { selected = i }
                }
            }
        }

        // ---- Transporte ----
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton(if (e.running) "■ STOP" else "▶ PLAY", Modifier.weight(1f)) {
                if (e.running) e.stop() else needMic { e.start(countIn = false) }
            }
            BigButton("● REC", Modifier.weight(1f), color = Red) {
                needMic { if (e.armedTrack == selected) e.cancelArm() else e.arm(selected, false) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton("OVERDUB", Modifier.weight(1f), color = Orange) {
                needMic { e.arm(selected, true) }
            }
            BigButton("UNDO", Modifier.weight(1f)) { e.undo() }
            BigButton("BORRAR TODO", Modifier.weight(1f)) { e.clearAll() }
        }

        // ---- Nivel y ajustes ----
        Text("Nivel de entrada", color = Color.Gray, fontSize = 12.sp)
        LinearProgressIndicator(
            progress = { e.inputLevel.coerceIn(0f, 1f) },
            color = if (e.inputLevel > 0.95f) Red else Green,
            modifier = Modifier.fillMaxWidth().height(10.dp)
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Metrónomo", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = metro, onCheckedChange = { metro = it; e.metroOn = it })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Escucharme (monitoreo)", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = monitor, onCheckedChange = { monitor = it; e.monitorOn = it })
        }
        Text("Compensación de latencia: ${latency.toInt()} ms", color = Color.Gray, fontSize = 12.sp)
        Slider(value = latency, valueRange = 0f..300f, onValueChange = {
            latency = it; e.latencyMs = it.toInt()
        })

        if (!phones) Text("⚠ Conecta audífonos para evitar acoples", color = Orange)
        e.error?.let { Text(it, color = Red) }
    }
}

@Composable
fun BigButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = Color(0xFF37474F),
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(64.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = color)
    ) { Text(text, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White) }
}

@Composable
fun TrackPad(e: LooperEngine, i: Int, selected: Boolean, modifier: Modifier, onSelect: () -> Unit) {
    val st = e.trackState(i)
    val armed = e.armedTrack == i
    val muted = e.trackMute[i]
    val bg = when {
        armed -> Orange
        st == 2 -> Red
        st == 3 && muted -> Color(0xFF6D6A2A)
        st == 3 -> Green
        else -> Gray
    }
    val label = when {
        armed -> "ARMADA"
        st == 2 -> "GRABANDO"
        st == 3 && muted -> "MUTE"
        st == 3 -> "SONANDO"
        else -> "VACÍA"
    }
    var vol by remember { mutableFloatStateOf(1f) }

    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .border(if (selected) 3.dp else 0.dp, Color.White, RoundedCornerShape(14.dp))
            .clickable { onSelect() }
            .padding(10.dp)
    ) {
        Text("PISTA ${i + 1}", fontWeight = FontWeight.Bold, color = Color.White)
        Text(label, color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
        Slider(value = vol, onValueChange = { vol = it; e.trackVol[i] = it })
        Row {
            TextButton(onClick = { e.trackMute[i] = !e.trackMute[i] }) { Text("MUTE", color = Color.White) }
            TextButton(onClick = { e.clear(i) }) { Text("✕", color = Color.White) }
        }
    }
}
