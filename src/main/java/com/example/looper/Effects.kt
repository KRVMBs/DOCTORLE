package com.example.looper

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.tan
import kotlin.math.tanh

/**
 * Efectos del master controlados por un pad XY.
 * x e y van de 0 a 1. Solo suena mientras `active` sea true (se apaga con un fundido corto).
 * Efectos: 0 Distort, 1 Lo-Fi, 2 Flanger, 3 Phaser, 4 Filter, 5 Delay, 6 Reverb, 7 Ring, 8 Trem.
 */
class MasterFx(private val sr: Int) {
    @Volatile var effect = 0
    @Volatile var x = 0.5f
    @Volatile var y = 0.5f
    @Volatile var active = false

    private var px = 0.5f
    private var py = 0.5f
    private var amt = 0f
    private var lastEffect = -1
    private var bypassed = true
    private var phase = 0.0

    private var holdCount = 0
    private var held = 0f
    private var lp = 0f
    private var low = 0f
    private var band = 0f

    private val dl = FloatArray(sr)
    private var dw = 0
    private var dTime = 0.3f * sr
    private val apZ = FloatArray(4)
    private var pPhase = 0f

    private class Comb(size: Int) {
        val buf = FloatArray(size)
        var idx = 0
        var store = 0f
        fun process(inp: Float, fb: Float, damp: Float): Float {
            val o = buf[idx]
            store = o * (1f - damp) + store * damp
            buf[idx] = inp + store * fb
            idx++
            if (idx >= buf.size) idx = 0
            return o
        }
        fun clear() { buf.fill(0f); idx = 0; store = 0f }
    }

    private class AllPass(size: Int) {
        val buf = FloatArray(size)
        var idx = 0
        fun process(inp: Float): Float {
            val b = buf[idx]
            val o = -inp + b
            buf[idx] = inp + b * 0.5f
            idx++
            if (idx >= buf.size) idx = 0
            return o
        }
        fun clear() { buf.fill(0f); idx = 0 }
    }

    private val combs = arrayOf(Comb(1116), Comb(1188), Comb(1277), Comb(1356))
    private val aps = arrayOf(AllPass(556), AllPass(441))

    private fun reset() {
        dl.fill(0f); dw = 0
        combs.forEach { it.clear() }
        aps.forEach { it.clear() }
        apZ.fill(0f)
        lp = 0f; low = 0f; band = 0f
        phase = 0.0; held = 0f; holdCount = 0
        pPhase = 0f
    }

    /** Procesa una muestra normalizada (-1 a 1). */
    fun process(inp: Float): Float {
        if (!active && amt < 0.001f) { bypassed = true; return inp }
        if (bypassed) { reset(); bypassed = false; lastEffect = effect }
        if (effect != lastEffect) { reset(); lastEffect = effect }
        px += (x - px) * 0.003f
        py += (y - py) * 0.003f
        amt += ((if (active) 1f else 0f) - amt) * 0.004f

        val wet = when (effect) {
            0 -> distort(inp)
            1 -> lofi(inp)
            2 -> flanger(inp)
            3 -> phaser(inp)
            4 -> filter(inp)
            5 -> delay(inp)
            6 -> reverb(inp)
            7 -> ring(inp)
            8 -> trem(inp)
            9 -> pitch(inp)
            else -> inp
        }
        val out = inp * (1f - amt) + wet * amt
        return if (out.isFinite()) out else { reset(); 0f }
    }

    private fun lfo(rateHz: Float): Float {
        phase += 2.0 * PI * rateHz / sr
        if (phase > 2.0 * PI) phase -= 2.0 * PI
        return ((sin(phase) + 1.0) / 2.0).toFloat()
    }

    private fun readDelay(d: Float): Float {
        var rp = dw - d
        while (rp < 0f) rp += dl.size
        val i0 = rp.toInt() % dl.size
        val f = rp - rp.toInt()
        val i1 = (i0 + 1) % dl.size
        return dl[i0] * (1f - f) + dl[i1] * f
    }

    private fun advance() { dw++; if (dw >= dl.size) dw = 0 }

    private fun distort(inp: Float): Float {
        val g = 1f + px * 40f
        val v = tanh(inp * g)
        val a = 0.05f + py * 0.95f
        lp += a * (v - lp)
        return lp * 0.7f
    }

    private fun lofi(inp: Float): Float {
        val bits = 16f - px * 12f
        val levels = 2f.pow(bits - 1f)
        val factor = 1 + (py * 30f).toInt()
        if (holdCount <= 0) {
            held = round(inp * levels) / levels
            holdCount = factor
        }
        holdCount--
        return held
    }

    private fun flanger(inp: Float): Float {
        val l = lfo(0.1f + px * 4f)
        val dSamp = (1f + l * (1f + py * 6f)) * sr / 1000f
        val del = readDelay(dSamp)
        dl[dw] = inp + del * 0.5f * py
        advance()
        return (inp + del) * 0.6f
    }

    private fun phaser(inp: Float): Float {
        val l = lfo(0.1f + px * 4f)
        val fc = 200f + l * (500f + py * 4000f)
        val t = tan(PI * fc / sr).toFloat()
        val a = (t - 1f) / (t + 1f)
        var s = inp
        for (k in 0 until 4) {
            val yv = -a * s + apZ[k]
            apZ[k] = s + a * yv
            s = yv
        }
        return 0.5f * (inp + s)
    }

    private fun filter(inp: Float): Float {
        val fc = 100f * 2f.pow(px * 6.3f)
        val f = 2f * sin(PI.toFloat() * fc / sr)
        val q = 2f * (1f - 0.95f * py)
        low += f * band
        val high = inp - low - q * band
        band += f * high
        return low
    }

    private fun delay(inp: Float): Float {
        val target = ((0.05f + px * 0.75f) * sr).coerceIn(10f, dl.size - 4f)
        dTime += (target - dTime) * 0.0005f
        val del = readDelay(dTime)
        dl[dw] = inp + del * (py * 0.85f)
        advance()
        return inp + del * 0.7f
    }

    private fun reverb(inp: Float): Float {
        val fb = 0.7f + px * 0.28f
        val i2 = inp * 0.25f
        var r = 0f
        for (c in combs) r += c.process(i2, fb, 0.3f)
        for (a in aps) r = a.process(r)
        return inp * 0.8f + r * (0.3f + py * 2f)
    }

    private fun ring(inp: Float): Float {
        val fc = 50f * 2f.pow(px * 5.3f)
        phase += 2.0 * PI * fc / sr
        if (phase > 2.0 * PI) phase -= 2.0 * PI
        val m = sin(phase).toFloat()
        return inp * (1f - py) + inp * m * py
    }

    /** Pitch shifter: x = de -12 a +12 semitonos (centro = 0), y = cantidad de efecto. */
    private fun pitch(inp: Float): Float {
        val semis = (px - 0.5f) * 24f
        val ratio = 2f.pow(semis / 12f)
        val w = sr * 0.05f
        pPhase += (1f - ratio) / w
        if (pPhase >= 1f) pPhase -= 1f
        if (pPhase < 0f) pPhase += 1f
        val p1 = pPhase
        var p2 = pPhase + 0.5f
        if (p2 >= 1f) p2 -= 1f
        val s1 = sin(PI * p1).toFloat()
        val s2 = sin(PI * p2).toFloat()
        val o = readDelay(1f + p1 * w) * (s1 * s1) + readDelay(1f + p2 * w) * (s2 * s2)
        dl[dw] = inp
        advance()
        val mix = 0.3f + 0.7f * py
        return inp * (1f - mix) + o * mix
    }

    private fun trem(inp: Float): Float {
        val l = lfo(1f + px * 15f)
        return inp * (1f - py * l)
    }
}
