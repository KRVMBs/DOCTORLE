package com.example.looper

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Guarda audio como WAV (mono, 16 bits). */
object Exporter {

    class Saved(val uri: Uri?, val where: String)

    fun wavHeader(dataLen: Int, sampleRate: Int): ByteArray {
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(36 + dataLen)
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(1)                    // PCM
        buf.putShort(1)                    // mono
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray())
        buf.putInt(dataLen)
        return buf.array()
    }

    fun wavBytes(samples: ShortArray, sampleRate: Int): ByteArray {
        val dataLen = samples.size * 2
        val buf = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(wavHeader(dataLen, sampleRate))
        buf.asShortBuffer().put(samples)
        return buf.array()
    }

    fun save(ctx: Context, fileName: String, wav: ByteArray): Saved =
        saveWith(ctx, fileName) { it.write(wav) }

    /** Copia un archivo ya armado (por ejemplo una sesión grabada en streaming). */
    fun saveFile(ctx: Context, fileName: String, src: File): Saved =
        saveWith(ctx, fileName) { out -> src.inputStream().use { it.copyTo(out) } }

    /** Android 10 o superior: Música/Looper (sin permisos). Antes: carpeta de la app. */
    private fun saveWith(ctx: Context, fileName: String, writer: (OutputStream) -> Unit): Saved {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/x-wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Looper")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("No se pudo crear el archivo")
            resolver.openOutputStream(uri)?.use { writer(it) }
                ?: throw IllegalStateException("No se pudo escribir el archivo")
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return Saved(uri, "Música/Looper/$fileName")
        } else {
            val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: ctx.filesDir
            dir.mkdirs()
            val f = File(dir, fileName)
            FileOutputStream(f).use { writer(it) }
            return Saved(null, f.absolutePath)
        }
    }
}
