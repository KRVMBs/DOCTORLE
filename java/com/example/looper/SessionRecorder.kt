package com.example.looper

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.min

/**
 * Graba en streaming (directo al disco) lo que sale por los audífonos.
 * El hilo de audio solo copia a un buffer circular; otro hilo escribe el archivo.
 */
class SessionRecorder(private val file: File, private val sr: Int) {
    private val ring = ShortArray(sr * 8)
    @Volatile private var w = 0L
    @Volatile private var r = 0L
    @Volatile private var active = false
    @Volatile var frames = 0L; private set
    private var raf: RandomAccessFile? = null
    private var thread: Thread? = null

    fun start() {
        val f = RandomAccessFile(file, "rw")
        f.setLength(0)
        f.write(ByteArray(44))          // cabecera provisoria
        raf = f
        active = true
        thread = Thread {
            val bytes = ByteArray(16384 * 2)
            while (active || r < w) {
                val avail = (w - r).toInt()
                if (avail <= 0) {
                    try { Thread.sleep(10) } catch (_: InterruptedException) {}
                    continue
                }
                val n = min(avail, 16384)
                val base = r
                for (i in 0 until n) {
                    val v = ring[((base + i) % ring.size).toInt()].toInt()
                    bytes[2 * i] = v.toByte()
                    bytes[2 * i + 1] = (v shr 8).toByte()
                }
                try { f.write(bytes, 0, n * 2) } catch (_: Exception) {}
                r = base + n
                frames += n
            }
        }.also { it.start() }
    }

    /** Se llama desde el hilo de audio. */
    fun push(buf: ShortArray, n: Int) {
        if (!active) return
        val ww = w
        if (ww - r + n > ring.size) return      // disco lento: se descarta para no cortar el audio
        for (i in 0 until n) ring[((ww + i) % ring.size).toInt()] = buf[i]
        w = ww + n
    }

    /** Termina, escribe la cabecera final y devuelve el archivo (o null si quedó vacío). */
    fun finish(): File? {
        active = false
        try { thread?.join(5000) } catch (_: InterruptedException) {}
        val f = raf ?: return null
        try {
            f.seek(0)
            f.write(Exporter.wavHeader((frames * 2).toInt(), sr))
            f.close()
        } catch (_: Exception) {}
        if (frames <= 0L) { file.delete(); return null }
        return file
    }
}
