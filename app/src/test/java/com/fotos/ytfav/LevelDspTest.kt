package com.fotos.ytfav

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Volume igual entre vídeos: nada estoura, desligado não mexe no som e o ganho respeita busca e vídeo novo. */
class LevelDspTest {
    private fun sine(fs: Int, secs: Double, peak: Double, from: Int = 0) = DoubleArray((fs * secs).toInt()) { peak * sin(2 * PI * 1000 * (from + it) / fs) }
    private fun dsp(fs: Int, ch: Int) = LevelDsp(fs, ch).apply { enabled = true; resetAll() }

    @Test fun estouroDepoisDeSomBaixoNaoCorta() {
        for (fs in listOf(48000, 44100)) for (ch in 1..2) for (ms in listOf(10, 20, 100)) for (peak in listOf(0.25, 0.5, 0.9, 1.0)) {
            val d = dsp(fs, ch)
            val quiet = sine(fs, 3.0, 0.025); val all = quiet + sine(fs, 5.0, peak, quiet.size)
            val buf = fs * ms / 1000
            var i = 0; var top = 0f
            while (i < all.size) {
                val n = minOf(buf, all.size - i)
                val inp = FloatArray(n * ch) { all[i + it / ch].toFloat() }
                val out = FloatArray(n * ch)
                d.process(inp, out, n)
                out.forEach { top = maxOf(top, abs(it)) }
                i += n
            }
            val name = "fs=$fs ch=$ch buffer=$ms pico=$peak"
            assertEquals(name, 0L, d.clipped)
            assertTrue(name, top <= 1f)
            assertTrue("$name ganho=${d.gainDb}", d.gainDb < 3f)
        }
    }

    @Test fun desligadoSoAtrasa() {
        val fs = 48000; val ch = 2; val n = fs * 6
        val d = dsp(fs, ch); val r = java.util.Random(1)
        val inp = FloatArray(n * ch) { (r.nextInt(65536) - 32768) / 32768f * (if (it < fs * 2 * ch) 0.02f else 1f) }
        val out = FloatArray(n * ch)
        var f = 0
        while (f < n) {
            if (f == fs * 2) d.enabled = false
            val m = minOf(960, n - f); val o = FloatArray(m * ch)
            d.process(inp.copyOfRange(f * ch, (f + m) * ch), o, m); o.copyInto(out, f * ch); f += m
        }
        val late = d.lookahead * ch
        for (k in (fs * 7 / 2) * ch until n * ch) assertEquals(Math.round(inp[k - late] * 32768f), Math.round(out[k] * 32768f))
    }

    @Test fun buscaMantemOGanhoEVideoNovoZera() {
        val d = dsp(48000, 1)
        val q = sine(48000, 8.0, 0.02).map { it.toFloat() }.toFloatArray()
        d.process(q, FloatArray(q.size), q.size)
        val g = d.gainDb
        assertTrue(g > 6f)
        d.requestReset(LevelDsp.SOFT); d.process(FloatArray(4800), FloatArray(4800), 4800)
        assertEquals(g, d.gainDb, 0.01f)
        d.requestReset(LevelDsp.HARD); d.process(FloatArray(480), FloatArray(480), 480)
        assertEquals(0f, d.gainDb, 0.01f)
    }
}
