package com.fotos.ytfav

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Busca vídeos de verdade no YouTube. Só roda com YTFAV_EXTRATOR=1: o GitHub Actions usa antes de publicar um extrator novo. */
class ExtratorTest {
    @Test fun buscaETocaVideosConhecidos() {
        assumeTrue(System.getenv("YTFAV_EXTRATOR") == "1")
        val ids = listOf("jNQXAC9IVRw", "dQw4w9WgXcQ", "aqz-KE-bpKQ")
        val errors = ids.mapNotNull { id -> runCatching { check(id) }.exceptionOrNull()?.let { "$id: $it" } }
        errors.forEach { println("EXTRATOR $it") }
        // Se a busca curta parar de funcionar com um extrator novo, o app usa a completa: mais lenta, mas toca. Só avisa.
        println("EXTRATOR busca curta: " + if (NpExtract.quickOn) "funcionando" else "NÃO FUNCIONA, o app vai usar a completa")
        // Um vídeo pode falhar por motivo dele; dois, não.
        assertTrue(errors.joinToString("\n"), errors.size <= 1)
    }

    /** Pesquisa, canal e playlist: as telas que também usam o extrator. */
    @Test fun leAsListas() {
        assumeTrue(System.getenv("YTFAV_EXTRATOR") == "1")
        val ch = "UC_x5XG1OV2P6uZZ5FSM9Ttw" // Google for Developers
        val lists = mapOf(
            "pesquisa" to { NpLists.search("android", "all") }, "canal" to { NpLists.channel(ch, "videos") },
            "playlists" to { NpLists.channel(ch, "playlists") }, "playlist" to { NpLists.playlist("UULF" + ch.removePrefix("UC")) },
        )
        val errors = lists.mapNotNull { (name, open) ->
            runCatching {
                val c = open()
                check(c.items.size >= 5) { "só ${c.items.size} itens" }
                check(runBlocking { c.next?.invoke() }?.items?.isNotEmpty() == true) { "não continuou na segunda página" }
            }.exceptionOrNull()?.let { "$name: $it" }
        }
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    private fun check(id: String) {
        val s = runBlocking { NpExtract.fetch(id, Streams.HEIGHT) }
        check(s.title.isNotBlank()) { "sem título" }
        val f = Streams.bestAudio(s) ?: error("sem áudio")
        val c = URL(f.url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 15_000
        f.headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        c.setRequestProperty("Range", "bytes=0-1023")
        try { check(c.responseCode in 200..299) { "o link do áudio respondeu ${c.responseCode}" } } finally { c.disconnect() }
    }
}
