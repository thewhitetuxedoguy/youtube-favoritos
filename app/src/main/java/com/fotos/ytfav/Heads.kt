package com.fotos.ytfav

import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * O começo de um arquivo de vídeo ou de som. O player lê daqui enquanto ele ainda chega; se acabar, der erro ou parar
 * de chegar por [stallMs], [read] devolve -1 e o player segue dali pela rede.
 */
class Head(private val max: Int, private val stallMs: Long = 4_000) {
    private val lock = ReentrantLock()
    private val more = lock.newCondition()
    private var buf = ByteArray(0)
    private var size = 0
    private var answered = false
    private var over = false
    @Volatile private var stopped = false
    /** Tamanho do arquivo inteiro, ou -1. */
    @Volatile var total = -1L; private set
    @Volatile var headers: Map<String, List<String>> = emptyMap(); private set

    /** Guarda o que chega de [input] até encher. */
    fun fill(input: InputStream, total: Long, headers: Map<String, List<String>>) {
        val cap = if (total in 0 until max) total.toInt() else max
        lock.withLock { buf = ByteArray(cap); this.total = total; this.headers = headers; answered = true; more.signalAll() }
        val part = ByteArray(16 * 1024)
        var at = 0
        while (at < cap && !stopped) {
            val n = input.read(part, 0, minOf(part.size, cap - at))
            if (n < 0) break
            lock.withLock { System.arraycopy(part, 0, buf, at, n); at += n; size = at; more.signalAll() }
        }
    }

    /**
     * O player foi para outro ponto do arquivo (retomar do meio, por exemplo). Se falta pouco, deixa terminar, e o próximo
     * pedido usa a mesma conexão (ver [settle]); se falta muito, para: o resto só disputaria a internet com ele.
     */
    fun leave() = lock.withLock { if (!answered || buf.size - size > NEAR) stopped = true }

    /** Espera um instante este pedido terminar, porque abrir outra conexão com o YouTube demora mais que isso. */
    @Throws(IOException::class)
    fun settle() {
        lock.withLock {
            val end = System.nanoTime() + SETTLE_MS * 1_000_000
            while (!over && !stopped) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) return
                try { more.await(left, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { throw InterruptedIOException() }
            }
        }
    }

    /** Largado antes de trazer alguma coisa: não serve para uma próxima vez. */
    val empty get() = lock.withLock { over && size == 0 }

    /** Não chega mais nada: terminou ou falhou. */
    fun end() = lock.withLock { over = true; more.signalAll() }

    /** Dá para começar a ler de [pos] por aqui? Espera a resposta do servidor se o pedido ainda está no caminho. */
    @Throws(IOException::class)
    fun covers(pos: Long): Boolean = lock.withLock { pos < max && await { answered } && pos < (if (over) size else buf.size) }

    /** Copia o que houver a partir de [pos], esperando se ainda está chegando; -1 = daqui em diante, pela rede. */
    @Throws(IOException::class)
    fun read(pos: Long, out: ByteArray, offset: Int, length: Int): Int {
        lock.withLock {
            if (!await { size > pos }) return -1
            val n = minOf(length.toLong(), size - pos).toInt()
            System.arraycopy(buf, pos.toInt(), out, offset, n)
            return n
        }
    }

    /** Espera [ok] enquanto continuar chegando alguma coisa. O player cancela a leitura interrompendo a thread. */
    private fun await(ok: () -> Boolean): Boolean {
        var seen = size
        var since = System.nanoTime()
        while (!ok()) {
            if (over) return false
            if (size != seen) { seen = size; since = System.nanoTime() }
            val left = stallMs - (System.nanoTime() - since) / 1_000_000
            if (left <= 0) return false
            try { more.await(left, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { throw InterruptedIOException() }
        }
        return true
    }

    private companion object { const val NEAR = 64 * 1024; const val SETTLE_MS = 250 }
}

/**
 * Baixa o começo dos arquivos assim que o link chega: na tela do vídeo (antes do toque em Assistir), no próximo da fila e
 * ao abrir. O player já encontra o índice e os primeiros segundos na memória, e o pedido seguinte (o resto do vídeo ou o
 * ponto onde você parou) aproveita a conexão que ficou aberta, em vez de abrir outra com o YouTube.
 */
object Heads {
    private const val TAG = "Heads"
    /** Índice mais 2 a 5 s de imagem, conforme a qualidade. */
    const val VIDEO = 512 * 1024
    /** Índice mais uns 3 s de som. */
    const val AUDIO = 64 * 1024
    /** Só o índice de um vídeo separado (uns 10 KB por hora): para retomar do meio, ou com a tela apagada. */
    const val INDEX = 64 * 1024
    private const val MAX = 8

    class Part(val url: String, val headers: Map<String, String>, val bytes: Int)

    private val map = LinkedHashMap<String, Head>(16, 0.75f, true)

    fun of(url: String): Head? = synchronized(map) { map[url] }

    /**
     * O que baixar. [resume]: vai tocar do meio, então do começo só interessa o índice. [ahead]: antes do toque, quando
     * você ainda pode não abrir o vídeo (nos dados móveis, metade da imagem).
     */
    fun plan(r: Youtube.Resolved, resume: Boolean, ahead: Boolean, hidden: Boolean, wifi: Boolean): List<Part> {
        val single = r.videoUrl != null && r.audioUrl == null
        val video = if (!single && (resume || hidden)) INDEX else if (ahead && !wifi) VIDEO / 2 else VIDEO
        return listOfNotNull(
            // Com a tela apagada, um arquivo único toca pelo arquivo só de som (ver BgVideo).
            r.videoUrl?.takeUnless { single && hidden && r.bgAudio != null }?.let { Part(it, r.headers, video) },
            r.audioUrl?.let { Part(it, r.headers, AUDIO) },
            r.bgAudio?.takeIf { single && (hidden || ahead) }?.let { Part(it, r.bgHeaders.ifEmpty { r.headers }, AUDIO) },
        )
    }

    fun fetch(id: String, r: Youtube.Resolved, resume: Boolean, ahead: Boolean) {
        if (r.live || !Streams.chunkingFor(id)) return
        plan(r, resume, ahead, BgVideo.hidden, Streams.onWifi()).forEach { p ->
            val h = synchronized(map) {
                if (map[p.url]?.empty == false) return@forEach
                Head(p.bytes).also { map[p.url] = it; while (map.size > MAX) map.remove(map.keys.first()) }
            }
            App.app.scope.launch(Dispatchers.IO) {
                try { download(h, p.url, p.headers, p.bytes) } catch (e: Throwable) {
                    Log.w(TAG, "o começo de $id não veio, o player busca sozinho", e)
                    synchronized(map) { if (map[p.url] === h) map.remove(p.url) }
                }
            }
        }
    }

    internal fun download(h: Head, url: String, headers: Map<String, String>, bytes: Int) {
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 10_000; c.readTimeout = 15_000
                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                c.setRequestProperty("Range", "bytes=0-${bytes - 1}")
                c.setRequestProperty("Accept-Encoding", "identity")
                val code = c.responseCode
                if (code != 206) throw IOException("HTTP $code")
                val total = c.getHeaderField("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull() ?: -1
                // Lido até o fim, então a conexão fica livre para o próximo pedido ao mesmo servidor.
                c.inputStream.use { h.fill(it, total, c.contentType?.let { t -> mapOf("Content-Type" to listOf(t)) } ?: emptyMap()) }
            } finally { c.disconnect() }
        } finally { h.end() }
    }
}
