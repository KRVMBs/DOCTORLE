package com.example.looper

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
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
 * Motor de loop. Cada pista tiene su propia duración en compases (1, 2, 4 u 8).
 * El reloj general dura lo que la pista más larga; las cortas se repiten solas.
 * Estados de pista: 0 = vacía, 2 = grabando, 3 = sonando.
 */
class LooperEngine {

    companion object {
        const val SR = 44100
        const val TRACKS = 4
        private const val CHUNK = 256
    }

    @Volatile var bpm = 100
    @Volatile var beats = 4
    @Volatile var denom = 4
    @Volatile var metroOn = true
    @Volatile var metroVol = 0.5f
    @Volatile var monitorOn = true
    @Volatile var latencyMs = 0
    @Volatile var masterVol = 1f
    val fx = MasterFx(SR)

    @Volatile var running = false; private set
    @Volatile var position = 0; private set
    @Volatile var inputLevel = 0f; private set
    @Volatile var outputLevel = 0f; private set
    @Volatile var armedTrack = -1; private set
    @Volatile var error: String? = null; private set

    val trackVol = FloatArray(TRACKS) { 1f }
    val trackMute = BooleanArray(TRACKS)
    /** Duración de cada pista en compases. */
    val trackBars = IntArray(TRACKS) { 2 }

    private val state = AtomicIntegerArray(TRACKS)
    private val data = arrayOfNulls<ShortArray>(TRACKS)
    @Volatile private var armedOver = false
    @Volatile private var thread: Thread? = null

    private var undoTrack = -1
    private var undoData: ShortArray? = null
    private var undoState = 0

    private val clickHi = FloatArray(1500) { (sin(2 * PI * 1600 * it / SR) * exp(-it / 300.0)).toFloat() }
    private val clickLo = FloatArray(1500) { (sin(2 * PI * 1000 * it / SR) * exp(-it / 300.0)).toFloat() }

    // ---- Tiempo ----
    fun beatFrames(): Double = SR * 60.0 / bpm * 4.0 / denom
    fun barFrames(): Int = max(1, (beatFrames() * beats).roundToInt())
    fun trackLen(t: Int): Int = barFrames() * trackBars[t]
    fun trackState(i: Int): Int = state.get(i)
    fun hasContent(): Boolean = (0 until TRACKS).any { state.get(it) != 0 }

    /** El reloj general dura lo que la pista más larga en uso (1, 2, 4, 8 se dividen entre sí). */
    private fun masterBars(): Int {
        var m = 1
        for (t in 0 until TRACKS) {
            if (state.get(t) != 0 || armedTrack == t) m = max(m, trackBars[t])
        }
        return m
    }

    /** Cambia la duración de una pista (solo si está vacía). */
    fun setTrackBars(t: Int, bars: Int) {
        if (state.get(t) != 0 || armedTrack == t) return
        trackBars[t] = bars
        data[t] = null
    }

    // ---- Control ----
    fun arm(track: Int, overdub: Boolean) {
        val len = trackLen(track)
        undoTrack = track
        undoData = data[track]?.copyOf()
        undoState = state.get(track)
        val d = data[track]
        if (d == null || d.size != len) data[track] = ShortArray(len)
        armedOver = overdub && undoState == 3 && d != null && d.size == len
        armedTrack = track
        if (!running) start(countIn = true)
    }

    fun cancelArm() { armedTrack = -1 }

    fun undo() {
        val t = undoTrack
        if (t < 0 || state.get(t) == 2) return
        if (armedTrack == t) armedTrack = -1
        data[t] = undoData
        state.set(t, if (undoData == null) 0 else undoState)
        undoTrack = -1
        undoData = null
    }

    fun clear(track: Int) {
        if (state.get(track) == 2) return
        if (armedTrack == track) armedTrack = -1
        state.set(track, 0)
        data[track] = null
    }

    fun clearAll() { for (i in 0 until TRACKS) clear(i) }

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

            var barF = barFrames()
            var total = barF * masterBars()
            var pos = if (countIn) max(0, total - barF) else 0
            var counting = countIn            // true durante el compás de cuenta previa
            var lastBeat = -1
            var clickIdx = Int.MAX_VALUE
            var clickAccent = false
            var recTrack = -1
            var recOver = false
            var recFrames = 0
            var recStart = 0
            var recLen = 1
            var recLat = 0

            rec.startRecording()
            out.play()

            while (running) {
                val n = rec.read(inBuf, 0, CHUNK)
                if (n <= 0) continue

                barF = barFrames()
                total = barF * masterBars()
                val beatInBarF = barF.toDouble() / beats
                val latFrames = latencyMs * SR / 1000
                var peakIn = 0
                var peakOut = 0

                for (i in 0 until n) {
                    if (pos >= total) {
                        pos %= total
                        counting = false
                    }

                    // Fin de grabación
                    if (recTrack >= 0 && recFrames >= recLen + recLat) {
                        state.set(recTrack, 3)
                        recTrack = -1
                    }
                    // Inicio de grabación: en el próximo inicio de compás
                    if (!counting && recTrack < 0 && pos % barF == 0) {
                        val a = armedTrack
                        if (a >= 0) {
                            val len = barF * trackBars[a]
                            var d = data[a]
                            if (d == null || d.size != len) { d = ShortArray(len); data[a] = d }
                            recOver = armedOver
                            if (!recOver) Arrays.fill(d, 0.toShort())
                            recTrack = a
                            recLen = len
                            recLat = min(latFrames, len / 2)
                            recStart = pos
                            recFrames = 0
                            state.set(a, 2)
                            armedTrack = -1
                        }
                    }

                    // Metrónomo
                    val b = min(((pos % barF) / beatInBarF).toInt(), beats - 1)
                    if (b != lastBeat) {
                        lastBeat = b
                        if (metroOn) { clickIdx = 0; clickAccent = (b == 0) }
                    }

                    var s = 0f
                    for (t in 0 until TRACKS) {
                        val st = state.get(t)
                        val d = data[t]
                        if (d != null && d.size == barF * trackBars[t] && !trackMute[t] &&
                            (st == 3 || (st == 2 && recOver && t == recTrack))
                        ) {
                            s += d[pos % d.size] * trackVol[t]
                        }
                    }

                    val mic = inBuf[i].toInt()
                    val am = abs(mic)
                    if (am > peakIn) peakIn = am

                    if (recTrack >= 0) {
                        if (recFrames >= recLat) {
                            val idx = (recStart + recFrames - recLat) % recLen
                            val d = data[recTrack]!!
                            d[idx] = if (recOver) (d[idx] + mic).coerceIn(-32768, 32767).toShort()
                            else mic.toShort()
                        }
                        recFrames++
                    }

                    if (monitorOn) s += mic * 0.8f
                    s = fx.process(s / 32768f) * 32768f

                    if (clickIdx < 1500) {
                        val c = if (clickAccent) clickHi else clickLo
                        s += c[clickIdx] * 32767f * 0.6f * metroVol
                        clickIdx++
                    }

                    s *= masterVol
                    val v = s.coerceIn(-32768f, 32767f)
                    val ao = abs(v.toInt())
                    if (ao > peakOut) peakOut = ao
                    outBuf[i] = v.toInt().toShort()
                    pos++
                }

                out.write(outBuf, 0, n)
                position = pos
                inputLevel = max(peakIn / 32768f, inputLevel * 0.85f)
                outputLevel = max(peakOut / 32768f, outputLevel * 0.85f)
            }

            if (recTrack >= 0) state.set(recTrack, 3)
        } catch (ex: Exception) {
            error = "Error de audio: ${ex.message}"
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            rec?.release()
            try { out?.stop() } catch (_: Exception) {}
            out?.release()
            running = false
            position = 0
            inputLevel = 0f
            outputLevel = 0f
        }
    }
}
