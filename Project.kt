package com.example.looper

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Biblioteca dentro de la app: sesiones grabadas y proyectos. */
object Library {
    fun sessionsDir(ctx: Context): File = File(ctx.filesDir, "sesiones").also { it.mkdirs() }
    fun projectsDir(ctx: Context): File = File(ctx.filesDir, "proyectos").also { it.mkdirs() }

    fun sessions(ctx: Context): List<File> =
        sessionsDir(ctx).listFiles { f -> f.extension == "wav" }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun projects(ctx: Context): List<File> =
        projectsDir(ctx).listFiles { f -> f.isDirectory && File(f, "project.json").exists() }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun wavSeconds(f: File): Int {
        return try {
            RandomAccessFile(f, "r").use { r ->
                if (r.length() < 44) return 0
                r.seek(24)
                val b = ByteArray(4)
                r.readFully(b)
                val rate = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
                ((r.length() - 44) / 2 / max(1, rate)).toInt()
            }
        } catch (_: Exception) { 0 }
    }

    fun moveToSessions(ctx: Context, src: File): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dst = File(sessionsDir(ctx), "Looper_sesion_$stamp.wav")
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
        return dst
    }

    fun delete(f: File) { f.deleteRecursively() }
}

/** Guarda y abre proyectos: una carpeta con project.json y un WAV por pista. */
object ProjectStore {

    fun save(ctx: Context, e: LooperEngine): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "Proyecto_${e.bpm}bpm_$stamp"
        val dir = File(Library.projectsDir(ctx), name)
        dir.mkdirs()
        val base = e.projectBase()
        val arr = JSONArray()
        for (t in 0 until LooperEngine.TRACKS) {
            val o = JSONObject()
            o.put("i", t)
            o.put("bars", e.trackBars[t])
            o.put("beats", e.trackBeats[t])
            o.put("denom", e.trackDenom[t])
            o.put("mute", e.trackMute[t])
            o.put("vol", e.trackVol[t].toDouble())
            val snap = e.snapshotTrack(t, base)
            if (snap != null) {
                val fn = "pista${t + 1}.wav"
                File(dir, fn).writeBytes(Exporter.wavBytes(snap.pcm, e.sr))
                o.put("file", fn)
                o.put("len", snap.len)
                o.put("originRel", snap.originRel)
            }
            arr.put(o)
        }
        val root = JSONObject()
        root.put("version", 1)
        root.put("sr", e.sr)
        root.put("bpm", e.bpm)
        root.put("latencyMs", e.latencyMs)
        root.put("tracks", arr)
        File(dir, "project.json").writeText(root.toString(2))
        return name
    }

    fun load(e: LooperEngine, dir: File) {
        val root = JSONObject(File(dir, "project.json").readText())
        val srSaved = root.optInt("sr", e.sr)
        e.stop()
        e.clearAll()
        e.bpm = root.optInt("bpm", 100)
        e.latencyMs = root.optInt("latencyMs", 0)
        val arr = root.getJSONArray("tracks")
        for (k in 0 until arr.length()) {
            val o = arr.getJSONObject(k)
            val t = o.getInt("i")
            if (t !in 0 until LooperEngine.TRACKS) continue
            e.trackBars[t] = o.optInt("bars", 0)
            e.trackBeats[t] = o.optInt("beats", 4)
            e.trackDenom[t] = o.optInt("denom", 4)
            e.trackMute[t] = o.optBoolean("mute", false)
            e.trackVol[t] = o.optDouble("vol", 1.0).toFloat()
            val fn = o.optString("file", "")
            if (fn.isNotEmpty()) {
                var pcm = readWav(File(dir, fn))
                var len = o.getInt("len")
                var origin = o.optLong("originRel", 0L)
                if (srSaved != e.sr) {
                    pcm = resample(pcm, srSaved, e.sr)
                    val f = e.sr.toDouble() / srSaved
                    len = (len * f).toInt()
                    origin = (origin * f).toLong()
                }
                len = min(len, pcm.size)
                if (len > 0) e.loadTrack(t, len, origin, pcm)
            }
        }
    }

    private fun readWav(f: File): ShortArray {
        val bytes = f.readBytes()
        val n = max(0, (bytes.size - 44) / 2)
        val out = ShortArray(n)
        ByteBuffer.wrap(bytes, 44, n * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    private fun resample(src: ShortArray, from: Int, to: Int): ShortArray {
        if (src.isEmpty()) return src
        val n = (src.size.toLong() * to / from).toInt()
        val out = ShortArray(n)
        for (i in 0 until n) {
            val p = i.toDouble() * from / to
            val i0 = min(p.toInt(), src.size - 1)
            val i1 = min(i0 + 1, src.size - 1)
            val fr = p - i0
            out[i] = (src[i0] * (1 - fr) + src[i1] * fr).toInt().toShort()
        }
        return out
    }
}
