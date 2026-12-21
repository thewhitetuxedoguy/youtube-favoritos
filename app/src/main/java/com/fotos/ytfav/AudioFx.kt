package com.fotos.ytfav

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow

/** Como está o som agora, para a tela mostrar o que vale de fato e não só o que foi escolhido. */
enum class FxState { OFF, ON, PARTIAL, UNAVAILABLE, FILE_OFF }
data class FxStatus(val state: FxState, val note: String = "") {
    /** Linha curta para a tela, ou null quando está tudo normal. */
    fun line(): String? = when (state) {
        FxState.PARTIAL -> "Parcial: $note"
        FxState.UNAVAILABLE -> "Indisponível agora neste celular"
        FxState.FILE_OFF -> "Inativo neste arquivo"
        else -> null
    }
}

/**
 * Som do player:
 * - Volume estável (chave principal): compressor e limitador do Android, com força, reforço e reação.
 *   Opções: 3 faixas, foco na voz, modo noite, teto e volume igual entre vídeos. Com a chave
 *   desligada, tudo isso fica parado (as escolhas ficam guardadas para quando religar).
 * - Realce de voz: independente da chave principal. Corta o grave abafado e sobe a faixa das falas.
 * - Volume igual entre vídeos: [LevelProcessor], no caminho do som do próprio player.
 */
object AudioFx {
    private const val TAG = "AudioFx"
    private var dp: DynamicsProcessing? = null
    private var session = 0
    private var settings: Settings? = null
    /** O que está aplicado no efeito do Android agora. */
    private var applied: Fx? = null
    @Volatile private var local = false
    @Volatile private var built = FxStatus(FxState.OFF)
    /** O volume igual do player do app (um por player). */
    @Volatile var level: LevelProcessor? = null
    val status = MutableStateFlow(FxStatus(FxState.OFF))

    /** Por força: proporção de compressão, a partir de quantos dB começa a agir e o ganho que compensa. */
    private val LEVELS = listOf(
        Triple(2f, -20f, 3f),   // leve: só tira os picos mais grosseiros
        Triple(3f, -26f, 6f),   // média
        Triple(5f, -32f, 10f),  // forte: fala baixa sobe, grito desce
        Triple(10f, -38f, 14f), // máxima: quase tudo no mesmo nível
    )
    /** Por reação: ataque e soltura em milissegundos. */
    private val SPEEDS = listOf(25f to 700f, 8f to 250f, 2f to 90f)
    /** Teto: alto, médio e baixo (dB abaixo do máximo). */
    val CEILINGS = listOf(-3f, -6f, -10f)

    /** Só o que mexe no som. Mudar tema ou outra preferência não recria o efeito. */
    private data class Fx(
        val steady: Boolean, val night: Boolean, val voice: Boolean, val bands: Int,
        val level: Int, val speed: Int, val boost: Float, val ceiling: Float, val focus: Boolean,
    ) {
        val preEq get() = voice || night
        /** O formato do efeito: se não mudar, dá para só ajustar o efeito que já existe. */
        val shape get() = Triple(preEq, steady, if (steady) bands else 0)
        val any get() = steady || voice
    }

    private fun fileOk(s: Settings) = !local || s.fxDownloads

    /** Força que vale de fato: o modo noite usa pelo menos Forte. */
    fun effectiveLevel(s: Settings) = if (s.steadyVolume && s.nightMode) maxOf(s.steadyLevel, 2) else s.steadyLevel.coerceIn(0, 3)
    /** Reforço que vale de fato: com o teto ligado, no máximo +6. */
    fun effectiveBoost(s: Settings) = if (s.ceilingOn) minOf(s.steadyBoost, 6) else s.steadyBoost
    /** Teto que vale de fato, em dB: −1 sem teto; o modo noite usa pelo menos −6. */
    fun effectiveCeiling(s: Settings): Float {
        var c = if (s.ceilingOn) CEILINGS[s.ceilingLevel.coerceIn(0, 2)] else -1f
        if (s.steadyVolume && s.nightMode) c = minOf(c, -6f)
        return c
    }

    private fun fx(s: Settings): Fx {
        val ok = fileOk(s)
        val steady = s.steadyVolume && ok
        val night = steady && s.nightMode
        return Fx(
            steady = steady, night = night, voice = s.voiceBoost && ok,
            bands = if (s.steadyMulti || s.voiceFocus) 3 else 1,
            level = effectiveLevel(s), speed = s.steadySpeed.coerceIn(0, 2),
            boost = effectiveBoost(s).toFloat(), ceiling = effectiveCeiling(s), focus = s.voiceFocus,
        )
    }

    fun attach(sessionId: Int) {
        if (sessionId == session && dp != null) return
        session = sessionId
        applied = null
        update()
    }

    fun apply(s: Settings) { settings = s; update() }

    /** O item que está tocando é um download (arquivo no celular). */
    fun setLocal(isLocal: Boolean) {
        if (isLocal == local) return
        local = isLocal
        update()
    }

    fun release() { runCatching { dp?.release() }; dp = null; applied = null }

    private fun update() {
        val s = settings ?: return
        // Volume igual entre vídeos: só com a chave principal ligada.
        level?.enabled = s.steadyVolume && s.steadyTarget && fileOk(s)
        val want = fx(s)
        val cur = dp
        when {
            session <= 0 || !want.any -> { release(); built = FxStatus(FxState.OFF) }
            want == applied && cur != null -> Unit
            cur != null && applied?.shape == want.shape -> {
                val miss = setParams(cur, want)
                applied = want
                built = if (miss.isEmpty()) FxStatus(FxState.ON) else FxStatus(FxState.PARTIAL, miss.joinToString(", "))
            }
            else -> build(want)
        }
        publish()
    }

    /** Junta o estado do efeito do Android e o do volume igual numa linha para a tela. */
    fun publish() {
        val s = settings ?: return
        val asked = s.steadyVolume || s.voiceBoost
        val lv = level
        status.value = when {
            asked && !fileOk(s) -> FxStatus(FxState.FILE_OFF)
            built.state == FxState.ON && s.steadyVolume && s.steadyTarget && lv?.unsupported == true ->
                FxStatus(FxState.PARTIAL, "o volume igual entre vídeos não age neste formato de som")
            else -> built
        }
    }

    private fun build(e: Fx) {
        release()
        var fx: DynamicsProcessing? = null
        try {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                e.preEq, if (e.preEq) 4 else 0, e.steady, if (e.steady) e.bands else 0, false, 0, e.steady,
            ).build()
            // O Android adapta a configuração a todos os canais da saída.
            fx = DynamicsProcessing(0, session, config)
            val miss = setParams(fx, e)
            val rc = fx.setEnabled(true)
            if (rc != AudioEffect.SUCCESS || !fx.enabled) {
                Log.w(TAG, "efeito não ligou: $rc")
                fx.release(); built = FxStatus(FxState.UNAVAILABLE); return
            }
            dp = fx; applied = e
            built = if (miss.isEmpty()) FxStatus(FxState.ON) else FxStatus(FxState.PARTIAL, miss.joinToString(", "))
        } catch (t: Throwable) {
            Log.w(TAG, "efeito de som indisponível neste celular", t)
            runCatching { fx?.release() }
            dp = null; applied = null
            built = FxStatus(FxState.UNAVAILABLE)
        }
    }

    /** Ajusta cada etapa em todos os canais. Devolve o nome das etapas que o celular recusou. */
    private fun setParams(fx: DynamicsProcessing, e: Fx): List<String> {
        val miss = mutableListOf<String>()
        if (e.preEq) runCatching {
            // Faixas: até 150 Hz, 150 Hz a 1 kHz, 1 a 4 kHz, acima de 4 kHz.
            val low = (if (e.voice) -6f else 0f) + (if (e.night) -8f else 0f)
            val mid = if (e.voice) 4f else 0f
            val eq = DynamicsProcessing.Eq(true, true, 4)
            listOf(150f to low, 1000f to 0f, 4000f to mid, 20000f to (if (e.voice) 1f else 0f)).forEachIndexed { i, (cut, gain) ->
                eq.setBand(i, DynamicsProcessing.EqBand(true, cut, gain))
            }
            fx.setPreEqAllChannelsTo(eq)
        }.onFailure { Log.w(TAG, "eq", it); miss += if (e.voice) "realce de voz" else "filtro de graves do modo noite" }
        if (e.steady) {
            val (ratio, thr, makeup) = LEVELS[e.level.coerceIn(0, 3)]
            val (att, rel) = SPEEDS[e.speed]
            runCatching {
                val mbc = DynamicsProcessing.Mbc(true, true, e.bands)
                if (e.bands == 1) {
                    mbc.setBand(0, DynamicsProcessing.MbcBand(true, 20000f, att, rel, ratio, thr, 8f, -90f, 1f, 0f, makeup + e.boost))
                } else {
                    // Grave (até 250 Hz), voz (250 Hz a 4 kHz) e agudo, cada um comprimido sozinho.
                    val f = e.focus
                    val v = if (f) 1.5f else 1f
                    mbc.setBand(0, DynamicsProcessing.MbcBand(true, 250f, att, rel, ratio, thr, 8f, -90f, 1f, 0f, makeup + e.boost - (if (f) 4f else 0f)))
                    mbc.setBand(1, DynamicsProcessing.MbcBand(true, 4000f, att, rel, ratio * v, thr - (if (f) 4f else 0f), 8f, -90f, 1f, 0f, makeup + e.boost + (if (f) 3f else 0f)))
                    mbc.setBand(2, DynamicsProcessing.MbcBand(true, 20000f, att, rel, ratio, thr, 8f, -90f, 1f, 0f, makeup + e.boost - (if (f) 3f else 0f)))
                }
                fx.setMbcAllChannelsTo(mbc)
            }.onFailure { Log.w(TAG, "mbc", it); miss += "compressor" }
            // Limitador: reduz picos fortes depois do reforço (não é um teto absoluto).
            runCatching { fx.setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 20f, e.ceiling, 0f)) }
                .onFailure { Log.w(TAG, "limiter", it); miss += "limitador" }
        }
        return miss
    }
}
