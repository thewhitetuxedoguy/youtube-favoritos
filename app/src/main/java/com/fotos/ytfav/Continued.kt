package com.fotos.ytfav

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Um pedaço de uma lista e como buscar o próximo (null = acabou). */
class Chunk<T>(val items: List<T>, val title: String? = null, val next: (suspend () -> Chunk<T>)?)

/** Lista que cresce conforme você rola: cada leitura continua de onde a anterior parou, sem recomeçar. */
class Continued<T>(start: suspend () -> Chunk<T>) {
    private val lock = Mutex()
    private val got = ArrayList<T>()
    private var pending: (suspend () -> Chunk<T>)? = start
    private var blanks = 0
    var title: String? = null; private set

    private suspend fun step() {
        val c = pending!!()
        if (title == null) title = c.title
        got += c.items
        // Pedaços vazios seguidos: o YouTube às vezes manda "tem mais" sem mandar nada.
        blanks = if (c.items.isEmpty()) blanks + 1 else 0
        pending = if (blanks >= 3) null else c.next
        currentCoroutineContext().ensureActive()
    }

    /** Até [count] itens a partir de [start], e se ainda há mais depois deles. */
    suspend fun slice(start: Int, count: Int): Pair<List<T>, Boolean> = lock.withLock {
        while (got.size <= start && pending != null) step()
        val l = got.drop(start).take(count)
        l to (pending != null || got.size > start + l.size)
    }

    /** A lista inteira. */
    suspend fun all(progress: (Int) -> Unit): List<T> = lock.withLock {
        while (pending != null) { step(); progress(got.size) }
        got.toList()
    }
}

/** Roda [block], que trava a thread; se quem pediu desistir no meio, chama [kill] na hora para ele parar. */
suspend fun <T> killOnCancel(kill: () -> Unit, block: () -> T): T = coroutineScope {
    val over = AtomicBoolean(false)
    val guard = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { if (!over.get()) runCatching(kill) }
    }
    try { block() } finally { over.set(true); guard.cancel() }
}
