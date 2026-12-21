package com.fotos.ytfav

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Volume igual entre vídeos no caminho do som de um player. O cálculo fica em [LevelDsp];
 * aqui só converte 16 bits para ponto flutuante e volta, na thread do áudio.
 * Um por player: o estado não passa de um player para outro.
 */
@UnstableApi
class LevelProcessor : BaseAudioProcessor() {
    @Volatile var enabled = false
        set(v) { field = v; dsp?.enabled = v }
    /** O formato do som não é PCM de 16 bits: o volume igual não consegue agir. */
    @Volatile var unsupported = false; private set
    @Volatile private var dsp: LevelDsp? = null
    private var lastId: String? = null
    private var inF = FloatArray(0)
    private var outF = FloatArray(0)
    private var pcm = ShortArray(0)
    private var draining = false

    /** Chamado no listener do player (thread principal). A troca vale na próxima leva de áudio. */
    fun newTrack(id: String?) {
        val kind = if (id != lastId) LevelDsp.HARD else LevelDsp.SOFT
        lastId = id
        dsp?.requestReset(kind)
    }

    override fun onConfigure(f: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (f.encoding != C.ENCODING_PCM_16BIT) { unsupported = true; AudioFx.publish(); return AudioProcessor.AudioFormat.NOT_SET }
        unsupported = false; AudioFx.publish()
        val old = dsp
        if (old == null || old.rate != f.sampleRate || old.ch != f.channelCount) {
            dsp = LevelDsp(f.sampleRate, f.channelCount).also { it.enabled = enabled; it.resetAll() }
        }
        return f
    }

    override fun queueInput(buf: ByteBuffer) {
        val d = dsp ?: return
        val n = buf.remaining() / (2 * d.ch) * d.ch
        if (n == 0) { buf.position(buf.limit()); return }
        if (inF.size < n) { inF = FloatArray(n); outF = FloatArray(n) }
        if (pcm.size < n) pcm = ShortArray(n)
        // Lê e grava em bloco: bem mais rápido do que amostra por amostra no ByteBuffer.
        buf.order(ByteOrder.nativeOrder()).asShortBuffer().get(pcm, 0, n)
        for (i in 0 until n) inF[i] = pcm[i] / 32768f
        buf.position(buf.limit())
        d.process(inF, outF, n / d.ch)
        write(outF, n)
    }

    private fun write(a: FloatArray, n: Int) {
        if (pcm.size < n) pcm = ShortArray(n)
        for (i in 0 until n) pcm[i] = Math.round(a[i] * 32768f).coerceIn(-32768, 32767).toShort()
        val out = replaceOutputBuffer(n * 2)
        out.asShortBuffer().put(pcm, 0, n)
        out.position(n * 2); out.flip()
    }

    override fun onQueueEndOfStream() { draining = dsp != null }

    override fun getOutput(): ByteBuffer {
        if (draining && !hasPendingOutput()) {
            draining = false
            dsp?.let { d ->
                val n = d.lookahead * d.ch
                if (outF.size < n) outF = FloatArray(n)
                d.drain(outF); write(outF, n)
            }
        }
        return super.getOutput()
    }

    override fun isEnded(): Boolean = super.isEnded() && !draining

    override fun onFlush() { draining = false; dsp?.flush() }

    override fun onReset() { draining = false; dsp?.resetAll(); dsp = null }
}
