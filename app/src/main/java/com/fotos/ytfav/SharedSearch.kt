package com.fotos.ytfav

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Uma busca por id de cada vez: quem pede o mesmo id enquanto ela roda espera o mesmo resultado. */
class SharedSearch<T> {
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<T>>()

    suspend fun run(id: String, search: suspend () -> T): T {
        val d = CompletableDeferred<T>()
        while (true) {
            val other = inFlight.putIfAbsent(id, d) ?: break
            try { return other.await() } catch (e: CancellationException) {
                // Fui eu que saí: para aqui. Se quem começou a busca é que desistiu, este pedido começa a dele;
                // antes o cancelamento passava para cá e o player ficava preso em "Buscando o vídeo".
                currentCoroutineContext().ensureActive()
                inFlight.remove(id, other)
            }
        }
        try { return search().also { d.complete(it) } }
        catch (e: Throwable) { d.completeExceptionally(e); throw e }
        finally { inFlight.remove(id, d) }
    }
}
