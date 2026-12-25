package com.fotos.ytfav

import java.io.IOException
import java.net.URL

/**
 * Busca curta de um vídeo: o extrator do NewPipe faz 5 pedidos em fila ao YouTube, e só os 2 primeiros (identificação de
 * visitante e links) trazem algo que o app usa. Aqui ficam os atalhos para os outros:
 * - relacionados, capítulos e chat: resposta vazia na hora;
 * - dados extras da página (categoria e data): recusados, o que o extrator já aceita;
 * - identificação de visitante e versão do site: guardadas por um tempo, em vez de pedidas a cada vídeo.
 *
 * Só vale durante a busca de um vídeo. Pesquisa, canais e playlists não passam por aqui.
 */
class QuickLinks(private val store: Store, private val now: () -> Long = System::currentTimeMillis) {
    /** Onde ficam as respostas guardadas: a hora e o texto. */
    interface Store {
        fun get(key: String): Pair<Long, String>?
        fun put(key: String, value: Pair<Long, String>?)
    }

    /** Pedido que a busca curta dispensa. */
    class Skipped(what: String) : IOException("dispensado na busca curta: $what")

    /** Buscas curtas seguidas que falharam num vídeo que a completa conseguiu. */
    @Volatile private var misses = 0

    /** Depois de duas falhas seguidas (mudou algo no YouTube ou no extrator), fica desligada até o app ser aberto de novo. */
    val on get() = misses < 2

    /** Por quanto tempo a identificação de visitante guardada ainda vale (0 = não há ou já venceu). */
    fun visitorLeft(): Long {
        val age = now() - (store.get(VISITOR)?.first ?: return 0)
        return if (age in 0 until VISITOR_MS) VISITOR_MS - age else 0
    }

    /**
     * A busca curta de um vídeo. Duas podem correr ao mesmo tempo, cada uma com a sua.
     * [renew]: pede uma identificação de visitante nova, mesmo que a guardada ainda valha.
     */
    inner class Search(private val renew: Boolean = false) {
        /** Usou uma identificação guardada de uma busca anterior? */
        var reused = false; private set
        private var asked = false

        /** Resposta pronta para este pedido, ou null para perguntar ao YouTube. */
        @Throws(IOException::class)
        fun answer(url: String): String? {
            val u = URL(url)
            if (u.host == WWW && u.path == "/youtubei/v1/next") return EMPTY
            if (u.host == WWW && u.path == "/youtubei/v1/player") throw Skipped("dados da página")
            val k = kept(u) ?: return null
            if (renew && k == VISITOR) return null
            val (at, body) = store.get(k) ?: return null
            if (now() - at !in 0 until (if (k == VISITOR) VISITOR_MS else SITE_MS)) return null
            if (k == VISITOR && !asked) reused = true
            return body
        }

        /** Guarda o que dá para usar de novo. */
        fun keep(url: String, code: Int, body: String?) {
            val k = kept(URL(url)) ?: return
            if (code != 200 || body == null || body.length > MAX_CHARS) return
            if (k == VISITOR) { if ("\"visitorData\"" !in body) return; asked = true }
            store.put(k, now() to body)
        }

        fun worked() { misses = 0 }
        /** A completa conseguiu o que esta não conseguiu. */
        fun missed() { misses++ }
    }

    /** Joga fora o que estava guardado: a próxima busca pede tudo de novo. */
    fun forget() { store.put(VISITOR, null); store.put(SITE, null) }

    private fun kept(u: URL): String? = when {
        u.path == "/youtubei/v1/visitor_id" -> VISITOR
        u.host == WWW && u.path == "/sw.js_data" -> SITE
        else -> null
    }

    companion object {
        private const val WWW = "www.youtube.com"
        const val VISITOR = "visitante"
        const val SITE = "site"
        const val VISITOR_MS = 60 * 60_000L
        const val SITE_MS = 24 * 3600_000L
        private const val MAX_CHARS = 100_000
        /** O extrator recusa respostas com menos de 50 letras. */
        private const val EMPTY = "{\"responseContext\":{},\"contents\":{},\"nota\":\"resposta vazia da busca curta\"}"
    }
}
