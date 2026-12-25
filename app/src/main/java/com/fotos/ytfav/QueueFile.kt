package com.fotos.ytfav

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** A fila (ou o vídeo avulso, com [name] null) guardada no celular, para continuar depois de fechar o app. */
data class SavedQueue(val name: String?, val index: Int, val audio: Boolean, val items: List<Pair<Video, String?>>) {
    fun toJson(): String = JSONObject().putOpt("name", name).put("index", index).put("audio", audio)
        .put("items", JSONArray().apply {
            items.forEach { (v, ch) ->
                put(JSONObject().put("id", v.id).put("title", v.title).put("ch", v.channelId).putOpt("chName", ch).putOpt("thumb", v.thumbnail).putOpt("dur", v.durationSec).put("pub", v.published).put("type", v.type))
            }
        }).toString()

    companion object {
        /** Guarda no máximo isto, em volta do vídeo atual. */
        const val MAX = 500

        fun of(name: String?, index: Int, audio: Boolean, items: List<Pair<Video, String?>>): SavedQueue {
            val from = (index - 20).coerceIn(0, maxOf(0, items.size - MAX))
            return SavedQueue(name, index - from, audio, items.drop(from).take(MAX))
        }

        fun parse(text: String): SavedQueue? = runCatching {
            val j = JSONObject(text)
            fun JSONObject.text(k: String) = if (has(k) && !isNull(k)) getString(k) else null
            val a = j.getJSONArray("items")
            val items = (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Video(o.getString("id"), o.optString("ch"), o.optString("title"), o.optLong("pub"), o.text("thumb"), o.optInt("type"),
                    durationSec = if (o.has("dur")) o.getInt("dur") else null, external = true) to o.text("chName")
            }
            SavedQueue(j.text("name"), j.getInt("index"), j.optBoolean("audio"), items).takeIf { it.index in items.indices }
        }.getOrNull()
    }
}

object QueueFile {
    private fun file() = File(App.app.filesDir, "queue.json")
    @Synchronized fun save(q: SavedQueue?) {
        runCatching {
            if (q == null) { file().delete(); return }
            // Grava ao lado e troca: se o app fechar no meio, o arquivo antigo continua inteiro.
            val tmp = File(App.app.filesDir, "queue.tmp")
            tmp.writeText(q.toJson()); tmp.renameTo(file())
        }
    }
    @Synchronized private fun read(): SavedQueue? = runCatching { file().takeIf { it.exists() }?.readText() }.getOrNull()?.let(SavedQueue::parse)

    /** A fila guardada, com o ponto de cada vídeo como está agora no banco. */
    suspend fun load(): SavedQueue? {
        val q = read() ?: return null
        val now = q.items.map { it.first.id }.distinct().chunked(500).flatMap { App.app.db.videos().getMany(it) }.associateBy { it.id }
        return q.copy(items = q.items.map { (v, ch) -> (now[v.id] ?: v) to ch })
    }
}
