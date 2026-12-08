package com.example.looper

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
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
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val engine by lazy { LooperEngine(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                var splash by remember { mutableStateOf(true) }
                Box(Modifier.fillMaxSize().background(Color(0xFF121212)).systemBarsPadding()) {
                    LooperScreen(engine)
                    if (splash) Splash { splash = false }
                }
            }
        }
    }

    override fun onDestroy() {
        engine.stop()
        super.onDestroy()
    }
}

/** Pantalla de bienvenida: se desvanece sola o al tocarla. */
@Composable
fun Splash(onDone: () -> Unit) {
    var fade by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(Unit) {
        delay(3000)
        while (fade > 0f) {
            fade = (fade - 0.05f).coerceAtLeast(0f)
            delay(20)
        }
        onDone()
    }
    Box(
        Modifier.fillMaxSize().alpha(fade).background(Color(0xFF121212)).clickable { onDone() },
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("LOOPER", fontSize = 46.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))
            Text("Creada en Claude por Doctor Le", fontSize = 17.sp, color = Color.White)
            Text("Chile 🇨🇱", fontSize = 14.sp, color = Color.Gray)
            Text("versión 11", fontSize = 12.sp, color = Color(0xFF666666), modifier = Modifier.padding(top = 18.dp))
        }
    }
}

private enum class Panel { SETTINGS, LOOPS, MIXER, FX, FILES }

/** Estado compartido de exportaciones y sesiones guardadas. */
class ExportUi {
    var msg by mutableStateOf("")
    var uri by mutableStateOf<Uri?>(null)
    var busy by mutableStateOf(false)
    var pending by mutableStateOf<File?>(null)
    var refresh by mutableIntStateOf(0)
}

private val SIGS = listOf(4 to 4, 3 to 4, 5 to 4, 7 to 4, 6 to 8, 5 to 8, 7 to 8, 9 to 8)
private val FX_NAMES = listOf(
    "DISTORT", "LO-FI", "FLANGER", "PHASER", "FILTER", "DELAY",
    "REVERB", "RING", "TREM", "PITCH", "VOX", "STEREO"
)
private const val FX_READY = 10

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
    LaunchedEffect(selected) { e.metroTrack = selected }
    var masterVol by remember { mutableFloatStateOf(1f) }
    val exportUi = remember { ExportUi() }
    val player = remember { PreviewPlayer() }
    DisposableEffect(Unit) { onDispose { player.stop() } }

    fun needMic(action: () -> Unit) {
        if (hasMic) action() else launcher.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun toggleSession() {
        if (e.sessionActive) {
            val f = e.stopSession()
            if (f == null) {
                exportUi.msg = "La sesión estaba vacía: no se guardó nada."
                return
            }
            exportUi.pending = f
            exportUi.msg = "Sesión grabada. Escúchala y decide si la guardas."
            panel = Panel.FILES
        } else if (!exportUi.busy) {
            if (exportUi.pending != null) {
                exportUi.msg = "Primero guarda o descarta la sesión anterior (botón Archivos)."
                panel = Panel.FILES
                return
            }
            needMic {
                e.start(countIn = false)
                e.startSession(File(ctx.cacheDir, "sesion_${System.currentTimeMillis()}.wav"))
                exportUi.msg = ""
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().padding(10.dp)) {
        val landscape = maxWidth > maxHeight
        val compact = landscape || maxHeight < 560.dp
        val btnH = if (compact) 50.dp else 64.dp

        @Composable
        fun Top() {
            val bf = e.barFrames()
            val cur = if (e.running)
                ((e.position % bf) / (bf.toDouble() / e.beats)).toInt().coerceAtMost(e.beats - 1) else -1
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (e.sessionActive) {
                    val sec = e.sessionSeconds
                    Text(
                        "● REC SESIÓN ${sec / 60}:${(sec % 60).toString().padStart(2, '0')}  ·  toca aquí para detener y guardar",
                        color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Red)
                            .clickable { toggleSession() }.padding(8.dp)
                    )
                }
                Text(
                    "${e.bpm} BPM  ·  ${e.beats}/${e.denom}", color = Color.White, fontSize = 18.sp,
                    fontWeight = FontWeight.Bold, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    repeat(e.beats) { i ->
                        Box(
                            Modifier.weight(1f).height(12.dp).clip(RoundedCornerShape(4.dp))
                                .background(if (i == cur) (if (i == 0) Orange else Color(0xFF66BB6A)) else Gray)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    BigButton(if (e.running) "■" else "▶", Modifier.weight(1.3f), height = 48.dp) {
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
                            Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(8.dp)).background(bg)
                                .border(if (selected == i) 3.dp else 0.dp, Color.White, RoundedCornerShape(8.dp))
                                .clickable { selected = i },
                            contentAlignment = Alignment.Center
                        ) { Text("${i + 1}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp) }
                    }
                }
            }
        }

        @Composable
        fun Main() {
            when (panel) {
                null -> BigPad(
                    e, selected, small = compact,
                    onTap = {
                        val st = e.trackState(selected)
                        when {
                            e.armedTrack == selected -> e.cancelArm()
                            st == 2 -> e.requestStop()
                            st == 0 -> needMic { e.arm(selected, false) }
                            else -> needMic { e.arm(selected, true) }
                        }
                    },
                    onHold = { e.undo() }
                )
                Panel.SETTINGS -> SettingsPanel(e, phones) { act -> needMic(act) }
                Panel.LOOPS -> LoopsPanel(e, selected, exportUi, { toggleSession() }) { selected = it }
                Panel.MIXER -> MixerPanel(e)
                Panel.FX -> FxPanel(e, selected, compact)
                Panel.FILES -> FilesPanel(e, exportUi, player)
            }
        }

        @Composable
        fun Vol() {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("VOLUMEN", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Slider(
                    value = masterVol, valueRange = 0f..1.5f,
                    onValueChange = { masterVol = it; e.masterVol = it },
                    modifier = Modifier.weight(1f).padding(start = 10.dp)
                )
            }
        }

        @Composable
        fun Buttons() {
            val anyFx = e.fxMaster.active || e.fxMic.active || e.fxTrack.any { it.active }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val items = listOf("Settings" to Panel.SETTINGS, "Loops" to Panel.LOOPS, "Mixer" to Panel.MIXER, "FX" to Panel.FX, "Archivos" to Panel.FILES)
                items.forEach { (label, p) ->
                    val on = panel == p
                    val color = when {
                        on -> Color(0xFF1976D2)
                        p == Panel.FX && anyFx -> Orange
                        else -> Btn
                    }
                    BigButton(label, Modifier.weight(1f), color = color, height = btnH, fontSize = 11.sp) { panel = if (on) null else p }
                }
            }
        }

        if (landscape) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Top()
                    Spacer(Modifier.weight(1f))
                    Vol()
                    Buttons()
                }
                Box(Modifier.weight(1.4f).fillMaxHeight()) { Main() }
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Top()
                Box(Modifier.weight(1f).fillMaxWidth()) { Main() }
                Vol()
                Buttons()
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
    height: Dp = 64.dp,
    fontSize: androidx.compose.ui.unit.TextUnit = 14.sp,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(height),
        shape = RoundedCornerShape(12.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
        colors = ButtonDefaults.buttonColors(containerColor = color)
    ) { Text(text, fontWeight = FontWeight.Bold, fontSize = fontSize, color = Color.White, textAlign = TextAlign.Center) }
}

@Composable
fun BigPad(e: LooperEngine, selected: Int, small: Boolean, onTap: () -> Unit, onHold: () -> Unit) {
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val st = e.trackState(selected)
    val armed = e.armedTrack == selected
    val bg: Color
    val title: String
    val sub: String
    when {
        armed -> { bg = Orange; title = "ARMADA"; sub = "empieza en el próximo compás" }
        st == 2 -> {
            bg = Red
            title = if (e.stopPending) "CERRANDO…" else "■ STOP"
            sub = if (e.stopPending) "termina al final del compás" else "grabando · compás ${e.recBar} · toca para cerrar"
        }
        st == 0 -> {
            bg = Color(0xFFC62828); title = "REC"
            sub = "pista ${selected + 1} · ${e.trackBeats[selected]}/${e.trackDenom[selected]} · " + (if (e.trackBars[selected] == 0) "duración LIBRE" else "${e.trackBars[selected]} compases")
        }
        else -> {
            bg = Green; title = "OVERDUB"
            sub = "pista ${selected + 1} · ${e.trackBeats[selected]}/${e.trackDenom[selected]} · ${e.trackLenF[selected] / e.barFramesOf(selected)} compases"
        }
    }
    Box(
        Modifier.fillMaxSize().clip(RoundedCornerShape(24.dp)).background(bg)
            .pointerInput(selected) {
                detectTapGestures(onTap = { tap() }, onLongPress = { hold() })
            },
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, fontSize = if (small) 32.sp else 44.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text(sub, fontSize = 16.sp, color = Color.White.copy(alpha = 0.85f))
            Text(
                "toque: grabar · STOP · overdub   ·   mantener: deshacer",
                fontSize = 12.sp, color = Color.White.copy(alpha = 0.7f), textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 12.dp, start = 12.dp, end = 12.dp)
            )
        }
    }
}

@Composable
fun SettingsPanel(e: LooperEngine, phones: Boolean, needMic: (() -> Unit) -> Unit) {
    val locked = e.hasContent()
    var metroVol by remember { mutableFloatStateOf(e.metroVol) }
    var monitor by remember { mutableStateOf(e.monitorOn) }
    var nrOn by remember { mutableStateOf(e.noiseOn) }
    var nrThr by remember { mutableFloatStateOf(e.noiseThr) }
    var stopSync by remember { mutableStateOf(e.stopSync) }
    var gain by remember { mutableFloatStateOf(e.inputGain) }
    val taps = remember { mutableListOf<Long>() }

    fun setBpm(v: Int) { if (!locked) e.bpm = v.coerceIn(30, 300) }
    fun nudge(d: Int) { e.latencyMs = (e.latencyMs + d).coerceIn(0, 300) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("TEMPO", color = Color.White, fontWeight = FontWeight.Bold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BigButton("−", Modifier.weight(1f), enabled = !locked, height = 56.dp) { setBpm(e.bpm - 1) }
            BigButton("TAP", Modifier.weight(1f), enabled = !locked, height = 56.dp) {
                val now = System.currentTimeMillis()
                if (taps.isNotEmpty() && now - taps.last() > 2000) taps.clear()
                taps.add(now)
                while (taps.size > 6) taps.removeAt(0)
                if (taps.size >= 2) {
                    val avg = (taps.last() - taps.first()) / (taps.size - 1).toDouble()
                    setBpm((60000.0 / avg).toInt())
                }
            }
            BigButton("+", Modifier.weight(1f), enabled = !locked, height = 56.dp) { setBpm(e.bpm + 1) }
        }
        if (locked) Text("Borra las pistas (Loops) para cambiar tempo o compás", color = Orange, fontSize = 12.sp)

        Text(
            "El compás (4/4, 7/8, etc.) se elige en cada pista, en el botón Loops. El metrónomo sigue el compás de la pista seleccionada.",
            color = Color.Gray, fontSize = 12.sp
        )

        BigButton(
            if (e.metroOn) "🔔 METRÓNOMO: ENCENDIDO" else "🔕 METRÓNOMO: APAGADO",
            Modifier.fillMaxWidth(),
            color = if (e.metroOn) Green else Color(0xFF616161),
            height = 56.dp
        ) { e.metroOn = !e.metroOn }
        Text("Volumen del metrónomo", color = Color.Gray, fontSize = 12.sp)
        Slider(value = metroVol, onValueChange = { metroVol = it; e.metroVol = it })

        Text("GRABACIÓN", color = Color.White, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("STOP sincronizado (cierra al terminar el compás)", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = stopSync, onCheckedChange = { stopSync = it; e.stopSync = it })
        }
        Text(
            "Apagado = STOP inmediato: corta justo cuando pulsas y el resto del compás queda en silencio. Las pistas en modo LIBRE duran lo que grabes, en compases enteros.",
            color = Color.Gray, fontSize = 12.sp
        )
        Text("MICRÓFONO", color = Color.White, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Escucharme (monitoreo)", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = monitor, onCheckedChange = { monitor = it; e.monitorOn = it })
        }
        Text(
            "Si al tocar oyes un eco o retraso en tus audífonos, apaga el monitoreo: es el retraso del micrófono del teléfono.",
            color = Color.Gray, fontSize = 12.sp
        )
        Text("Ganancia del micrófono: ${"%.1f".format(gain)}x", color = Color.White)
        Slider(value = gain, valueRange = 0.5f..8f, onValueChange = { gain = it; e.inputGain = it })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Reducir ruido del micrófono", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = nrOn, onCheckedChange = { nrOn = it; e.noiseOn = it })
        }
        if (nrOn) {
            Text(
                "Sube la sensibilidad hasta que el ruido de fondo desaparezca cuando no tocas. Si te corta el sonido, bájala.",
                color = Color.Gray, fontSize = 12.sp
            )
            Slider(value = nrThr, valueRange = 0.003f..0.15f, onValueChange = { nrThr = it; e.noiseThr = it })
        }
        Text("Nivel de entrada", color = Color.Gray, fontSize = 12.sp)
        LinearProgressIndicator(
            progress = { e.inputLevel.coerceIn(0f, 1f) },
            color = if (e.inputLevel > 0.95f) Red else Color(0xFF66BB6A),
            modifier = Modifier.fillMaxWidth().height(10.dp)
        )

        Text("CALIBRACIÓN (2 BEEPS)", color = Color.White, fontWeight = FontWeight.Bold)
        Text(
            "1) Sube el volumen y pega un audífono al micrófono del teléfono.\n" +
                "2) Pulsa MEDIR: suenan 2 beeps (se repiten 4 veces).\n" +
                "3) Abajo, azul = los beeps y rojo = lo que oyó el micrófono. Arrastra el dedo hacia los lados sobre el dibujo, o usa los botones, hasta que la barra de abajo se ponga VERDE.\n" +
                "4) Vuelve a calibrar si cambias de audífonos.",
            color = Color.Gray, fontSize = 12.sp
        )
        BigButton(
            if (e.calState == 1) "MIDIENDO…  ${e.calProgress}/4" else "MEDIR CON 2 BEEPS",
            Modifier.fillMaxWidth(), enabled = e.calState != 1, color = Color(0xFF1976D2), height = 56.dp
        ) { needMic { e.calibrate() } }
        CalibrationView(e)
        Text("Latencia aplicada: ${e.latencyMs} ms", color = Color.White)
        Slider(value = e.latencyMs.toFloat(), valueRange = 0f..300f, onValueChange = { e.latencyMs = it.toInt() })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BigButton("−10", Modifier.weight(1f), height = 48.dp) { nudge(-10) }
            BigButton("−1", Modifier.weight(1f), height = 48.dp) { nudge(-1) }
            BigButton("+1", Modifier.weight(1f), height = 48.dp) { nudge(1) }
            BigButton("+10", Modifier.weight(1f), height = 48.dp) { nudge(10) }
        }
        Text(
            "Audio: ${e.sr} Hz · ráfaga ${e.burst} · buffer ${e.diagBufFrames} (${e.diagBufFrames * 1000 / e.sr} ms) · cortes: ${e.diagUnder}",
            color = Color.Gray, fontSize = 11.sp
        )

        Text("Looper · versión 11 · Creada en Claude por Doctor Le · Chile", color = Color(0xFF666666), fontSize = 11.sp)
        if (!phones) Text("⚠ Conecta audífonos para evitar acoples", color = Orange)
        e.error?.let { Text(it, color = Red) }
    }
}

private fun segments(env: FloatArray, thr: Float): List<IntArray> {
    val out = ArrayList<IntArray>()
    var st = -1
    for (i in env.indices) {
        if (env[i] >= thr) { if (st < 0) st = i }
        else if (st >= 0) { out.add(intArrayOf(st, i)); st = -1 }
    }
    if (st >= 0) out.add(intArrayOf(st, env.size))
    return out
}

/** Azul = beeps de referencia, rojo = lo que oyó el micrófono, abajo = superposición (verde si coincide). */
@Composable
fun CalibrationView(e: LooperEngine) {
    val range = 520f
    var acc by remember { mutableFloatStateOf(0f) }
    val env = e.calEnv
    val lat = e.latencyMs
    val onset = e.calOnsetMs
    val has = env.isNotEmpty()
    val err = if (onset >= 0) onset - lat else null
    val aligned = err != null && abs(err) <= 1

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF1E1E1E))
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { change, dx ->
                        change.consume()
                        acc += -dx * range / size.width
                        val d = acc.toInt()
                        if (d != 0) {
                            e.latencyMs = (e.latencyMs + d).coerceIn(0, 300)
                            acc -= d
                        }
                    }
                }
                .drawBehind {
                    val w = size.width
                    val h = size.height
                    val rowH = h / 3f
                    fun px(ms: Float) = ms / range * w
                    val blue = Color(0xFF1EB4D8)
                    val red = Color(0xFFFF3D1F)
                    val refs = listOf(0f to 60f, 120f to 180f)
                    val segs = if (has) segments(env, 0.4f) else emptyList()

                    for ((a, b) in refs)
                        drawRect(blue, Offset(px(a), 6f), Size(px(b) - px(a), rowH - 12f))

                    for (sg in segs) {
                        val a = sg[0] - lat.toFloat()
                        val b = sg[1] - lat.toFloat()
                        drawRect(red, Offset(px(a), rowH + 6f), Size(px(b) - px(a), rowH - 12f))
                    }

                    val y3 = 2 * rowH + 6f
                    val h3 = rowH - 12f
                    if (aligned) {
                        for ((a, b) in refs)
                            drawRect(Color(0xFF7ED321), Offset(px(a), y3), Size(px(b) - px(a), h3))
                    } else {
                        for ((a, b) in refs)
                            drawRect(blue, Offset(px(a), y3), Size(px(b) - px(a), h3))
                        for (sg in segs) {
                            val a = sg[0] - lat.toFloat()
                            val b = sg[1] - lat.toFloat()
                            drawRect(red.copy(alpha = 0.6f), Offset(px(a), y3), Size(px(b) - px(a), h3))
                            for ((ra, rb) in refs) {
                                val ia = max(a, ra)
                                val ib = min(b, rb)
                                if (ib > ia)
                                    drawRect(Color(0xFFFF7F50), Offset(px(ia), y3), Size(px(ib) - px(ia), h3))
                            }
                        }
                    }
                }
        )
        val msg = when {
            e.calState == 1 -> "Midiendo…"
            !has -> "Todavía no hay captura. Pulsa MEDIR."
            aligned -> "✔ Alineado: lo que oyes y lo que graba coinciden."
            err != null && err > 0 -> "Falta ${err} ms: sube la latencia."
            err != null -> "Sobran ${-err} ms: baja la latencia."
            else -> "Arrastra hasta que las barras coincidan."
        }
        Text(msg, color = if (aligned) Color(0xFF7ED321) else Orange, fontSize = 13.sp)
    }
}

@Composable
fun LoopsPanel(e: LooperEngine, selected: Int, ui: ExportUi, onToggleSession: () -> Unit, onSelect: (Int) -> Unit) {
    val ctx = LocalContext.current
    var repeats by remember { mutableIntStateOf(1) }
    var clickInc by remember { mutableStateOf(e.sessionClick) }

    // modo: 0 = mezcla, 1 = pista seleccionada, 2 = todas por separado
    fun runExport(mode: Int) {
        if (ui.busy) return
        ui.busy = true
        ui.msg = "Exportando…"
        ui.uri = null
        val sel = selected
        val reps = repeats
        Thread {
            try {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val base = "Looper_${e.bpm}bpm_$stamp"
                val saved = ArrayList<Exporter.Saved>()
                val jobs: List<Pair<Int?, String>> = when (mode) {
                    0 -> listOf(null to "${base}_mezcla.wav")
                    1 -> listOf(sel to "${base}_pista${sel + 1}.wav")
                    else -> (0 until LooperEngine.TRACKS).filter { e.trackState(it) == 3 }
                        .map { it to "${base}_pista${it + 1}.wav" }
                }
                for ((only, name) in jobs) {
                    val pcm = e.render(only, reps)
                    if (pcm == null) {
                        ui.msg = "No hay nada para exportar, o hay una grabación en curso."
                        ui.busy = false
                        return@Thread
                    }
                    saved.add(Exporter.save(ctx, name, Exporter.wavBytes(pcm, e.sr)))
                }
                if (saved.isEmpty()) {
                    ui.msg = "No hay pistas grabadas para exportar."
                } else {
                    ui.uri = saved.last().uri
                    ui.msg = "✔ Guardado en ${saved.last().where}" +
                        if (saved.size > 1) " (+${saved.size - 1} más)" else ""
                }
            } catch (ex: Exception) {
                ui.msg = "Error al exportar: ${ex.message}"
            }
            ui.busy = false
        }.start()
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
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
                    .clickable { onSelect(i) }.padding(8.dp)
            ) {
                val lenTxt = if (e.trackLenF[i] > 0) "${e.trackLenF[i] / e.barFramesOf(i)} comp."
                    else if (e.trackBars[i] == 0) "libre" else "${e.trackBars[i]} comp."
                Text(
                    "PISTA ${i + 1} · $label · $lenTxt · ${e.trackBeats[i]}/${e.trackDenom[i]}",
                    color = Color.White, fontWeight = FontWeight.Bold
                )
                Text("Compás del metrónomo de esta pista", color = Color.Gray, fontSize = 11.sp)
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SIGS.forEach { (n, d) ->
                        val on = e.trackBeats[i] == n && e.trackDenom[i] == d
                        Box(
                            Modifier.height(34.dp).clip(RoundedCornerShape(8.dp))
                                .background(if (on) Color.White else Color(0xFF444444))
                                .clickable(enabled = canEdit) { e.setTrackSignature(i, n, d) }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "$n/$d", fontWeight = FontWeight.Bold, fontSize = 13.sp,
                                color = if (on) Color.Black else if (canEdit) Color.White else Color.Gray
                            )
                        }
                    }
                }
                Text(
                    if (st == 3) "Duración en compases (si cambias, se corta o se repite el audio)"
                    else "Duración en compases",
                    color = Color.Gray, fontSize = 11.sp
                )
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val recorded = st == 3
                    val realBars = if (recorded) e.trackLenF[i] / e.barFramesOf(i) else -1
                    listOf(0, 1, 2, 4, 8).forEach { b ->
                        val on = if (recorded) realBars == b else e.trackBars[i] == b
                        val enabled = st != 2 && e.armedTrack != i && !(recorded && b == 0)
                        Box(
                            Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(8.dp))
                                .background(if (on) Color.White else Color(0xFF444444))
                                .clickable(enabled = enabled) {
                                    if (recorded) e.resizeTrack(i, b) else e.setTrackBars(i, b)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (b == 0) "LIBRE" else "$b", fontWeight = FontWeight.Bold,
                                fontSize = if (b == 0) 11.sp else 15.sp,
                                color = if (on) Color.Black else if (enabled) Color.White else Color.Gray
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BigButton(
                        if (e.trackMute[i]) "SONIDO" else "MUTE", Modifier.weight(1f), height = 42.dp
                    ) { e.trackMute[i] = !e.trackMute[i] }
                    BigButton("BORRAR", Modifier.weight(1f), height = 42.dp) { e.clear(i) }
                }
            }
        }
        Text("GRABAR SESIÓN EN VIVO", color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        Text(
            "Graba en un WAV todo lo que suena, incluidos los efectos que tocas con el pad FX. Se va escribiendo en el teléfono mientras tocas. Al detenerla (aquí o en el aviso rojo de arriba) podrás escucharla y decidir si la guardas, en el botón Archivos.",
            color = Color.Gray, fontSize = 12.sp
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Incluir el metrónomo", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = clickInc, onCheckedChange = { clickInc = it; e.sessionClick = it })
        }
        BigButton(
            if (e.sessionActive) "■ DETENER Y GUARDAR" else "● GRABAR SESIÓN",
            Modifier.fillMaxWidth(), enabled = !ui.busy,
            color = if (e.sessionActive) Red else Color(0xFFC62828), height = 56.dp
        ) { onToggleSession() }

        Text("EXPORTAR A WAV", color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        Text(
            "Mezcla de las pistas grabadas (volumen y mute incluidos). No incluye los efectos que tocas en vivo: para eso usa GRABAR SESIÓN.",
            color = Color.Gray, fontSize = 12.sp
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(1, 2, 4).forEach { r ->
                val on = repeats == r
                Box(
                    Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(8.dp))
                        .background(if (on) Color.White else Color(0xFF444444))
                        .clickable { repeats = r },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (r == 1) "1 vuelta" else "$r vueltas", fontWeight = FontWeight.Bold, fontSize = 13.sp,
                        color = if (on) Color.Black else Color.White
                    )
                }
            }
        }
        BigButton("EXPORTAR MEZCLA", Modifier.fillMaxWidth(), enabled = !ui.busy, color = Color(0xFF1976D2), height = 52.dp) { runExport(0) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BigButton("PISTA ${selected + 1}", Modifier.weight(1f), enabled = !ui.busy, height = 48.dp) { runExport(1) }
            BigButton("TODAS POR SEPARADO", Modifier.weight(1f), enabled = !ui.busy, height = 48.dp) { runExport(2) }
        }
        if (ui.msg.isNotEmpty()) Text(ui.msg, color = if (ui.msg.startsWith("✔")) Color(0xFF66BB6A) else Orange, fontSize = 13.sp)
        val shareUri = ui.uri
        if (shareUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            BigButton("COMPARTIR", Modifier.fillMaxWidth(), height = 48.dp) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "audio/wav"
                    putExtra(Intent.EXTRA_STREAM, shareUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ctx.startActivity(Intent.createChooser(send, "Compartir audio"))
            }
        }

        BigButton("BORRAR TODO", Modifier.fillMaxWidth(), color = Red, height = 52.dp) { e.clearAll() }
    }
}

@Composable
fun MixerPanel(e: LooperEngine) {
    val vols = remember { mutableStateListOf<Float>().apply { addAll(e.trackVol.toList()) } }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(2.dp)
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
        Text("Nivel de salida", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        LinearProgressIndicator(
            progress = { e.outputLevel.coerceIn(0f, 1f) },
            color = if (e.outputLevel > 0.95f) Red else Color(0xFF42A5F5),
            modifier = Modifier.fillMaxWidth().height(10.dp)
        )
    }
}

@Composable
fun FxPanel(e: LooperEngine, selected: Int, compact: Boolean) {
    // 0 = micrófono, 1 = loop (pista seleccionada), 2 = master
    var target by remember { mutableIntStateOf(2) }
    val fx = when (target) {
        0 -> e.fxMic
        1 -> e.fxTrack[selected]
        else -> e.fxMaster
    }
    var fxIdx by remember(target, selected) { mutableIntStateOf(fx.effect) }
    var hold by remember(target, selected) { mutableStateOf(fx.active) }
    var px by remember(target, selected) { mutableFloatStateOf(fx.x) }
    var py by remember(target, selected) { mutableFloatStateOf(fx.y) }
    var touching by remember { mutableStateOf(false) }

    val cols = if (compact) 6 else 4
    val rows = 12 / cols
    val cellH = if (compact) 38.dp else 46.dp

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val names = listOf("🎤 MIC", "🔁 LOOP ${selected + 1}", "🎧 MASTER")
            val actives = listOf(e.fxMic.active, e.fxTrack[selected].active, e.fxMaster.active)
            names.forEachIndexed { i, n ->
                BigButton(
                    n, Modifier.weight(1f), height = 44.dp,
                    color = when {
                        target == i -> Color(0xFF1976D2)
                        actives[i] -> Orange
                        else -> Btn
                    }
                ) { target = i }
            }
        }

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
                    if (touching || fx.active) {
                        val cx = px * w
                        val cy = (1f - py) * h
                        drawLine(Color(0xFFFFEB3B), Offset(cx, 0f), Offset(cx, h), strokeWidth = 3f)
                        drawLine(Color(0xFFFFEB3B), Offset(0f, cy), Offset(w, cy), strokeWidth = 3f)
                        drawCircle(Color(0xFFFFEB3B), 28f, Offset(cx, cy))
                    }
                }
                .pointerInput(hold, fx) {
                    awaitPointerEventScope {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull() ?: continue
                            if (ch.pressed) {
                                val nx = (ch.position.x / size.width).coerceIn(0f, 1f)
                                val ny = 1f - (ch.position.y / size.height).coerceIn(0f, 1f)
                                px = nx; py = ny
                                fx.x = nx; fx.y = ny
                                fx.active = true
                                touching = true
                            } else {
                                touching = false
                                if (!hold) fx.active = false
                            }
                            ch.consume()
                        }
                    }
                },
            contentAlignment = Alignment.TopStart
        ) {
            Text(
                FX_NAMES[fxIdx] + (if (fxIdx == 9) "   ${((px - 0.5f) * 24f).roundToInt()} semitonos" else ""),
                color = Color.White.copy(alpha = 0.8f),
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(10.dp)
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("HOLD (el efecto sigue al soltar)", color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Switch(checked = hold, onCheckedChange = {
                hold = it
                if (!it) fx.active = false
            })
        }

        for (row in 0 until rows) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (col in 0 until cols) {
                    val idx = row * cols + col
                    val ready = idx < FX_READY
                    val on = fxIdx == idx
                    Box(
                        Modifier.weight(1f).height(cellH).clip(RoundedCornerShape(8.dp))
                            .background(if (on) Color(0xFF26C6DA) else Color(0xFF333333))
                            .clickable(enabled = ready) { fxIdx = idx; fx.effect = idx },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            FX_NAMES[idx], fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                            color = if (!ready) Color(0xFF666666) else if (on) Color.Black else Color.White
                        )
                    }
                }
            }
        }
    }
}


@Composable
fun FilesPanel(e: LooperEngine, ui: ExportUi, player: PreviewPlayer) {
    val ctx = LocalContext.current
    val sessions = remember(ui.refresh) { Library.sessions(ctx) }
    val projects = remember(ui.refresh) { Library.projects(ctx) }
    val shareUri = ui.uri

    fun fmt(sec: Int) = "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (ui.msg.isNotEmpty())
            Text(ui.msg, color = if (ui.msg.startsWith("✔")) Color(0xFF66BB6A) else Orange, fontSize = 13.sp)

        // ---- Sesión recién grabada ----
        val pend = ui.pending
        if (pend != null) {
            val playing = player.playingPath == pend.absolutePath
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Gray).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("SESIÓN GRABADA · ${fmt(Library.wavSeconds(pend))}", color = Color.White, fontWeight = FontWeight.Bold)
                Text("Escúchala y decide si la guardas.", color = Color.Gray, fontSize = 12.sp)
                BigButton(
                    if (playing) "■ PARAR" else "▶ ESCUCHAR", Modifier.fillMaxWidth(),
                    color = Color(0xFF1976D2), height = 52.dp
                ) { player.toggle(pend.absolutePath) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BigButton("GUARDAR", Modifier.weight(1f), enabled = !ui.busy, color = Green, height = 48.dp) {
                        player.stop()
                        ui.busy = true
                        Thread {
                            try {
                                val dst = Library.moveToSessions(ctx, pend)
                                ui.pending = null
                                ui.msg = "✔ Sesión guardada: ${dst.name}"
                            } catch (ex: Exception) {
                                ui.msg = "Error al guardar: ${ex.message}"
                            }
                            ui.busy = false
                            ui.refresh++
                        }.start()
                    }
                    BigButton("DESCARTAR", Modifier.weight(1f), color = Red, height = 48.dp) {
                        player.stop()
                        pend.delete()
                        ui.pending = null
                        ui.msg = "Sesión descartada."
                    }
                }
            }
        }

        // ---- Proyectos ----
        Text("PROYECTOS", color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
        Text(
            "Guarda las pistas, el tempo y los compases para seguir otro día. Queda dentro de la app.",
            color = Color.Gray, fontSize = 12.sp
        )
        BigButton("GUARDAR PROYECTO ACTUAL", Modifier.fillMaxWidth(), enabled = !ui.busy, color = Color(0xFF1976D2), height = 52.dp) {
            if (e.isRecording()) {
                ui.msg = "Espera a que termine la grabación."
            } else if (!e.hasContent()) {
                ui.msg = "No hay pistas grabadas para guardar."
            } else {
                ui.busy = true
                ui.msg = "Guardando proyecto…"
                Thread {
                    try {
                        val name = ProjectStore.save(ctx, e)
                        ui.msg = "✔ Proyecto guardado: $name"
                    } catch (ex: Exception) {
                        ui.msg = "Error al guardar: ${ex.message}"
                    }
                    ui.busy = false
                    ui.refresh++
                }.start()
            }
        }
        if (projects.isEmpty()) Text("Todavía no hay proyectos guardados.", color = Color.Gray, fontSize = 12.sp)
        projects.forEach { dir ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Gray).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(dir.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BigButton("ABRIR", Modifier.weight(1f), enabled = !ui.busy, height = 44.dp) {
                        if (e.isRecording()) {
                            ui.msg = "Espera a que termine la grabación."
                        } else {
                            ui.busy = true
                            ui.msg = "Abriendo proyecto…"
                            player.stop()
                            Thread {
                                try {
                                    ProjectStore.load(e, dir)
                                    ui.msg = "✔ Proyecto abierto. Pulsa ▶ para escucharlo."
                                } catch (ex: Exception) {
                                    ui.msg = "Error al abrir: ${ex.message}"
                                }
                                ui.busy = false
                            }.start()
                        }
                    }
                    BigButton("BORRAR", Modifier.weight(1f), color = Red, height = 44.dp) {
                        Library.delete(dir)
                        ui.refresh++
                    }
                }
            }
        }

        // ---- Sesiones guardadas ----
        Text("SESIONES GUARDADAS", color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
        if (sessions.isEmpty()) Text("Todavía no hay sesiones guardadas.", color = Color.Gray, fontSize = 12.sp)
        sessions.forEach { f ->
            val playing = player.playingPath == f.absolutePath
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Gray).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("${f.name} · ${fmt(Library.wavSeconds(f))}", color = Color.White, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BigButton(if (playing) "■ PARAR" else "▶ ESCUCHAR", Modifier.weight(1.3f), height = 44.dp) {
                        player.toggle(f.absolutePath)
                    }
                    BigButton("EXPORTAR", Modifier.weight(1.1f), enabled = !ui.busy, height = 44.dp) {
                        ui.busy = true
                        ui.msg = "Exportando…"
                        ui.uri = null
                        Thread {
                            try {
                                val sv = Exporter.saveFile(ctx, f.name, f)
                                ui.uri = sv.uri
                                ui.msg = "✔ Exportado a ${sv.where}"
                            } catch (ex: Exception) {
                                ui.msg = "Error al exportar: ${ex.message}"
                            }
                            ui.busy = false
                        }.start()
                    }
                    BigButton("BORRAR", Modifier.weight(1f), color = Red, height = 44.dp) {
                        if (playing) player.stop()
                        f.delete()
                        ui.refresh++
                    }
                }
            }
        }
        if (shareUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            BigButton("COMPARTIR LO ÚLTIMO EXPORTADO", Modifier.fillMaxWidth(), height = 48.dp) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "audio/wav"
                    putExtra(Intent.EXTRA_STREAM, shareUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ctx.startActivity(Intent.createChooser(send, "Compartir audio"))
            }
        }
    }
}
