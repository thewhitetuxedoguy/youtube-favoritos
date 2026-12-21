package com.fotos.ytfav

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/**
 * Volume igual entre vídeos, sem Android no meio (dá para testar no computador).
 *
 * - Mede a altura do som como as TVs (ITU-R BS.1770): filtro K, blocos de 100 ms,
 *   janela curta de 3 s e um nível de base do vídeo feito só com os trechos com som.
 * - Acerta o ganho devagar: tolerância de 1,5 dB, sobe no máximo 1 dB/s e desce até 3 dB/s.
 *   Nos 3 primeiros segundos com som de um vídeo novo, ajusta mais rápido.
 * - Pausas e silêncio não mexem no ganho.
 * - Se o nível de base ficou preso numa abertura alta, mede de novo quando o som bem mais baixo já durou
 *   tanto quanto ela (de 8 a 30 s). Um trecho calmo curto no meio do vídeo não conta.
 * - Guarda 5 ms de som para ver os picos antes e baixa o ganho de todos os canais juntos,
 *   em ponto flutuante, antes de voltar aos 16 bits: nenhuma amostra passa do máximo.
 * - Desligado, não mede nem calcula nada: o som só passa pelo atraso de 5 ms.
 *
 * Tudo roda na thread do áudio. Pedidos de fora (vídeo novo, busca) chegam por [requestReset].
 */
class LevelDsp(val rate: Int, val ch: Int) {
    companion object {
        /** Alvo em LUFS. Perto do antigo −20 dBFS RMS em estéreo; recalibrar ouvindo fala e música. */
        const val TARGET_LUFS = -18f
        const val MAX_DB = 12f
        /** Tolerância: só começa a mexer quando passa disso, e para perto do alvo. */
        const val TOL_DB = 1.5f
        const val LOOKAHEAD_MS = 5
        /** Teto antes da conversão para 16 bits (1,0 = o máximo digital). */
        const val CEIL = 1f
        /** Espera, em blocos de 100 ms, para medir a base de novo com som acima de [RELEARN_LUFS] e bem abaixo dela. */
        const val RELEARN_BLOCKS = 80
        const val RELEARN_MAX = 300
        /** Quanto abaixo da base: no começo do vídeo e depois dele. */
        const val RELEARN_START_LU = 10f
        const val RELEARN_LU = 20f
        const val RELEARN_LUFS = -40f
        /** No primeiro minuto de som (em blocos) a base ainda pode ser só a abertura do vídeo. */
        const val START_BLOCKS = 600
        const val SOFT = 1
        const val HARD = 2
    }

    @Volatile var enabled = false
    private val pending = java.util.concurrent.atomic.AtomicInteger(0)
    /** Vídeo novo ([HARD]) ou busca e troca de qualidade do mesmo vídeo ([SOFT]). */
    fun requestReset(kind: Int) { pending.accumulateAndGet(kind) { a, b -> maxOf(a, b) } }

    /** Atraso de antecipação, em quadros (5 ms). É o único atraso que o volume igual põe no som. */
    val lookahead = (rate * LOOKAHEAD_MS / 1000).coerceAtLeast(1)
    private val L = lookahead

    // Antecipação: linha de atraso, menor ganho da janela e média móvel do ganho.
    private val delay = FloatArray(L * ch)
    private var dPos = 0
    private val qMask = Integer.highestOneBit(L + 2) * 2 - 1
    private val qIdx = IntArray(qMask + 1)
    private val qVal = FloatArray(qMask + 1)
    private var qHead = 0
    private var qTail = 0
    private var frameNo = 0
    private val hRing = FloatArray(L) { 1f }
    private var hPos = 0
    private var hSum = L.toDouble()
    private var limG = 1.0
    /** Nenhum pico acima do teto na janela: o limitador descansa e só o atraso anda. */
    private var idle = true
    private var clean = 0
    private val relCoef = 1 - exp(-1.0 / (0.08 * rate))

    // Ganho do volume igual.
    var gainDb = 0f; private set
    private var mix = 0f
    private var applied = 1.0
    private var target = 1.0
    private var targetDirty = true
    private val mixStep = 1f / (0.3f * rate) // liga e desliga em 300 ms de áudio
    private val smooth = 1 - exp(-1.0 / (0.05 * rate))
    private var moving = false

    // Filtro K (duas etapas) por canal.
    private val sh = shelf(rate)
    private val sB0 = sh[0]; private val sB1 = sh[1]; private val sB2 = sh[2]; private val sA1 = sh[3]; private val sA2 = sh[4]
    private val hp = highPass(rate) // o numerador é sempre 1, −2, 1
    private val hA1 = hp[0]; private val hA2 = hp[1]
    private val kz = DoubleArray(ch * 4)

    // Blocos de 100 ms.
    private val blockLen = (rate / 10).coerceAtLeast(1)
    private var blockPos = 0
    private var blockE = 0.0
    private val recent = DoubleArray(30)
    private var recentPos = 0
    private var recentN = 0
    private var integ = 0.0
    private var integN = 0
    private var activeBlocks = 0
    private var heard = 0 // blocos com som desde o começo do vídeo, até START_BLOCKS
    private var below = 0 // blocos com som bem abaixo da base desde o último perto dela

    private val frame = FloatArray(ch)
    private var paused = false

    /** Amostras que precisaram de corte antes dos 16 bits (deve ficar em zero; só para teste). */
    var clipped = 0L; private set

    /** Processa [frames] quadros intercalados de [inp] (−1..1) em [out]. */
    fun process(inp: FloatArray, out: FloatArray, frames: Int) {
        applyPending()
        val on = enabled
        if (!on && mix == 0f && applied == 1.0 && idle) { paused = true; passThrough(inp, out, frames); return }
        // Ficou desligado sem medir: descarta o resto de bloco antigo e segue com a base e o ganho deste vídeo.
        if (paused) { paused = false; softReset() }
        val x = frame
        for (f in 0 until frames) {
            val base = f * ch
            for (c in 0 until ch) x[c] = inp[base + c]
            measure(x)
            step(x, out, base, on)
        }
    }

    /** Desligado e já assentado: só o atraso de 5 ms, para ligar e desligar sem pulo no som. */
    private fun passThrough(inp: FloatArray, out: FloatArray, frames: Int) {
        val n = frames * ch
        var i = 0; var d = dPos * ch
        while (i < n) {
            val k = minOf(n - i, delay.size - d)
            System.arraycopy(delay, d, out, i, k)
            System.arraycopy(inp, i, delay, d, k)
            i += k; d += k
            if (d == delay.size) d = 0
        }
        dPos = d / ch
    }

    /** Fim do fluxo: devolve os 5 ms que ficaram guardados. */
    fun drain(out: FloatArray): Int {
        val z = FloatArray(ch)
        for (f in 0 until L) { stepLimiter(z, out, f * ch) }
        return L
    }

    /** Busca: descarta o que estava guardado e o bloco pela metade. */
    fun flush() { softReset(); clearLimiter() }

    fun resetAll() {
        hardReset(); clearLimiter(); gainDb = 0f; applied = 1.0; mix = if (enabled) 1f else 0f
        targetDirty = true; pending.set(0)
    }

    private fun applyPending() {
        when (pending.getAndSet(0)) { HARD -> hardReset(); SOFT -> softReset() }
    }

    private fun hardReset() {
        softReset(); integ = 0.0; integN = 0; activeBlocks = 0; heard = 0; below = 0; moving = false
        gainDb = 0f; targetDirty = true // o ganho aplicado volta suave, em 50 ms
    }

    private fun softReset() {
        blockPos = 0; blockE = 0.0; kz.fill(0.0); recent.fill(0.0); recentPos = 0; recentN = 0
    }

    private fun clearLimiter() {
        delay.fill(0f); dPos = 0; idle = true
    }

    /** Apareceu um pico: volta a procurar o menor ganho, partindo de uma janela sem nenhum corte. */
    private fun wakeLimiter() {
        idle = false; clean = 0
        qIdx[0] = 0; qVal[0] = 1f; qHead = 0; qTail = 1; frameNo = 1
        hRing.fill(1f); hPos = 0; hSum = L.toDouble(); limG = 1.0
    }

    private fun step(x: FloatArray, out: FloatArray, base: Int, on: Boolean) {
        // Liga e desliga pelo tempo de áudio.
        val m = if (on) minOf(1f, mix + mixStep) else maxOf(0f, mix - mixStep)
        if (m != mix) { mix = m; targetDirty = true }
        if (targetDirty) { target = if (mix == 0f || gainDb == 0f) 1.0 else 10.0.pow(gainDb * mix / 20.0); targetDirty = false }
        if (applied != target) {
            applied += (target - applied) * smooth
            if (abs(target - applied) < 1e-6) applied = target
        }
        if (applied != 1.0) { val g = applied.toFloat(); for (c in 0 until ch) x[c] *= g }
        stepLimiter(x, out, base)
    }

    private fun stepLimiter(x: FloatArray, out: FloatArray, base: Int) {
        var pk = 0f
        for (c in 0 until ch) { val a = abs(x[c]); if (a > pk) pk = a }
        val d = dPos * ch
        if (idle) {
            if (pk <= CEIL) {
                for (c in 0 until ch) { out[base + c] = delay[d + c]; delay[d + c] = x[c] }
                dPos++; if (dPos == L) dPos = 0
                return
            }
            wakeLimiter()
        }
        val r = if (pk > CEIL) CEIL / pk else 1f
        if (r == 1f) clean++ else clean = 0
        // Menor ganho pedido entre este quadro e os L à frente do que vai sair.
        while (qTail != qHead && qVal[(qTail - 1) and qMask] >= r) qTail--
        qIdx[qTail and qMask] = frameNo; qVal[qTail and qMask] = r; qTail++
        while (frameNo - qIdx[qHead and qMask] > L) qHead++
        val h = qVal[qHead and qMask]
        // Média móvel: desce suave, sem degrau, e chega ao valor pedido a tempo.
        hSum += h - hRing[hPos]; hRing[hPos] = h; hPos++
        if (hPos == L) { hPos = 0; if ((frameNo and 0xFFFF) < L) hSum = hRing.sumOf { it.toDouble() } }
        val s = minOf(1.0, hSum / L)
        limG = if (s <= limG) s else if (s - limG < 2e-5) s else limG + (s - limG) * relCoef
        val lg = limG.toFloat()
        for (c in 0 until ch) {
            var y = if (lg == 1f) delay[d + c] else delay[d + c] * lg
            if (y > CEIL + 1e-5f || y < -CEIL - 1e-5f) clipped++
            if (y > CEIL) y = CEIL else if (y < -CEIL) y = -CEIL // só por arredondamento
            out[base + c] = y
            delay[d + c] = x[c]
        }
        dPos++; if (dPos == L) dPos = 0
        frameNo++
        // O último pico já saiu da janela e da média, e o ganho voltou a 1: pode descansar.
        if (clean > 2 * L && lg == 1f) idle = true
    }

    private fun measure(x: FloatArray) {
        var e = 0.0
        for (c in 0 until ch) {
            val k = c * 4
            val v = x[c].toDouble()
            // Etapa 1: realce dos agudos (cabeça). Forma direta II transposta.
            val y1 = sB0 * v + kz[k]
            kz[k] = sB1 * v - sA1 * y1 + kz[k + 1]
            kz[k + 1] = sB2 * v - sA2 * y1
            // Etapa 2: corta o grave muito baixo.
            val y2 = y1 + kz[k + 2]
            kz[k + 2] = -2 * y1 - hA1 * y2 + kz[k + 3]
            kz[k + 3] = y1 - hA2 * y2
            e += y2 * y2
        }
        blockE += e
        if (++blockPos >= blockLen) { block(blockE / blockLen); blockPos = 0; blockE = 0.0 }
    }

    private fun lufs(e: Double) = if (e <= 1e-12) -120f else (-0.691 + 10 * log10(e)).toFloat()

    private fun block(e: Double) {
        recent[recentPos] = e; recentPos = (recentPos + 1) % recent.size
        if (recentN < recent.size) recentN++
        // Momentâneo (400 ms) e curto prazo (3 s).
        var e4 = 0.0; val n4 = minOf(4, recentN)
        for (i in 1..n4) e4 += recent[(recentPos - i + recent.size) % recent.size]
        e4 /= n4
        var st = 0.0
        for (i in 0 until recentN) st += recent[i]
        st /= recentN
        val mom = lufs(e4)
        if (mom > -50f && heard < START_BLOCKS) heard++
        // Som de verdade, mas muito abaixo da base por tanto tempo quanto o que veio antes: a base é de um trecho que já
        // passou, como uma abertura alta. Mede de novo, e o ganho segue no ritmo normal. Pausas não contam nem zeram a conta.
        if (integN > 0 && mom > RELEARN_LUFS) {
            if (mom > lufs(integ) - (if (heard < START_BLOCKS) RELEARN_START_LU else RELEARN_LU)) below = 0
            else if (++below >= (heard - below).coerceIn(RELEARN_BLOCKS, RELEARN_MAX)) { integ = 0.0; integN = 0; below = 0 }
        }
        val active = mom > -50f && (integN == 0 || mom > lufs(integ) - 20f)
        if (!active) return // pausa ou silêncio: não mexe
        if (integN < 100) { integ = (integ * integN + e4) / (integN + 1); integN++ } else integ += (e4 - integ) / 300
        activeBlocks++
        // Base do vídeo, puxada para baixo se um trecho de 3 s ou um estouro de 400 ms ficar bem mais alto.
        val est = maxOf(lufs(integ), lufs(st) - 4f, mom - 6f)
        val want = (TARGET_LUFS - est).coerceIn(-MAX_DB, MAX_DB)
        val fast = activeBlocks <= 30
        val diff = want - gainDb
        // Quanto o som de agora sai acima do alvo com o ganho atual: estouro baixa já.
        val loud = mom + gainDb - TARGET_LUFS > 6f
        if (!fast && !loud) {
            if (!moving && abs(diff) <= TOL_DB) return
            moving = abs(diff) > 0.25f
            if (!moving) return
        }
        val up = if (fast) 0.4f else 0.1f     // 4 dB/s no começo, depois 1 dB/s
        val down = if (loud) 2f else if (fast) 0.6f else 0.3f // estouro: 20 dB/s; senão 6 ou 3 dB/s
        gainDb += diff.coerceIn(-down, up)
        targetDirty = true
    }

    /** Coeficientes do filtro K para qualquer taxa (mesmos valores da libebur128). */
    private fun shelf(fs: Int): DoubleArray {
        val f0 = 1681.974450955533; val g = 3.999843853973347; val q = 0.7071752369554196
        val k = tan(Math.PI * f0 / fs); val vh = 10.0.pow(g / 20); val vb = vh.pow(0.4996667741545416)
        val a0 = 1 + k / q + k * k
        return doubleArrayOf((vh + vb * k / q + k * k) / a0, 2 * (k * k - vh) / a0, (vh - vb * k / q + k * k) / a0,
            2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
    }

    private fun highPass(fs: Int): DoubleArray {
        val f0 = 38.13547087602444; val q = 0.5003270373238773
        val k = tan(Math.PI * f0 / fs); val a0 = 1 + k / q + k * k
        return doubleArrayOf(2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
    }
}
