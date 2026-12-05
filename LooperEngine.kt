package com.example.looper

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import java.io.File
import java.util.Arrays
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Motor de loop con 6 pistas. Usa la frecuencia y el tamaño de ráfaga nativos del dispositivo
 * (menos latencia y menos artefactos que remuestrear).
 *
 * Cada pista: LIBRE (graba hasta STOP) o 1, 2, 4, 8 compases. STOP sincronizado o inmediato.
 * Estados de pista: 0 = vacía, 2 = grabando, 3 = sonando.
 */
class TrackSnap(val len: Int, val originRel: Long, val pcm: ShortArray)

class LooperEngine(ctx: Context) {

    companion object {
        const val TRACKS = 6
        const val MAX_FREE_BARS = 16
        private const val CAL_PAIRS = 4
    }

    // ---- Audio nativo del dispositivo ----
    val sr: Int
    val burst: Int
    init {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        sr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
            ?.takeIf { it in 8000..192000 } ?: 48000
        burst = (am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 256)
            .coerceIn(64, 1024)
    }
    private val chunk = if (burst < 128) burst * 2 else burst

    @Volatile var bpm = 100
    /** El metrónomo sigue el compás de esta pista (la pista seleccionada). */
    @Volatile var metroTrack = 0
    val trackBeats = IntArray(TRACKS) { 4 }
    val trackDenom = IntArray(TRACKS) { 4 }
    val beats: Int get() = trackBeats[metroTrack.coerceIn(0, TRACKS - 1)]
    val denom: Int get() = trackDenom[metroTrack.coerceIn(0, TRACKS - 1)]
    @Volatile var metroOn = true
    @Volatile var metroVol = 0.5f
    @Volatile var monitorOn = true
    @Volatile var latencyMs = 0
    @Volatile var masterVol = 1f
    @Volatile var inputGain = 1f

    // STOP: true = al terminar el compás, false = inmediato
    @Volatile var stopSync = true
    @Volatile private var stopReq = false
    @Volatile var stopPending = false; private set
    @Volatile var recBar = 0; private set

    // Reducción de ruido del micrófono
    @Volatile var noiseOn = false
    @Volatile var noiseThr = 0.02f

    // Grabación de sesión en streaming
    @Volatile private var session: SessionRecorder? = null
    @Volatile var sessionClick = false
    val sessionActive: Boolean get() = session != null
    val sessionSeconds: Int get() = ((session?.frames ?: 0L) / sr).toInt()

    // Efectos
    val fxMaster = MasterFx(sr)
    val fxMic = MasterFx(sr)
    val fxTrack = Array(TRACKS) { MasterFx(sr) }

    @Volatile var running = false; private set
    @Volatile var position = 0; private set
    @Volatile var inputLevel = 0f; private set
    @Volatile var outputLevel = 0f; private set
    @Volatile var armedTrack = -1; private set
    @Volatile var error: String? = null; private set

    // Diagnóstico de audio
    @Volatile var diagBufFrames = 0; private set
    @Volatile var diagUnder = 0; private set

    // Calibración: 0 reposo, 1 midiendo, 2 listo, 3 falló
    @Volatile var calState = 0; private set
    @Volatile var calProgress = 0; private set
    @Volatile var calResultMs = 0; private set
    /** Envolvente de lo que oyó el micrófono (1 bin = 1 ms, normalizada de 0 a 1). */
    @Volatile var calEnv: FloatArray = FloatArray(0); private set
    /** Instante en que el micrófono oyó el primer beep (ms), o -1. */
    @Volatile var calOnsetMs = -1; private set
    @Volatile private var calRequest = false
    @Volatile private var calAutoStop = false

    val trackVol = FloatArray(TRACKS) { 1f }
    val trackMute = BooleanArray(TRACKS)
    val trackBars = IntArray(TRACKS) { 0 }
    val trackLenF = IntArray(TRACKS)
    private val trackOrigin = LongArray(TRACKS)

    private val state = AtomicIntegerArray(TRACKS)
    private val data = arrayOfNulls<ShortArray>(TRACKS)
    @Volatile private var armedOver = false
    @Volatile private var thread: Thread? = null

    private var undoTrack = -1
    private var undoData: ShortArray? = null
    private var undoState = 0
    private var undoLen = 0
    private var undoOrigin = 0L

    private val clickHi = FloatArray(1500) { (sin(2 * PI * 1600 * it / sr) * exp(-it / 300.0)).toFloat() }
    private val clickLo = FloatArray(1500) { (sin(2 * PI * 1000 * it / sr) * exp(-it / 300.0)).toFloat() }

    // ---- Tiempo ----
    fun beatFramesOf(t: Int): Double = sr * 60.0 / bpm * 4.0 / trackDenom[t]
    fun barFramesOf(t: Int): Int = max(1, (beatFramesOf(t) * trackBeats[t]).roundToInt())
    fun beatFrames(): Double = beatFramesOf(metroTrack.coerceIn(0, TRACKS - 1))
    fun barFrames(): Int = barFramesOf(metroTrack.coerceIn(0, TRACKS - 1))
    fun trackState(i: Int): Int = state.get(i)
    fun hasContent(): Boolean = (0 until TRACKS).any { state.get(it) != 0 }
    fun isRecording(): Boolean = (0 until TRACKS).any { state.get(it) == 2 }

    fun setTrackBars(t: Int, bars: Int) {
        if (state.get(t) != 0 || armedTrack == t) return
        trackBars[t] = bars
        trackLenF[t] = 0
        data[t] = null
    }

    /** Primer instante de las pistas grabadas (referencia para guardar el proyecto). */
    fun projectBase(): Long {
        var base = Long.MAX_VALUE
        for (t in 0 until TRACKS) if (state.get(t) == 3 && trackLenF[t] > 0) base = min(base, trackOrigin[t])
        return if (base == Long.MAX_VALUE) 0L else base
    }

    fun snapshotTrack(t: Int, base: Long): TrackSnap? {
        if (state.get(t) != 3 || trackLenF[t] <= 0) return null
        val d = data[t] ?: return null
        val len = min(trackLenF[t], d.size)
        return TrackSnap(len, trackOrigin[t] - base, d.copyOf(len))
    }

    /** Carga una pista ya grabada (se usa al abrir un proyecto, con el motor detenido). */
    fun loadTrack(t: Int, len: Int, originRel: Long, pcm: ShortArray) {
        state.set(t, 0)
        data[t] = pcm
        trackLenF[t] = len
        trackOrigin[t] = originRel
        state.set(t, 3)
    }

    /**
     * Cambia la duración de una pista que ya tiene audio.
     * Si se acorta, se corta; si se alarga, el audio se repite hasta llenar los compases.
     */
    fun resizeTrack(t: Int, bars: Int) {
        if (bars <= 0 || state.get(t) != 3 || armedTrack == t) return
        val d = data[t] ?: return
        val oldLen = trackLenF[t]
        if (oldLen <= 0) return
        val newLen = barFramesOf(t) * bars
        if (newLen == oldLen) return
        if (newLen > oldLen) {
            val nd = ShortArray(newLen)
            for (i in 0 until newLen) nd[i] = d[i % oldLen]
            data[t] = nd
            trackLenF[t] = newLen
        } else {
            trackLenF[t] = newLen
        }
        trackBars[t] = bars
    }

    /** Compás propio de cada pista (solo si está vacía). */
    fun setTrackSignature(t: Int, b: Int, d: Int) {
        if (state.get(t) != 0 || armedTrack == t) return
        trackBeats[t] = b
        trackDenom[t] = d
        trackLenF[t] = 0
        data[t] = null
    }

    /** Limitador suave: evita el recorte duro cuando varias pistas suman mucho. */
    private fun limit(x: Float): Float {
        val n = x / 32768f
        val a = abs(n)
        val y = if (a <= 0.7f) n else sign(n) * (0.7f + 0.3f * tanh((a - 0.7f) / 0.3f))
        return y * 32767f
    }

    // ---- Control ----
    fun arm(track: Int, overdub: Boolean) {
        undoTrack = track
        undoData = data[track]?.copyOf()
        undoState = state.get(track)
        undoLen = trackLenF[track]
        undoOrigin = trackOrigin[track]
        val over = overdub && undoState == 3 && data[track] != null && trackLenF[track] > 0
        val bf = barFramesOf(track)
        val cap = when {
            over -> trackLenF[track]
            trackBars[track] == 0 -> bf * MAX_FREE_BARS
            else -> bf * trackBars[track]
        }
        val d = data[track]
        if (!over && (d == null || d.size != cap)) data[track] = ShortArray(cap)
        armedOver = over
        armedTrack = track
        if (!running) start(countIn = true)
    }

    fun cancelArm() { armedTrack = -1 }

    fun requestStop() {
        if (isRecording()) {
            stopReq = true
            stopPending = true
        }
    }

    fun undo() {
        val t = undoTrack
        if (t < 0 || state.get(t) == 2) return
        if (armedTrack == t) armedTrack = -1
        data[t] = undoData
        trackLenF[t] = undoLen
        trackOrigin[t] = undoOrigin
        state.set(t, if (undoData == null) 0 else undoState)
        undoTrack = -1
        undoData = null
    }

    fun clear(track: Int) {
        if (state.get(track) == 2) return
        if (armedTrack == track) armedTrack = -1
        state.set(track, 0)
        data[track] = null
        trackLenF[track] = 0
    }

    fun clearAll() { for (i in 0 until TRACKS) clear(i) }

    fun startSession(file: File): Boolean {
        if (session != null) return false
        val rec = SessionRecorder(file, sr)
        rec.start()
        session = rec
        return true
    }

    fun stopSession(): File? {
        val rec = session ?: return null
        session = null
        return rec.finish()
    }

    fun render(only: Int?, repeats: Int): ShortArray? {
        if (isRecording()) return null
        var total = 0
        var base = Long.MAX_VALUE
        for (t in 0 until TRACKS) {
            if (state.get(t) != 0 && trackLenF[t] > 0) {
                total = max(total, trackLenF[t])
                base = min(base, trackOrigin[t])
            }
        }
        if (total == 0) return null
        if (only != null && (state.get(only) == 0 || trackLenF[only] == 0)) return null
        val acc = IntArray(total)
        for (t in 0 until TRACKS) {
            if (state.get(t) != 3) continue
            if (only != null && only != t) continue
            if (only == null && trackMute[t]) continue
            val d = data[t] ?: continue
            val len = trackLenF[t]
            if (len <= 0 || d.size < len) continue
            val gain = if (only == null) trackVol[t] else 1f
            for (i in 0 until total) {
                val idx = Math.floorMod(base + i - trackOrigin[t], len.toLong()).toInt()
                acc[i] += (d[idx] * gain).toInt()
            }
        }
        var peak = 0
        for (v in acc) { val a = abs(v); if (a > peak) peak = a }
        val scale = if (peak > 32767) 32767f / peak else 1f
        val out = ShortArray(total * repeats)
        for (i in out.indices) out[i] = (acc[i % total] * scale).toInt().coerceIn(-32768, 32767).toShort()
        return out
    }

    /** Calibración: suenan 2 beeps (se repiten 4 veces) y se mide cuánto tarda en oírlos el micrófono. */
    fun calibrate() {
        if (calState == 1) return
        calState = 1
        calProgress = 0
        calEnv = FloatArray(0)
        calOnsetMs = -1
        calRequest = true
        if (!running) {
            calAutoStop = true
            start(countIn = false)
        }
    }

    @Synchronized
    fun start(countIn: Boolean) {
        if (running) return
        error = null
        running = true
        thread = Thread { audioLoop(countIn) }.apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    @Synchronized
    fun stop() {
        running = false
        thread?.join(1500)
        thread = null
        armedTrack = -1
    }

    // ---- Hilo de audio ----
    @SuppressLint("MissingPermission")
    private fun audioLoop(countIn: Boolean) {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Exception) {}
        var rec: AudioRecord? = null
        var out: AudioTrack? = null
        try {
            val minIn = AudioRecord.getMinBufferSize(
                sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val inBytes = max(minIn, chunk * 2 * 4)
            rec = AudioRecord(
                MediaRecorder.AudioSource.UNPROCESSED, sr,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBytes
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                rec = AudioRecord(
                    MediaRecorder.AudioSource.MIC, sr,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBytes
                )
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                error = "No se pudo abrir el micrófono"; running = false; return
            }

            val minOut = AudioTrack.getMinBufferSize(
                sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            out = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                )
                .setBufferSizeInBytes(max(minOut, chunk * 2 * 8))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            // Buffer pequeño al inicio; crece solo si aparecen cortes
            out.setBufferSizeInFrames(min(out.bufferCapacityInFrames, chunk * 3))
            diagBufFrames = out.bufferSizeInFrames
            var lastUnder = 0
            var loops = 0

            val inBuf = ShortArray(chunk)
            val outBuf = ShortArray(chunk)
            val sessBuf = ShortArray(chunk)

            var barF = barFrames()
            val barOf = IntArray(TRACKS)
            var pos = 0L
            var counting = countIn
            var lastBeat = -1
            var clickIdx = Int.MAX_VALUE
            var clickAccent = false

            var recTrack = -1
            var recOver = false
            var recFree = false
            var recFrames = 0
            var recStart = 0L
            var recLen = 1
            var recLat = 0
            var recFinishAt = 0
            var recLenFinal = 1
            var recBarF = 1

            var hpX = 0f
            var hpY = 0f
            var gEnv = 0f
            var gGain = 0f

            // Calibración (2 beeps de 60 ms separados 120 ms, 4 veces)
            var calActive = false
            var calFrame = 0
            var noisePeak = 0
            var calThr = 800
            val calNoise = sr / 2
            val pairLen = sr * 8 / 10
            val beepLen = sr * 60 / 1000
            val offB = sr * 120 / 1000
            val ramp = max(1, sr / 1000)
            val binSamples = max(1, sr / 1000)
            val calBins = FloatArray(800)
            val onsets = IntArray(CAL_PAIRS)
            var onsetCount = 0

            rec.startRecording()
            out.play()

            while (running) {
                val n = rec.read(inBuf, 0, chunk)
                if (n <= 0) continue

                if (calRequest) {
                    calRequest = false
                    calActive = true
                    calFrame = 0
                    noisePeak = 0
                    onsetCount = 0
                    Arrays.fill(calBins, 0f)
                    calProgress = 0
                }

                val mt = metroTrack.coerceIn(0, TRACKS - 1)
                for (t in 0 until TRACKS) barOf[t] = barFramesOf(t)
                barF = barOf[mt]
                val mBeats = trackBeats[mt]
                val beatInBarF = barF.toDouble() / mBeats
                val latFrames = latencyMs * sr / 1000
                val thrAbs = noiseThr * 32768f
                val gain = inputGain
                var peakIn = 0
                var peakOut = 0

                for (i in 0 until n) {
                    val g = inBuf[i] * gain
                    val ar = min(abs(g).toInt(), 32768)
                    if (ar > peakIn) peakIn = ar

                    // ---------- Calibración: solo beeps ----------
                    if (calActive) {
                        val f = calFrame
                        var o = 0f
                        if (f < calNoise) {
                            if (ar > noisePeak) noisePeak = ar
                        } else {
                            if (f == calNoise) calThr = max(noisePeak * 3, 800)
                            val fp = f - calNoise
                            val off = fp % pairLen
                            val bin = min(off / binSamples, 799)
                            if (ar > calBins[bin]) calBins[bin] = ar.toFloat()
                            val inA = off < beepLen
                            val inB = off >= offB && off < offB + beepLen
                            if (inA || inB) {
                                val s0 = if (inA) off else off - offB
                                val env = min(1f, s0 / ramp.toFloat()) * min(1f, (beepLen - s0) / ramp.toFloat())
                                o = sin(2.0 * PI * 1000.0 * s0 / sr).toFloat() * env * 0.8f * 32767f
                            }
                            if (off == pairLen - 1) {
                                var peak = 0f
                                for (v in calBins) if (v > peak) peak = v
                                if (peak > calThr) {
                                    val th = max(calThr.toFloat(), 0.3f * peak)
                                    var on = -1
                                    for (bi in 0 until 800) if (calBins[bi] >= th) { on = bi; break }
                                    if (on >= 0 && onsetCount < CAL_PAIRS) onsets[onsetCount++] = on
                                    val pk = peak
                                    calEnv = FloatArray(800) { calBins[it] / pk }
                                }
                                Arrays.fill(calBins, 0f)
                                calProgress = calProgress + 1
                            }
                        }
                        calFrame++
                        if (calFrame >= calNoise + CAL_PAIRS * pairLen) {
                            if (onsetCount >= 2) {
                                val tmp = onsets.copyOf(onsetCount)
                                tmp.sort()
                                val med = tmp[onsetCount / 2]
                                calOnsetMs = med
                                calResultMs = med.coerceIn(0, 300)
                                latencyMs = calResultMs
                                calState = 2
                            } else {
                                calOnsetMs = -1
                                calState = 3
                            }
                            calActive = false
                            if (calAutoStop) { calAutoStop = false; running = false }
                        }
                        val ao0 = abs(o.toInt())
                        if (ao0 > peakOut) peakOut = ao0
                        outBuf[i] = o.toInt().toShort()
                        sessBuf[i] = 0
                        continue
                    }

                    // ---------- Reloj y grabación ----------
                    if (counting && pos >= barF) counting = false

                    if (recTrack >= 0 && stopReq) {
                        stopReq = false
                        val f = recFrames
                        var stopFrames = if (stopSync) max(recBarF, ((f + recBarF - 1) / recBarF) * recBarF) else max(1, f)
                        stopFrames = min(stopFrames, recLen)
                        recLenFinal = if (recFree)
                            min(recLen, max(recBarF, ((stopFrames + recBarF - 1) / recBarF) * recBarF))
                        else recLen
                        recFinishAt = stopFrames + recLat
                    }

                    if (recTrack >= 0 && recFrames >= recFinishAt) {
                        trackLenF[recTrack] = recLenFinal
                        state.set(recTrack, 3)
                        recTrack = -1
                        stopPending = false
                    }

                    if (!counting && recTrack < 0) {
                        val a = armedTrack
                        if (a >= 0 && pos % barOf[a] == 0L) {
                            val bA = barOf[a]
                            recBarF = bA
                            recOver = armedOver
                            recFree = !recOver && trackBars[a] == 0
                            val cap = when {
                                recOver -> trackLenF[a]
                                recFree -> bA * MAX_FREE_BARS
                                else -> bA * trackBars[a]
                            }
                            var d = data[a]
                            if (d == null || d.size < cap) { d = ShortArray(cap); data[a] = d }
                            if (!recOver) {
                                Arrays.fill(d, 0.toShort())
                                trackOrigin[a] = pos
                            }
                            recLen = cap
                            recLat = min(latFrames, cap / 2)
                            recFinishAt = cap + recLat
                            recLenFinal = cap
                            recTrack = a
                            recStart = pos
                            recFrames = 0
                            stopReq = false
                            stopPending = false
                            state.set(a, 2)
                            armedTrack = -1
                        }
                    }

                    // Metrónomo
                    val pib = (pos % barF).toInt()
                    val b = min((pib / beatInBarF).toInt(), mBeats - 1)
                    if (b != lastBeat) {
                        lastBeat = b
                        if (metroOn) { clickIdx = 0; clickAccent = (b == 0) }
                    }

                    // Micrófono: ganancia, reducción de ruido y efectos de entrada
                    var m = g
                    if (noiseOn) {
                        val hp = 0.9887f * (hpY + m - hpX)
                        hpX = m
                        hpY = hp
                        m = hp
                        val a = abs(m)
                        gEnv = if (a > gEnv) a else gEnv * 0.9990f
                        val target = if (gEnv > thrAbs) 1f else 0f
                        gGain += (target - gGain) * (if (target > gGain) 0.02f else 0.0008f)
                        m *= gGain
                    }
                    m = fxMic.process(m / 32768f) * 32768f
                    val mic = m.toInt().coerceIn(-32768, 32767)

                    // Pistas
                    var s = 0f
                    for (t in 0 until TRACKS) {
                        val st = state.get(t)
                        val d = data[t]
                        val len = trackLenF[t]
                        if (d != null && len > 0 && d.size >= len && !trackMute[t] &&
                            (st == 3 || (st == 2 && recOver && t == recTrack))
                        ) {
                            val idx = Math.floorMod(pos - trackOrigin[t], len.toLong()).toInt()
                            var ts = d[idx] * trackVol[t]
                            ts = fxTrack[t].process(ts / 32768f) * 32768f
                            s += ts
                        }
                    }

                    // Grabar la toma (desplazada por la latencia)
                    if (recTrack >= 0) {
                        if (recFrames >= recLat) {
                            val k = recFrames - recLat
                            val idx = if (recFree) k
                            else Math.floorMod(recStart + k - trackOrigin[recTrack], recLen.toLong()).toInt()
                            val d = data[recTrack]!!
                            if (idx in 0 until d.size) {
                                d[idx] = if (recOver) (d[idx] + mic).coerceIn(-32768, 32767).toShort()
                                else mic.toShort()
                            }
                        }
                        recFrames++
                    }

                    if (monitorOn) s += mic * 0.8f

                    s = fxMaster.process(s / 32768f) * 32768f
                    val dry = s

                    if (clickIdx < 1500) {
                        val c = if (clickAccent) clickHi else clickLo
                        s += c[clickIdx] * 32767f * 0.6f * metroVol
                        clickIdx++
                    }

                    s *= masterVol
                    sessBuf[i] = limit(if (sessionClick) s else dry * masterVol).toInt().toShort()
                    val v = limit(s)
                    val ao = abs(v.toInt())
                    if (ao > peakOut) peakOut = ao
                    outBuf[i] = v.toInt().toShort()
                    pos++
                }

                out.write(outBuf, 0, n)
                if (!calActive) session?.push(sessBuf, n)
                position = (pos % barF).toInt()
                recBar = if (recTrack >= 0) recFrames / recBarF + 1 else 0
                inputLevel = max(peakIn / 32768f, inputLevel * 0.85f)
                outputLevel = max(peakOut / 32768f, outputLevel * 0.85f)

                // Ajuste automático del buffer: si hay cortes, agrandarlo un poco
                loops++
                if (loops % max(1, sr / chunk) == 0) {
                    val u = out.underrunCount
                    diagUnder = u
                    if (u > lastUnder) {
                        lastUnder = u
                        out.setBufferSizeInFrames(min(out.bufferCapacityInFrames, out.bufferSizeInFrames + chunk))
                    }
                    diagBufFrames = out.bufferSizeInFrames
                }
            }

            if (recTrack >= 0) {
                trackLenF[recTrack] = max(barFramesOf(recTrack), recLenFinal.coerceAtMost(max(recFrames, 1)))
                state.set(recTrack, 3)
            }
        } catch (ex: Exception) {
            error = "Error de audio: ${ex.message}"
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            try { out?.stop() } catch (_: Exception) {}
            out?.release()
            running = false
            position = 0
            recBar = 0
            stopPending = false
            inputLevel = 0f
            outputLevel = 0f
            if (calState == 1) calState = 3
        }
    }
}
