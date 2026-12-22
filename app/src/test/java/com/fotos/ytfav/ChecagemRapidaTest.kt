package com.fotos.ytfav

import org.junit.Assert.*
import org.junit.Test

class ChecagemRapidaTest {
    private fun e(id: String, short: Boolean = false) = FeedEntry(id, id, 0, null, short)

    @Test fun paraSoQuandoConheceTudo() {
        val l = listOf(e("a"), e("b"))
        assertTrue(Youtube.nothingNew(l, setOf("a", "b", "c"), shorts = true))
        assertFalse(Youtube.nothingNew(l, setOf("b"), shorts = true))
        assertFalse("RSS vazio não prova nada", Youtube.nothingNew(emptyList(), setOf("a"), shorts = true))
    }

    @Test fun shortsEscondidosNaoContam() {
        val l = listOf(e("s1", true), e("a"), e("s2", true))
        assertTrue(Youtube.nothingNew(l, setOf("a"), shorts = false))
        assertFalse(Youtube.nothingNew(l, setOf("a"), shorts = true))
        // Só Shorts na lista: um vídeo novo pode ter ficado de fora dela.
        assertFalse(Youtube.nothingNew(listOf(e("s1", true), e("s2", true)), setOf("a"), shorts = false))
    }
}
