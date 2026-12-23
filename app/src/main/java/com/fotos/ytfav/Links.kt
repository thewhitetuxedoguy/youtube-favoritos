package com.fotos.ytfav

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Troca o link do YouTube no meio do vídeo, sem parar o que já está tocando.
 *
 * O player guarda os links com que o vídeo começou. Cada pedaço novo do arquivo passa por [resolve], que devolve
 * o link mais novo do mesmo formato. Quando o YouTube recusa um link (vencido ou barrado) ou ele está perto de
 * vencer, [refresh] busca um link novo em segundo plano; o som segue pelo que já está guardado (até 3 min) e o
 * próximo pedaço já vem pelo link novo.
 */
object Links {
    private const val TAG = "Links"
    /** Link original → link mais novo do mesmo formato. */
    private val alias = ConcurrentHashMap<String, String>()
    /** Link original → vídeo. */
    private val owner = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val lastTry = ConcurrentHashMap<String, Long>()
    private val fails = ConcurrentHashMap<String, Int>()
    private val lastOk = ConcurrentHashMap<String, Long>()

    /** O player vai tocar estes links deste vídeo. */
    fun register(id: String, vararg urls: String?) {
        if (owner.size > 200) { owner.clear(); alias.clear() }
        urls.filterNotNull().forEach { owner[it] = id }
    }

    fun resolve(uri: Uri): Uri = alias[uri.toString()]?.let(Uri::parse) ?: uri

    /** Formato do link: o itag e, para faixas de língua, o xtags. */
    private fun key(url: String): String? {
        val u = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val itag = u.getQueryParameter("itag") ?: return null
        return itag + "|" + (u.getQueryParameter("xtags") ?: "")
    }

    /**
     * O link [orig] foi recusado: busca um novo para o vídeo dele. Devolve true enquanto vale a pena o player
     * tentar de novo (busca andando ou link novo chegou há pouco); false depois de várias falhas.
     */
    fun onDeadLink(orig: String): Boolean {
        val id = owner[orig] ?: return false
        // Depois de um aviso de robô, não busca nada sozinho.
        if (Streams.backgroundPaused()) return false
        val now = System.currentTimeMillis()
        if (now - (lastOk[id] ?: 0) < 30_000) return true
        if ((fails[id] ?: 0) >= 4) return false
        refresh(id)
        return true
    }

    /**
     * Link do vídeo que está tocando perto de vencer (menos de 20 min): renova antes.
     * Antes da 1.46 isto se repetia a cada minuto quando a renovação não trocava nenhum link (sempre numa live,
     * e às vezes quando o link novo vinha de outro jeito de buscar), e cada vez era uma busca completa no YouTube:
     * horas de processador em segundo plano. Agora: nunca em live, no máximo a cada 10 min e até 3 falhas por vídeo.
     */
    fun renewIfNeeded(id: String?) {
        if (id == null || id.startsWith("file:") || Streams.backgroundPaused()) return
        if (Streams.isLive(id)) return
        val now = System.currentTimeMillis()
        val exp = Streams.expireAt(id) ?: return
        if (now - (lastOk[id] ?: 0) < 10 * 60_000L) return
        if (now - (lastTry[id] ?: 0) < 10 * 60_000L) return
        if ((fails[id] ?: 0) >= 3) return
        if (exp - now < 20 * 60_000L && owner.containsValue(id)) refresh(id)
    }

    fun refresh(id: String) {
        val now = System.currentTimeMillis()
        if (now - (lastTry[id] ?: 0) < 20_000) return
        if (!inFlight.add(id)) return
        lastTry[id] = now
        App.app.scope.launch(Dispatchers.IO) {
            try {
                val s = Streams.get(App.app, id, Streams.HEIGHT, fresh = true, pid = "rf-$id")
                val fresh = (s.fmts.map { it.url } + listOfNotNull(s.video, s.audio, s.fast)).mapNotNull { u -> key(u)?.let { it to u } }.toMap()
                var n = 0
                owner.filterValues { it == id }.keys.forEach { orig ->
                    val k = key(orig) ?: return@forEach
                    fresh[k]?.let { alias[orig] = it; n++ }
                }
                Log.i(TAG, "link novo para $id: $n de ${owner.count { it.value == id }} formatos")
                if (n > 0) { lastOk[id] = System.currentTimeMillis(); fails.remove(id) } else fails.merge(id, 1, Int::plus)
            } catch (e: Throwable) {
                Log.w(TAG, "não renovou $id", e)
                // Aviso de robô: desiste de vez, sem novas tentativas.
                if (isBotCheck(e)) fails[id] = 99 else fails.merge(id, 1, Int::plus)
            } finally { inFlight.remove(id) }
        }
    }

    /** Vídeo novo começando: zera as falhas dele. */
    fun reset(id: String) { fails.remove(id); lastTry.remove(id) }
}
