package com.example.looper

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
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
import kotlin.math.sin

/**
 * Motor de loop con 6 pistas.
 *
 * Cada pista tiene su propia duración:
 *  - LIBRE (trackBars = 0): graba hasta que pulsas STOP; la duración queda en compases enteros.
 *  - 1, 2, 4 u 8 compases: duración fija.
 * STOP puede ser sincronizado (cierra al terminar el compás) o inmediato (el resto del compás queda en silencio).
 * Cada pista se repite con su propio ciclo, contado desde el momento en que empezó a grabarse.
 *
 * Estados de pista: 0 = vacía, 2 = grabando, 3 = sonando.
 */
class LooperEngine {

    companion object {
        const val SR = 44100
        const val TRACKS = 6
        const val MAX_FREE_BARS = 16
        private const val CHUNK = 256

        // Calibración con beeps
        private const val CAL_NOISE = 22050
        private const val CAL_GAP = 26460
        private const val CAL_BEEP = 1764
        private const val CAL_WINDOW = 19845
        private const val CAL_COUNT = 8
        private const val CAL_TOTAL = CAL_NOISE + CAL_COUNT * CAL_GAP
    }

    @Volatile var bpm = 100
    @Volatile var beats = 4
    @Volatile var denom = 4
    @Volatile var metroOn = true
    @Volatile var metroVol = 0.5f
    @Volatile var monitorOn = true
    @Volatile var latencyMs = 0
    @Volatile var masterVol = 1f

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
    val sessionSeconds: Int get() = ((session?.frames ?: 0L) / SR).toInt()

    // Efectos
    val fxMaster = MasterFx(SR)
    val fxMic = MasterFx(SR)
    val fxTrack = Array(TRACKS) { MasterFx(SR) }

    @Volatile var running = false; private set
    @Volatile var position = 0; private set      // posición dentro del compás, en muestras
    @Volatile var inputLevel = 0f; private set
    @Volatile var outputLevel = 0f; private set
    @Volatile var armedTrack = -1; private set
    @Volatile var error: String? = null; private set

    // Calibración: 0 reposo, 1 midiendo, 2 listo, 3 falló
    @Volatile var calState = 0; private set
    @Volatile var calProgress = 0; private set
    @Volatile var calResultMs = 0; private set
    @Volatile private var calRequest = false
    @Volatile private var calAutoStop = false

    val trackVol = FloatArray(TRACKS) { 1f }
    val trackMute = BooleanArray(TRACKS)
    /** Duración elegida por pista: 0 = LIBRE, o 1, 2, 4, 8 compases. */
    val trackBars = IntArray(TRACKS) { 0 }
    /** Duración real grabada de cada pista, en muestras. */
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

    private val clickHi = FloatArray(1500) { (sin(2 * PI * 1600 * it / SR) * exp(-it / 300.0)).toFloat() }
    private val clickLo = FloatArray(1500) { (sin(2 * PI * 1000 * it / SR) * exp(-it / 300.0)).toFloat() }

    // ---- Tiempo ----
    /** N = fs · 60 / BPM · 4 / denominador · pulsos: muestras de un compás. */
    fun beatFrames(): Double = SR * 60.0 / bpm * 4.0 / denom
    fun barFrames(): Int = max(1, (beatFrames() * beats).roundToInt())
    fun trackState(i: Int): Int = state.get(i)
    fun hasContent(): Boolean = (0 until TRACKS).any { state.get(it) != 0 }
    fun isRecording(): Boolean = (0 until TRACKS).any { state.get(it) == 2 }

    /** bars: 0 = LIBRE, 1, 2, 4 u 8. Solo si la pista está vacía. */
    fun setTrackBars(t: Int, bars: Int) {
        if (state.get(t) != 0 || armedTrack == t) return
        trackBars[t] = bars
        trackLenF[t] = 0
        data[t] = null
    }

    // ---- Control ----
    fun arm(track: Int, overdub: Boolean) {
        undoTrack = track
        undoData = data[track]?.copyOf()
        undoState = state.get(track)
        undoLen = trackLenF[track]
        undoOrigin = trackOrigin[track]
        val over = overdub && undoState == 3 && data[track] != null && trackLenF[track] > 0
        val bf = barFrames()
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

    /** STOP de la grabación en curso (sincronizado o inmediato según stopSync). */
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

    /** Empieza a grabar en streaming todo lo que suena. */
    fun startSession(file: File): Boolean {
        if (session != null) return false
        val rec = SessionRecorder(file, SR)
        rec.start()
        session = rec
        return true
    }

    /** Termina la sesión y devuelve el archivo WAV (o null si quedó vacía). */
    fun stopSession(): File? {
        val rec = session ?: return null
        session = null
        return rec.finish()
    }

    /**
     * Mezcla offline para exportar. only = número de pista, o null para la mezcla completa.
     * Devuelve null si hay una grabación en curso o no hay nada grabado.
     */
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

    /** Mide la latencia con beeps: el audífono debe estar pegado al micrófono. */
    fun calibrate() {
        if (calState == 1) return
        calState = 1
        calProgress = 0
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
        var rec: AudioRecord? = null
        var out: AudioTrack? = null
        try {
            val minIn = AudioRecord.getMinBufferSize(
                SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val inBytes = max(minIn, CHUNK * 2 * 4)
            rec = AudioRecord(
                MediaRecorder.AudioSource.UNPROCESSED, SR,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBytes
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                rec = AudioRecord(
                    MediaRecorder.AudioSource.MIC, SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBytes
                )
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                error = "No se pudo abrir el micrófono"; running = false; return
            }

            val minOut = AudioTrack.getMinBufferSize(
                SR, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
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
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                )
                .setBufferSizeInBytes(max(minOut, CHUNK * 2 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            val inBuf = ShortArray(CHUNK)
            val outBuf = ShortArray(CHUNK)
            val sessBuf = ShortArray(CHUNK)

            var barF = barFrames()
            var pos = 0L                       // reloj general en muestras, nunca se reinicia
            var counting = countIn             // un compás de cuenta previa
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

            // Filtro y puerta de ruido
            var hpX = 0f
            var hpY = 0f
            var gEnv = 0f
            var gGain = 0f

            // Calibración
            var calActive = false
            var calFrame = 0
            var noisePeak = 0
            var calThr = 800
            val calDelays = IntArray(CAL_COUNT)
            val calSeen = BooleanArray(CAL_COUNT)

            rec.startRecording()
            out.play()

            while (running) {
                val n = rec.read(inBuf, 0, CHUNK)
                if (n <= 0) continue

                if (calRequest) {
                    calRequest = false
                    calActive = true
                    calFrame = 0
                    noisePeak = 0
                    Arrays.fill(calSeen, false)
                    calProgress = 0
                }

                barF = barFrames()
                val beatInBarF = barF.toDouble() / beats
                val latFrames = latencyMs * SR / 1000
                val thrAbs = noiseThr * 32768f
                var peakIn = 0
                var peakOut = 0

                for (i in 0 until n) {
                    val raw = inBuf[i].toInt()
                    val ar = abs(raw)
                    if (ar > peakIn) peakIn = ar

                    // ---------- Modo calibración: solo beeps ----------
                    if (calActive) {
                        val f = calFrame
                        var o = 0f
                        if (f < CAL_NOISE) {
                            if (ar > noisePeak) noisePeak = ar
                        } else {
                            if (f == CAL_NOISE) calThr = max(noisePeak * 3, 800)
                            val k = (f - CAL_NOISE) / CAL_GAP
                            if (k < CAL_COUNT) {
                                val off = (f - CAL_NOISE) % CAL_GAP
                                if (off < CAL_BEEP) {
                                    val env = min(1f, off / 44f) * min(1f, (CAL_BEEP - off) / 44f)
                                    o = sin(2.0 * PI * 1000.0 * off / SR).toFloat() * env * 0.8f * 32767f
                                }
                                if (!calSeen[k] && off < CAL_WINDOW && ar > calThr) {
                                    calSeen[k] = true
                                    calDelays[k] = off
                                    calProgress = calProgress + 1
                                }
                            }
                        }
                        calFrame++
                        if (calFrame >= CAL_TOTAL) {
                            val found = ArrayList<Int>()
                            for (k in 0 until CAL_COUNT) if (calSeen[k]) found.add(calDelays[k])
                            if (found.size >= 4) {
                                found.sort()
                                val med = found[found.size / 2]
                                calResultMs = (med * 1000 / SR).coerceIn(0, 300)
                                latencyMs = calResultMs
                                calState = 2
                            } else {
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

                    // Petición de STOP durante la grabación
                    if (recTrack >= 0 && stopReq) {
                        stopReq = false
                        val f = recFrames
                        var stopFrames = if (stopSync) max(barF, ((f + barF - 1) / barF) * barF) else max(1, f)
                        stopFrames = min(stopFrames, recLen)
                        recLenFinal = if (recFree)
                            min(recLen, max(barF, ((stopFrames + barF - 1) / barF) * barF))
                        else recLen
                        recFinishAt = stopFrames + recLat
                    }

                    // Fin de la grabación
                    if (recTrack >= 0 && recFrames >= recFinishAt) {
                        trackLenF[recTrack] = recLenFinal
                        state.set(recTrack, 3)
                        recTrack = -1
                        stopPending = false
                    }

                    // Inicio de la grabación: siempre en el inicio de un compás
                    if (!counting && recTrack < 0 && pos % barF == 0L) {
                        val a = armedTrack
                        if (a >= 0) {
                            recOver = armedOver
                            recFree = !recOver && trackBars[a] == 0
                            val cap = when {
                                recOver -> trackLenF[a]
                                recFree -> barF * MAX_FREE_BARS
                                else -> barF * trackBars[a]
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
                    val b = min((pib / beatInBarF).toInt(), beats - 1)
                    if (b != lastBeat) {
                        lastBeat = b
                        if (metroOn) { clickIdx = 0; clickAccent = (b == 0) }
                    }

                    // Micrófono: reducción de ruido y efectos de entrada
                    var m = raw.toFloat()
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

                    // Pistas: cada una con su propio ciclo y sus efectos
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

                    // Efectos del master
                    s = fxMaster.process(s / 32768f) * 32768f
                    val dry = s

                    if (clickIdx < 1500) {
                        val c = if (clickAccent) clickHi else clickLo
                        s += c[clickIdx] * 32767f * 0.6f * metroVol
                        clickIdx++
                    }

                    s *= masterVol
                    sessBuf[i] = (if (sessionClick) s else dry * masterVol)
                        .coerceIn(-32768f, 32767f).toInt().toShort()
                    val v = s.coerceIn(-32768f, 32767f)
                    val ao = abs(v.toInt())
                    if (ao > peakOut) peakOut = ao
                    outBuf[i] = v.toInt().toShort()
                    pos++
                }

                out.write(outBuf, 0, n)
                if (!calActive) session?.push(sessBuf, n)
                position = (pos % barF).toInt()
                recBar = if (recTrack >= 0) recFrames / barF + 1 else 0
                inputLevel = max(peakIn / 32768f, inputLevel * 0.85f)
                outputLevel = max(peakOut / 32768f, outputLevel * 0.85f)
            }

            if (recTrack >= 0) {
                trackLenF[recTrack] = max(barFrames(), recLenFinal.coerceAtMost(max(recFrames, 1)))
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
