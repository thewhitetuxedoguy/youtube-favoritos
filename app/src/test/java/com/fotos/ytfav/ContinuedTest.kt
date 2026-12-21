package com.fotos.ytfav

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ContinuedTest {
    private var reads = 0
    /** [sizes]: quantos itens vêm em cada pedaço. */
    private fun list(vararg sizes: Int): Continued<Int> {
        reads = 0
        fun at(i: Int, from: Int): suspend () -> Chunk<Int> = {
            reads++
            Chunk(List(sizes[i]) { from + it }, if (i == 0) "nome" else null, if (i < sizes.lastIndex) at(i + 1, from + sizes[i]) else null)
        }
        return Continued(at(0, 0))
    }

    @Test fun rolarContinuaDeOndeParou() = runBlocking {
        val l = list(20, 18, 5)
        val all = ArrayList<Int>(); var more = true
        while (more) { val (p, m) = l.slice(all.size, 10); all += p; more = m }
        assertEquals((0 until 43).toList(), all)
        assertEquals(3, reads); assertEquals("nome", l.title)
        assertEquals((0 until 10).toList(), l.slice(0, 10).first) // de volta ao topo: sem ler de novo
        assertEquals(3, reads)
    }

    @Test fun pedacosVaziosNaoViramLacoSemFim() = runBlocking {
        assertEquals(listOf(0, 1), list(0, 2).slice(0, 10).first)
        assertEquals(emptyList<Int>() to false, list(0, 0, 0, 0, 9).slice(0, 10))
        assertEquals(3, reads)
    }

    @Test fun falhaNoMeioPodeTentarDeNovo() = runBlocking {
        var fail = true
        val l = Continued<Int> { Chunk(listOf(1), next = { if (fail) error("rede") else Chunk(listOf(2), next = null) }) }
        assertEquals(listOf(1), l.slice(0, 5).first)
        assertTrue(runCatching { l.slice(1, 5) }.isFailure)
        fail = false
        assertEquals(listOf(2) to false, l.slice(1, 5))
    }

    @Test fun listaInteira() = runBlocking {
        val seen = ArrayList<Int>()
        assertEquals(12, list(5, 5, 2).all { seen += it }.size)
        assertEquals(listOf(5, 10, 12), seen)
    }

    @Test fun sairDaTelaEncerraOProcesso() = runBlocking {
        val killed = CountDownLatch(1)
        val j = launch(Dispatchers.IO) { killOnCancel({ killed.countDown() }) { killed.await(5, TimeUnit.SECONDS) } }
        delay(100); j.cancel()
        withTimeout(2_000) { j.join() }
        assertEquals(0L, killed.count)
        var extra = false
        assertEquals(7, killOnCancel({ extra = true }) { 7 })
        assertTrue(runCatching { killOnCancel({ extra = true }) { error("x") } }.isFailure)
        assertFalse(extra)
    }
}
