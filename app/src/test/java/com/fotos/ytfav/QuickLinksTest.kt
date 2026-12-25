package com.fotos.ytfav

import org.junit.Assert.*
import org.junit.Test

class QuickLinksTest {
    private val www = "https://www.youtube.com/youtubei/v1/"
    private val visitor = "{\"responseContext\":{\"visitorData\":\"abc\"}}"
    private var now = 1_000_000L
    private val mem = HashMap<String, Pair<Long, String>>()
    private val q = QuickLinks(object : QuickLinks.Store {
        override fun get(key: String) = mem[key]
        override fun put(key: String, value: Pair<Long, String>?) { if (value == null) mem.remove(key) else mem[key] = value }
    }) { now }

    @Test fun dispensaSoOQueOAppNaoUsa() {
        val s = q.Search()
        assertTrue(s.answer(www + "next?prettyPrint=false")!!.length >= 50)
        assertThrows(QuickLinks.Skipped::class.java) { s.answer(www + "player?prettyPrint=false") }
        // O pedido dos links vai para outro endereço e sempre pergunta ao YouTube.
        assertNull(s.answer("https://youtubei.googleapis.com/youtubei/v1/player?id=x"))
        assertNull(s.answer(www + "browse")); assertNull(s.answer(www + "search")); assertNull(s.answer(www + "visitor_id"))
    }

    @Test fun guardaAIdentificacaoPorUmaHora() {
        val a = q.Search()
        a.keep(www + "visitor_id?x=1", 200, visitor)
        assertEquals(visitor, a.answer(www + "visitor_id")); assertFalse("pedida nesta mesma busca", a.reused)
        val b = q.Search()
        now += QuickLinks.VISITOR_MS - 1
        assertEquals(visitor, b.answer(www + "visitor_id")); assertTrue(b.reused)
        now += 1; assertNull(q.Search().answer(www + "visitor_id"))
        now = 5; assertNull("relógio atrasado", q.Search().answer(www + "visitor_id"))
    }

    @Test fun renovaAntesDeVencer() {
        assertEquals(0, q.visitorLeft())
        q.Search().keep(www + "visitor_id", 200, visitor); assertEquals(QuickLinks.VISITOR_MS, q.visitorLeft())
        now += QuickLinks.VISITOR_MS - 5; assertEquals(5, q.visitorLeft())
        assertNull("pede outra mesmo com a guardada valendo", q.Search(renew = true).answer(www + "visitor_id"))
        now += 5; assertEquals(0, q.visitorLeft())
        now = 5; assertEquals("relógio atrasado", 0, q.visitorLeft())
    }

    @Test fun naoGuardaRespostaRuim() {
        val s = q.Search()
        s.keep(www + "visitor_id", 403, visitor); s.keep(www + "visitor_id", 200, "{}"); s.keep(www + "visitor_id", 200, null)
        s.keep(www + "browse", 200, visitor)
        assertTrue(mem.isEmpty())
        s.keep(www + "visitor_id", 200, visitor); s.keep("https://www.youtube.com/sw.js_data", 200, "[]")
        assertEquals(2, mem.size); q.forget(); assertTrue(mem.isEmpty())
    }

    @Test fun desligaDepoisDeDuasFalhasSeguidas() {
        q.Search().missed(); assertTrue(q.on)
        q.Search().worked(); q.Search().missed(); assertTrue(q.on)
        q.Search().missed(); assertFalse(q.on)
    }
}
