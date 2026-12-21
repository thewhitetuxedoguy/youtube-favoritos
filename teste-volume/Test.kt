import com.fotos.ytfav.LevelDsp
import kotlin.math.*

fun sine(fs: Int, secs: Double, peak: Double, ph0: Long): DoubleArray = DoubleArray((fs*secs).toInt()) { i -> peak*sin(2*PI*1000*(ph0+i)/fs) }

fun run(fs: Int, ch: Int, bufMs: Int, loudPeak: Double): String {
    val d = LevelDsp(fs, ch); d.enabled = true; d.resetAll()
    val quiet = sine(fs, 3.0, 0.025, 0); val loud = sine(fs, 5.0, loudPeak, quiet.size.toLong())
    val all = quiet + loud
    val buf = fs*bufMs/1000
    var maxGain = 0f; var i = 0; var outN = 0
    var peakOut = 0.0
    var gAt1s = Float.NaN
    while (i < all.size) {
        val n = minOf(buf, all.size - i)
        val inp = FloatArray(n*ch); for (f in 0 until n) for (c in 0 until ch) inp[f*ch+c] = (Math.round(all[i+f]*32767)/32768.0).toFloat()
        val out = FloatArray(n*ch); d.process(inp, out, n); outN += n
        for (v in out) peakOut = max(peakOut, abs(v.toDouble()))
        maxGain = max(maxGain, d.gainDb); i += n
        if (i >= quiet.size && gAt1s.isNaN() && i >= quiet.size + fs) gAt1s = d.gainDb
    }
    val tail = FloatArray(d.lookahead*ch); outN += d.drain(tail)
    return "fs=$fs ch=$ch buf=${bufMs}ms pico=${loudPeak}: cortes=${d.clipped} ganhoMax=${"%.2f".format(maxGain)}dB picoSaida=${"%.4f".format(peakOut)} quadros ${outN-all.size-d.lookahead} ganho1sDepois=${"%.1f".format(gAt1s)} final=${"%.1f".format(d.gainDb)}"
}

fun passthrough(): String {
    val fs = 48000; val ch = 2
    val d = LevelDsp(fs, ch); d.enabled = true; d.resetAll()
    val r = java.util.Random(1)
    val n = fs * 6
    val inp = FloatArray(n*ch) { (r.nextInt(65536) - 32768) / 32768f * (if (it < fs*2*ch) 0.02f else 1f) }
    val out = FloatArray(n*ch)
    val blk = 960
    var f = 0
    while (f < n) { if (f == fs*2) d.enabled = false; val m = minOf(blk, n-f); val o = FloatArray(m*ch); d.process(inp.copyOfRange(f*ch,(f+m)*ch), o, m); o.copyInto(out, f*ch); f += m }
    // depois de 1 s desligado, a saída deve ser a entrada atrasada de 5 ms, igual amostra a amostra
    val L = d.lookahead; var diff = 0
    for (k in (fs*3+fs/2)*ch until n*ch) if (Math.round(out[k]*32768f) != Math.round(inp[k - L*ch]*32768f)) diff++
    return "desligado: amostras diferentes da entrada = $diff (atraso ${L} quadros = ${L*1000.0/fs} ms), cortes=${d.clipped}"
}

fun seekAndTrack(): String {
    val fs = 48000; val d = LevelDsp(fs, 1); d.enabled = true; d.resetAll()
    val q = sine(fs, 8.0, 0.02, 0); val f = FloatArray(q.size) { q[it].toFloat() }; val o = FloatArray(f.size)
    d.process(f, o, f.size); val g1 = d.gainDb
    d.requestReset(LevelDsp.SOFT); d.process(FloatArray(4800){0f}, FloatArray(4800), 4800); val g2 = d.gainDb
    d.requestReset(LevelDsp.HARD); d.process(FloatArray(480){0f}, FloatArray(480), 480); val g3 = d.gainDb
    return "ganho depois de 8 s baixo=${"%.2f".format(g1)} dB; após busca=${"%.2f".format(g2)} dB; após vídeo novo=${"%.2f".format(g3)} dB"
}

fun main() {
    for (fs in listOf(48000, 44100)) for (ch in listOf(1, 2)) for (b in listOf(10, 20, 100)) for (p in listOf(0.25, 0.5, 0.9, 1.0)) println(run(fs, ch, b, p))
    println(passthrough())
    println(seekAndTrack()); dbg()
}

fun dbg() {
    val fs = 48000; val ch = 2
    val d = LevelDsp(fs, ch); d.enabled = true; d.resetAll()
    val r = java.util.Random(1); val n = fs*6
    val inp = FloatArray(n*ch) { (r.nextInt(65536) - 32768) / 32768f * (if (it < fs*2*ch) 0.02f else 1f) }
    val out = FloatArray(n*ch); var f = 0
    while (f < n) { if (f == fs*2) d.enabled = false; val m = minOf(960, n-f); val o = FloatArray(m*ch); d.process(inp.copyOfRange(f*ch,(f+m)*ch), o, m); o.copyInto(out, f*ch); f += m }
    val L = d.lookahead
    for (k in listOf(fs*3*ch, fs*4*ch, fs*5*ch+7, n*ch-1)) println("k=$k in=${inp[k-L*ch]} out=${out[k]} ratio=${out[k]/inp[k-L*ch]}")
    for (name in listOf("applied","limG","mix","target")) { val fld = LevelDsp::class.java.getDeclaredField(name); fld.isAccessible = true; println("$name=${fld.get(d)}") }
}
