package com.fotos.ytfav

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * SponsorBlock: banco público e colaborativo de trechos de patrocínio, aberturas etc.
 * A consulta manda só os 4 primeiros caracteres do hash do ID do vídeo (modo privado da API),
 * então o servidor não fica sabendo qual vídeo exato você está vendo.
 */
object SponsorBlock {
    val CATEGORIES = listOf(
        "sponsor" to "Patrocínio",
        "intro" to "Abertura",
        "interaction" to "Pedido de inscrição",
        "outro" to "Encerramento",
    )
    fun label(cat: String) = CATEGORIES.firstOrNull { it.first == cat }?.second ?: "Trecho"

    data class Seg(val startMs: Long, val endMs: Long, val category: String)

    private val cache = Lru<String, List<Seg>>(200)

    suspend fun segments(videoId: String, cats: Set<String>): List<Seg> {
        if (cats.isEmpty()) return emptyList()
        val key = videoId + "|" + cats.sorted().joinToString(",")
        cache[key]?.let { return it }
        val list = withContext(Dispatchers.IO) {
            runCatching {
                val hash = MessageDigest.getInstance("SHA-256").digest(videoId.toByteArray()).joinToString("") { "%02x".format(it) }.take(4)
                val catsJson = JSONArray(cats.toList()).toString()
                val url = URL("https://sponsor.ajay.app/api/skipSegments/$hash?categories=" + URLEncoder.encode(catsJson, "UTF-8") +
                    "&actionTypes=" + URLEncoder.encode("[\"skip\"]", "UTF-8"))
                val c = url.openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.setRequestProperty("User-Agent", "YouTubeFavoritos/1.2")
                try {
                    if (c.responseCode == 404) return@runCatching emptyList<Seg>()
                    val arr = JSONArray(c.inputStream.bufferedReader().readText())
                    val out = mutableListOf<Seg>()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        if (o.optString("videoID") != videoId) continue
                        val segs = o.getJSONArray("segments")
                        for (j in 0 until segs.length()) {
                            val s = segs.getJSONObject(j)
                            if (s.optString("actionType", "skip") != "skip") continue
                            val r = s.getJSONArray("segment")
                            val st = (r.getDouble(0) * 1000).toLong(); val en = (r.getDouble(1) * 1000).toLong()
                            if (en - st >= 1000) out += Seg(st, en, s.optString("category"))
                        }
                    }
                    out.sortedBy { it.startMs }
                } finally { c.disconnect() }
            }.getOrNull()
        } ?: return emptyList() // falha de rede: não guarda, tenta de novo na próxima vez
        cache[key] = list
        return list
    }
}
