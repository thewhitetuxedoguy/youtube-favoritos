package com.fotos.ytfav

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedSearchTest {
    /** Próximo e logo Anterior: a primeira busca é cancelada enquanto a segunda espera por ela. */
    @Test fun quemEsperaNaoMorreComQuemDesistiu() = runBlocking {
        val s = SharedSearch<String>(); val n = AtomicInteger()
        val fetch: suspend () -> String = { withContext(Dispatchers.IO) { Thread.sleep(300); "link ${n.incrementAndGet()}" } }
        val a = launch(Dispatchers.Default) { s.run("A", fetch) }
        delay(100)
        val b = async(Dispatchers.Default) { s.run("A", fetch) }
        delay(50); a.cancel()
        assertEquals("link 2", withTimeout(5_000) { b.await() })
    }

    @Test fun doisPedidosUmaBusca() = runBlocking {
        val s = SharedSearch<Int>(); val n = AtomicInteger()
        val l = List(5) { async(Dispatchers.Default) { s.run("A") { delay(200); n.incrementAndGet() } } }.awaitAll()
        assertEquals(List(5) { 1 }, l)
    }

    @Test fun erroChegaATodosEAProximaBuscaRecomeca() = runBlocking {
        val s = SharedSearch<Int>()
        val r = List(2) { async(Dispatchers.Default) { runCatching { s.run("A") { delay(100); error("falhou") } } } }.awaitAll()
        assertTrue(r.all { it.exceptionOrNull()?.message == "falhou" })
        assertEquals(7, s.run("A") { 7 })
    }
}
