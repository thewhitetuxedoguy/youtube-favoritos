package com.fotos.ytfav

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class HeadsTest {
    private val file = ByteArray(100_000) { (it * 31).toByte() }

    /** Lê como o player: até o começo acabar. */
    private fun Head.all(from: Long = 0): ByteArray {
        val out = ArrayList<Byte>(); val b = ByteArray(700); var pos = from
        while (true) { val n = read(pos, b, 0, b.size); if (n < 0) break; for (i in 0 until n) out += b[i]; pos += n }
        return out.toByteArray()
    }

    @Test fun oPlayerLeEnquantoAindaChega() {
        val h = Head(50_000)
        val slow = object : InputStream() {
            var at = 0
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int { Thread.sleep(2); val n = minOf(len, 5_000); file.copyInto(b, off, at, at + n); at += n; return n }
        }
        thread { h.fill(slow, file.size.toLong(), emptyMap()); h.end() }
        assertTrue(h.covers(49_999)); assertFalse("depois do começo é com a rede", h.covers(50_000))
        assertEquals(100_000L, h.total)
        assertArrayEquals(file.copyOf(50_000), h.all())
        assertArrayEquals(file.copyOfRange(20_000, 50_000), h.all(20_000))
    }

    @Test fun arquivoMenorQueOComeco() {
        val h = Head(500_000); h.fill(ByteArrayInputStream(file), file.size.toLong(), emptyMap()); h.end()
        assertArrayEquals(file, h.all())
    }

    @Test fun seCairNoMeioOPlayerSegueDali() {
        val h = Head(50_000)
        runCatching { h.fill(object : InputStream() {
            var n = 0
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int { if (n++ == 2) throw IOException("caiu"); file.copyInto(b, off, (n - 1) * 1_000, n * 1_000); return 1_000 }
        }, -1, emptyMap()) }
        h.end()
        assertTrue(h.covers(1_999)); assertFalse(h.covers(2_000))
        assertArrayEquals(file.copyOf(2_000), h.all())
    }

    @Test(timeout = 5_000) fun naoEsperaParaSempre() {
        val h = Head(50_000, stallMs = 100)
        assertFalse("sem resposta", h.covers(0))
        val err = arrayOfNulls<Throwable>(1)
        val t = thread { try { Head(10, stallMs = 60_000).read(0, ByteArray(1), 0, 1) } catch (e: Throwable) { err[0] = e } }
        Thread.sleep(50); t.interrupt(); t.join()
        assertTrue("o player cancela a leitura", err[0] is InterruptedIOException)
    }

    /** Servidor mínimo: responde pedaços de [file] e conta as conexões. */
    private inner class Web : AutoCloseable {
        private val s = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val asked = CopyOnWriteArrayList<String>()
        val base = "http://127.0.0.1:${s.localPort}"
        @Volatile var connections = 0
        init {
            thread(isDaemon = true) { runCatching { while (true) { val c = s.accept(); connections++; thread(isDaemon = true) { runCatching { c.use(::serve) } } } } }
        }
        private fun serve(c: Socket) {
            val r = c.getInputStream().bufferedReader()
            while (true) {
                val path = r.readLine()?.split(' ')?.get(1) ?: return
                val h = generateSequence { r.readLine()?.ifEmpty { null } }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                val (a, b) = h.getValue("range").removePrefix("bytes=").split('-').map { it.toInt() }
                asked += "$path $a-$b ${h["user-agent"]}"
                val head = if (path == "/nao") "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"
                    else "HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\nContent-Range: bytes $a-$b/${file.size}\r\nContent-Length: ${b - a + 1}\r\n\r\n"
                c.getOutputStream().apply { write(head.toByteArray()); if (path != "/nao") write(file, a, b - a + 1); flush() }
            }
        }
        override fun close() = s.close()
    }

    @Test fun baixaSoOComecoEDeixaAConexaoPronta() = Web().use { web ->
        val h = Head(10_000); Heads.download(h, web.base + "/v", mapOf("User-Agent" to "teste"), 10_000)
        assertEquals(listOf("/v 0-9999 teste"), web.asked)
        assertEquals(file.size.toLong(), h.total); assertArrayEquals(file.copyOf(10_000), h.all())
        assertEquals("o player escolhe por ele como ler o arquivo", listOf("video/mp4"), h.headers["Content-Type"])
        // O pedido seguinte do player (o resto do arquivo) usa a mesma conexão.
        val c = URL(web.base + "/v").openConnection() as HttpURLConnection
        c.setRequestProperty("Range", "bytes=10000-19999")
        assertArrayEquals(file.copyOfRange(10_000, 20_000), c.inputStream.use { it.readBytes() })
        assertEquals(1, web.connections)
    }

    @Test fun linkRecusadoFicaComOPlayer() = Web().use { web ->
        val h = Head(10_000)
        assertThrows(IOException::class.java) { Heads.download(h, web.base + "/nao", emptyMap(), 10_000) }
        assertFalse(h.covers(0)); assertEquals(-1, h.read(0, ByteArray(1), 0, 1))
    }

    /** Chega de 1.000 em 1.000; [each] roda a cada pedaço, com o total que já chegou. */
    private fun steps(each: (Int) -> Unit) = object : InputStream() {
        var at = 0
        override fun read() = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int { val n = minOf(len, 1_000); file.copyInto(b, off, at, at + n); at += n; each(at); return n }
    }

    @Test fun oPlayerLargouEFaltaMuitoParaDeBaixar() {
        val h = Head(90_000); h.fill(steps { if (it == 3_000) h.leave() }, file.size.toLong(), emptyMap()); h.end()
        assertArrayEquals("o que já veio continua valendo", file.copyOf(3_000), h.all()); assertFalse(h.covers(3_000))
    }

    @Test(timeout = 5_000) fun faltandoPoucoTerminaEDeixaAConexao() {
        val h = Head(50_000)
        val t = thread { h.fill(steps { if (it == 3_000) h.leave(); if (it % 5_000 == 0) Thread.sleep(3) }, file.size.toLong(), emptyMap()); h.end() }
        assertTrue(h.covers(0)); h.settle()
        assertFalse("esperou terminar", t.isAlive && h.covers(50_000)); assertEquals(50_000, h.all().size)
        val t0 = System.nanoTime(); Head(10).settle()
        assertTrue("sem fim à vista, espera só um instante", (System.nanoTime() - t0) / 1_000_000 in 200..1_500)
    }

    @Test fun escolheOQueBaixar() {
        fun plan(r: Youtube.Resolved, resume: Boolean = false, ahead: Boolean = false, hidden: Boolean = false, wifi: Boolean = true) =
            Heads.plan(r, resume, ahead, hidden, wifi).map { it.url to it.bytes / 1024 }
        val one = Youtube.Resolved("t", "v", null, emptyMap(), 60, null, bgAudio = "a")
        val two = Youtube.Resolved("t", "v", "a", emptyMap(), 60, null)
        assertEquals(listOf("v" to 512), plan(one))
        assertEquals("antes do toque pode ser Assistir ou Ouvir", listOf("v" to 512, "a" to 64), plan(one, ahead = true))
        assertEquals("tela apagada: só o som", listOf("a" to 64), plan(one, hidden = true))
        assertEquals(listOf("v" to 512, "a" to 64), plan(two))
        assertEquals("do meio: só o índice", listOf("v" to 64, "a" to 64), plan(two, resume = true))
        assertEquals("do meio, arquivo único: o índice é grande", listOf("v" to 512), plan(one, resume = true))
        assertEquals("tela apagada: do vídeo só o índice", listOf("v" to 64, "a" to 64), plan(two, hidden = true))
        assertEquals("dados móveis, antes do toque: metade", listOf("v" to 256, "a" to 64), plan(two, ahead = true, wifi = false))
        assertEquals(listOf("a" to 64), plan(Youtube.Resolved("t", null, "a", emptyMap(), 60, null)))
    }
}
