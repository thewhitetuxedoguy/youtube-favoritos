package com.fotos.ytfav

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import androidx.room.withTransaction
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Navegar pelo YouTube (grade de um canal, playlists dos canais e pesquisa). Primeiro o extrator do NewPipe
 * ([NpLists]), sem Python; se ele falhar, o yt-dlp em modo "lista rápida" (--flat-playlist), que só lê as listas,
 * sem abrir cada vídeo. Tudo fica guardado em memória por 30 minutos.
 */
object Browse {
    data class Item(
        val id: String, val title: String, val durationSec: Int?, val thumb: String?,
        val channelId: String?, val channelName: String?, val isPlaylist: Boolean = false, val count: Int? = null,
        val isShort: Boolean = false, val isLive: Boolean = false, val views: Long? = null,
        val membersOnly: Boolean = false, val isChannel: Boolean = false,
    )
    data class Page(val items: List<Item>, val hasMore: Boolean, val title: String? = null, val channelId: String? = null, val channelName: String? = null)

    const val PAGE = 30
    private data class Cached(val at: Long, val page: Page)
    private val cache = ConcurrentHashMap<String, Cached>()

    fun channelVideosUrl(id: String) = "https://www.youtube.com/channel/$id/videos"
    fun channelShortsUrl(id: String) = "https://www.youtube.com/channel/$id/shorts"
    fun channelPlaylistsUrl(id: String) = "https://www.youtube.com/channel/$id/playlists"
    fun playlistUrl(id: String) = "https://www.youtube.com/playlist?list=$id"

    /* ---- Extrator do NewPipe ---- */
    private class Cursor(val at: Long, val list: Continued<Item>)
    private val cursors = ConcurrentHashMap<String, Cursor>()
    /** Listas que o NewPipe não conseguiu ler há pouco: vão direto para o yt-dlp. */
    private val npBad = ConcurrentHashMap<String, Long>()

    /**
     * Página pelo extrator do NewPipe, ou null para usar o yt-dlp.
     * [canBeEmpty]: canal sem Shorts ou sem playlists é normal; nas outras listas, vir vazia é sinal de falha.
     */
    private suspend fun np(key: String, start: Int, count: Int, canBeEmpty: Boolean = false, open: () -> Chunk<Item>): Page? {
        if (App.app.prefs.get().source != "newpipe" || npBad[key]?.let(::fresh) == true) return null
        val c = cursors[key]?.takeIf { fresh(it.at) } ?: Cursor(System.currentTimeMillis(), Continued { open() }).also {
            cursors[key] = it
            cursors.trim(20, { x -> x.at }, { x -> !fresh(x.at) })
        }
        return try {
            val (l, more) = withContext(Dispatchers.IO) { c.list.slice(start, count) }
            if (start == 0 && l.isEmpty() && !canBeEmpty) error("a lista veio vazia")
            val items = withOriginal(l)
            Page(items, more, c.list.title, items.firstOrNull()?.channelId, items.firstOrNull()?.channelName)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Throwable) {
            android.util.Log.w("Browse", "o NewPipe não leu $key, indo para o yt-dlp", e)
            cursors.remove(key, c); npBad[key] = System.currentTimeMillis()
            npBad.trim(40, { it }, { !fresh(it) })
            null
        }
    }

    private val CHANNEL_TAB = Regex("/channel/(UC[\\w-]{22})/(videos|shorts|playlists)$")
    private suspend fun npList(url: String, start: Int, count: Int): Page? {
        CHANNEL_TAB.find(url)?.let { m ->
            val (id, tab) = m.destructured
            return np(url, start, count, canBeEmpty = tab != "videos") { NpLists.channel(id, tab) }
        }
        // Mix (RD...) não tem fim e o endereço é outro: fica com o yt-dlp.
        val id = playlistIdFrom(url)?.takeIf { !it.startsWith("RD") } ?: return null
        return np(url, start, count) { NpLists.playlist(id) }
    }

    /**
     * Lê os itens [start, start+count) de uma lista do YouTube.
     * No yt-dlp, a primeira página vem sozinha (rápida). Daí em diante ele busca 3 páginas de uma vez,
     * que ficam guardadas, e as rolagens seguintes saem da memória.
     */
    suspend fun list(url: String, start: Int, count: Int = PAGE): Page {
        npList(url, start, count)?.let { return it }
        if (start == 0) return cached("$url|0|$count") { fetchList(url, 0, count) }
        val block = count * 3
        val blockStart = blocks.keys.filter { it.first == url }.map { it.second }
            .firstOrNull { bs -> val b = blocks[url to bs]; b != null && fresh(b.at) && start >= bs && start < bs + b.page.items.size.coerceAtLeast(1) }
        val bs = blockStart ?: start
        val b = blocks[url to bs]?.takeIf { fresh(it.at) }?.page ?: fetchList(url, bs, block).also { blocks[url to bs] = Cached(System.currentTimeMillis(), it); trimAll() }
        val from = (start - bs).coerceIn(0, b.items.size)
        val slice = b.items.subList(from, minOf(b.items.size, from + count))
        val more = from + count < b.items.size || b.hasMore
        return b.copy(items = slice, hasMore = more && slice.isNotEmpty())
    }

    private suspend fun fetchList(url: String, start: Int, count: Int): Page {
        val node = flat(url) { addOption("--playlist-items", "${start + 1}:${start + count}") }
        val items = withOriginal(parse(node, node.optString("channel_id").ifBlank { null }, node.optString("channel").ifBlank { node.optString("uploader").ifBlank { null } }))
        return Page(items, items.size >= count, node.optString("title").ifBlank { null },
            node.optString("channel_id").ifBlank { null }, node.optString("channel").ifBlank { null })
    }

    /**
     * Pesquisa no YouTube inteiro. O yt-dlp não continua de onde parou na pesquisa; por isso,
     * depois da primeira página, ele busca 60 a mais de uma vez e as próximas rolagens saem da memória.
     */
    suspend fun search(query: String, start: Int, count: Int = 20, sp: String = ""): Page {
        // Sem filtro, ou só com o de tipo: extrator do NewPipe. Data, duração e ordem só o endereço do YouTube aceita.
        SEARCH_TYPES[sp]?.let { type -> np("search|$type|$query", start, count, canBeEmpty = type != "all") { NpLists.search(query, type) }?.let { return it } }
        // Com filtros, usa a página de resultados do YouTube com o código de filtro (sp).
        val key = if (sp.isEmpty()) query else "$query|$sp"
        suspend fun fetch(n: Int): Page {
            val l = if (sp.isEmpty()) withOriginal(parse(flat("ytsearch$n:$query") {}, null, null))
                else withOriginal(parse(flat("https://www.youtube.com/results?search_query=${URLEncoder.encode(query, "UTF-8")}&sp=$sp") {
                    addOption("--playlist-items", "1:$n") }, null, null))
            // A página filtrada pode trazer alguns itens a menos (prateleiras): uma folga para não parar antes da hora.
            return Page(l, l.size >= n - (if (sp.isEmpty()) 0 else 3))
        }
        if (start == 0) return cached("search|$key|0|$count") { fetch(count) }
        val have = searches[key]?.takeIf { fresh(it.at) }?.page
        val all = if (have != null && (have.items.size >= start + count || !have.hasMore)) have
            else fetch(start + count * 3).also { searches[key] = Cached(System.currentTimeMillis(), it) }
        val slice = all.items.drop(start).take(count)
        return Page(slice, slice.isNotEmpty() && (all.items.size > start + count || all.hasMore))
    }

    /** Código de filtro do YouTube que só escolhe o tipo → nome do tipo no extrator. */
    private val SEARCH_TYPES = mapOf("" to "all", "EgIQAQ%3D%3D" to "videos", "EgIQAg%3D%3D" to "channels", "EgIQAw%3D%3D" to "playlists")

    private val blocks = ConcurrentHashMap<Pair<String, Int>, Cached>()
    private val searches = ConcurrentHashMap<String, Cached>()
    private fun fresh(at: Long) = System.currentTimeMillis() - at < 30 * 60_000

    private suspend fun cached(key: String, load: suspend () -> Page): Page {
        cache[key]?.takeIf { System.currentTimeMillis() - it.at < 30 * 60_000 }?.let { return it.page }
        val p = load()
        cache[key] = Cached(System.currentTimeMillis(), p)
        trimAll()
        return p
    }

    /** Páginas, blocos e buscas: tira as vencidas e guarda no máximo umas dezenas de cada. */
    private fun trimAll() {
        val old = { c: Cached -> !fresh(c.at) }
        cache.trim(40, { it.at }, old); blocks.trim(40, { it.at }, old); searches.trim(20, { it.at }, old)
    }

    fun forget(prefix: String) {
        cache.keys.filter { it.startsWith(prefix) }.forEach { cache.remove(it) }
        blocks.keys.filter { it.first.startsWith(prefix) }.forEach { blocks.remove(it) }
        if (prefix.startsWith("search|")) searches.keys.filter { "search|$it".startsWith(prefix) }.forEach { searches.remove(it) }
    }

    private suspend fun flat(target: String, extra: YoutubeDLRequest.() -> Unit): JSONObject = withContext(Dispatchers.IO) {
        App.app.ensureYtDlp()
        suspend fun run(): String {
            val r = ytRequest(target).apply { addOption("--flat-playlist"); addOption("-J"); extra() }
            val pid = "ls-${System.nanoTime()}"
            // O Python que já estiver aberto; senão, um processo só para isto, encerrado se você sair da tela.
            return YtServer.run(r, user = true, tag = pid) ?: killOnCancel({ Streams.kill(pid) }) { ytRun { YoutubeDL.getInstance().execute(r, pid, null).out } }
        }
        val out = try { run() } catch (e: Exception) {
            if (!(e.message ?: "").contains("403")) throw e
            App.app.updateYtDlpAfterError(); run()
        }
        JSONObject(out)
    }

    private fun parse(node: JSONObject, chId: String?, chName: String?): List<Item> {
        val arr = node.optJSONArray("entries") ?: return emptyList()
        val out = ArrayList<Item>()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val id = e.optString("id").ifBlank { continue }
            val url = e.optString("url")
            val ie = e.optString("ie_key")
            // Canal nos resultados da busca: abre a tela do canal, não uma playlist.
            val isCh = url.contains("/channel/") || url.contains("/@") || (ie == "YoutubeTab" && id.startsWith("UC") && id.length == 24 && !url.contains("list="))
            val isPl = !isCh && (ie == "YoutubeTab" || url.contains("list=") || e.optString("_type") == "playlist")
            val thumbs = e.optJSONArray("thumbnails")
            val thumb = if (isPl || isCh) thumbs?.let { t -> (t.length() - 1 downTo 0).mapNotNull { t.optJSONObject(it)?.optString("url")?.ifBlank { null } }.firstOrNull()?.let { u -> if (u.startsWith("//")) "https:$u" else u } }
                        else "https://i.ytimg.com/vi/$id/mqdefault.jpg"
            val dur = e.optDouble("duration", Double.NaN).takeIf { !it.isNaN() }?.toInt()
            out += Item(
                id = id, title = e.optString("title").ifBlank { "(sem título)" }, durationSec = dur, thumb = thumb,
                channelId = e.optString("channel_id").ifBlank { null } ?: chId,
                channelName = e.optString("channel").ifBlank { e.optString("uploader").ifBlank { null } } ?: chName,
                isPlaylist = isPl, count = e.optInt("playlist_count", -1).takeIf { it >= 0 },
                isShort = url.contains("/shorts/"), isLive = e.optString("live_status") == "is_live",
                views = e.optLong("view_count", -1).takeIf { it >= 0 },
                membersOnly = e.optString("availability") == "subscriber_only", isChannel = isCh,
            )
        }
        return out
    }

    /**
     * Vídeos para mostrar na hora, enquanto o yt-dlp busca a lista completa do canal:
     * os que já estão guardados (canal seguido) ou o RSS do canal (uma requisição só, sem Python).
     */
    suspend fun quickVideos(channelId: String): List<Item> = withContext(Dispatchers.IO) {
        val db = App.app.db
        val name = db.channels().get(channelId)?.name
        val saved = db.videos().latestOf(channelId, VType.VIDEO, PAGE)
        if (saved.isNotEmpty()) return@withContext saved.map {
            Item(it.id, it.title, it.durationSec, "https://i.ytimg.com/vi/${it.id}/mqdefault.jpg", channelId, name, membersOnly = it.membersOnly)
        }
        val feed = runCatching { Youtube.playlistFeed("UULF" + channelId.removePrefix("UC")) }.getOrNull()
            ?: runCatching { Youtube.channelFeed(channelId) }.getOrNull() ?: return@withContext emptyList()
        feed.entries.filter { !it.isShortLink }.map {
            Item(it.id, it.title, null, "https://i.ytimg.com/vi/${it.id}/mqdefault.jpg", channelId, feed.author ?: name)
        }
    }

    /** Vídeos mais vistos do canal: a playlist de populares que o YouTube mantém para cada canal. */
    suspend fun popular(channelId: String, start: Int): Page = list(playlistUrl("UULP" + channelId.removePrefix("UC")), start)

    private val wholes = ConcurrentHashMap<String, Pair<Long, List<Item>>>()

    /** Vídeos do canal do mais antigo ao mais novo: lê a lista inteira uma vez e guarda por 30 min. */
    suspend fun oldest(channelId: String, start: Int, progress: (Int) -> Unit = {}): Page {
        val lid = "UULF" + channelId.removePrefix("UC")
        val all = wholes[lid]?.takeIf { fresh(it.first) }?.second
            ?: fetchWholePlaylist(lid, progress).second.reversed().also {
                if (wholes.size >= 3) wholes.keys.firstOrNull()?.let { k -> wholes.remove(k) }
                wholes[lid] = System.currentTimeMillis() to it
            }
        val slice = all.drop(start).take(PAGE)
        return Page(slice, start + PAGE < all.size)
    }

    /** Tira o ID de uma playlist de um link do YouTube (…list=PL…) ou do próprio ID colado. */
    fun playlistIdFrom(text: String): String? {
        val t = text.trim()
        Regex("[?&]list=([A-Za-z0-9_-]{10,})").find(t)?.let { return it.groupValues[1] }
        return t.takeIf { Regex("^(PL|OL|UU|FL|RD|LL)[A-Za-z0-9_-]{8,}$").matches(it) }
    }

    /**
     * Lê a playlist inteira do YouTube numa chamada só do yt-dlp (ele segue as páginas sozinho, 100 por vez),
     * contando os vídeos conforme chegam. Antes eram várias chamadas de 50 que recomeçavam do início
     * e paravam em 2000.
     */
    private val importPids = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Para a leitura da playlist que estiver rodando (ao apagar a playlist ou ao ler de novo). */
    fun stopImport(listId: String) {
        importPids.remove(listId)?.let { runCatching { YoutubeDL.getInstance().destroyProcessById(it) } }
        // Ids usados até a 1.15, caso tenham ficado presos.
        runCatching { YoutubeDL.getInstance().destroyProcessById("pl-import-$listId") }
    }

    /** A playlist inteira pelo extrator do NewPipe, ou null para usar o yt-dlp. */
    private suspend fun npWhole(listId: String, progress: (Int) -> Unit): Pair<String?, List<Item>>? {
        if (listId.startsWith("RD") || App.app.prefs.get().source != "newpipe") return null
        val pid = "np-import-$listId-${System.nanoTime()}"
        importPids[listId] = pid
        return try {
            val c = Continued { NpLists.playlist(listId) }
            val items = c.all { n -> if (importPids[listId] != pid) throw YoutubeDL.CanceledException(); progress(n) }
                .filter { !it.isPlaylist && it.title != "[Private video]" && it.title != "[Deleted video]" }.distinctBy { it.id }
            if (items.isEmpty()) error("a playlist veio vazia")
            c.title to items
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: YoutubeDL.CanceledException) { throw e }
        catch (e: Throwable) { android.util.Log.w("Browse", "o NewPipe não leu a playlist $listId, indo para o yt-dlp", e); null }
        finally { importPids.remove(listId, pid) }
    }

    suspend fun fetchWholePlaylist(listId: String, progress: (Int) -> Unit = {}): Pair<String?, List<Item>> = withContext(Dispatchers.IO) {
        // Uma leitura antiga da mesma playlist que ainda esteja rodando é parada antes de começar outra.
        stopImport(listId)
        npWhole(listId, progress)?.let { return@withContext it }
        App.app.ensureYtDlp()
        suspend fun run(): String {
            var n = 0
            val r = ytRequest(playlistUrl(listId)).apply { addOption("--flat-playlist"); addOption("-j"); addOption("--ignore-errors") }
            // Id de processo novo a cada leitura: o yt-dlp recusa um id que ainda esteja registrado.
            val pid = "pl-import-$listId-${System.nanoTime()}"
            importPids[listId] = pid
            return try { killOnCancel({ Streams.kill(pid) }) { ytRun {
                YoutubeDL.getInstance().execute(r, pid) { _, _, line ->
                    if (line.startsWith("{")) { n++; if (n % 25 == 0) progress(n) }
                }.out
            } } } finally { importPids.remove(listId, pid) }
        }
        val out = try { run() } catch (e: Exception) {
            if (!(e.message ?: "").contains("403")) throw e
            App.app.updateYtDlpAfterError(); run()
        }
        var title: String? = null
        val entries = org.json.JSONArray()
        out.lineSequence().filter { it.startsWith("{") }.forEach { l ->
            val o = runCatching { JSONObject(l) }.getOrNull() ?: return@forEach
            if (title == null) title = o.optString("playlist_title").ifBlank { o.optString("playlist").ifBlank { null } }
            entries.put(o)
        }
        val items = parse(JSONObject().put("entries", entries), null, null)
            .filter { !it.isPlaylist && it.title != "[Private video]" && it.title != "[Deleted video]" }
            .distinctBy { it.id }
        progress(items.size)
        title to items
    }

    /** Grava vídeos de uma vez só (em vez de um por um): bem mais rápido com milhares de vídeos. */
    private suspend fun saveVideos(items: List<Item>) {
        val db = App.app.db.videos()
        db.insertNew(items.map {
            Video(it.id, it.channelId ?: "", it.title, 0, it.thumb,
                if (it.isShort) VType.SHORT else if (it.isLive) VType.LIVE else VType.VIDEO,
                durationSec = it.durationSec, external = true, membersOnly = it.membersOnly)
        })
    }

    /** Copia a playlist inteira do YouTube para uma playlist sua no app. Devolve o nome e quantos vídeos entraram. */
    suspend fun importPlaylist(listId: String, fallbackName: String? = null, progress: (Int) -> Unit = {}): Pair<String, Int> {
        val (t, videos) = fetchWholePlaylist(listId, progress)
        if (videos.isEmpty()) error("Não achei vídeos nessa playlist. Ela pode ser privada.")
        val name = t ?: fallbackName ?: "Playlist do YouTube"
        val app = App.app
        app.db.withTransaction {
            saveVideos(videos)
            val id = app.db.playlists().create(Playlist(name = name, ytListId = listId))
            app.db.playlists().addAll(videos.mapIndexed { i, it -> PlaylistItem(id, it.id, i.toLong()) })
        }
        return name to videos.size
    }

    /**
     * Atualiza uma playlist que veio do YouTube: entram os vídeos novos e a ordem segue a do YouTube.
     * Vídeos que saíram de lá continuam na sua lista, no fim. Devolve quantos vídeos novos entraram.
     */
    suspend fun refreshPlaylist(playlistId: Long, listId: String, progress: (Int) -> Unit = {}): Int {
        val (_, videos) = fetchWholePlaylist(listId, progress)
        if (videos.isEmpty()) error("Não achei vídeos nessa playlist. Ela pode ter ficado privada.")
        val app = App.app
        val d = app.db.playlists()
        var added = 0
        app.db.withTransaction {
            d.setYtList(playlistId, listId)
            val have = d.videoIds(playlistId).toHashSet()
            saveVideos(videos.filter { it.id !in have })
            added = d.addAll(videos.filter { it.id !in have }.map { PlaylistItem(playlistId, it.id, 0) }).count { it != -1L }
            videos.forEachIndexed { i, it -> d.setPos(playlistId, it.id, i.toLong()) }
            val yt = videos.map { it.id }.toHashSet()
            have.filter { it !in yt }.forEachIndexed { k, vid -> d.setPos(playlistId, vid, (videos.size + k).toLong()) }
        }
        return added
    }

    /**
     * As listas do YouTube podem vir com o título traduzido. Quando o app já tem o vídeo
     * (do RSS do canal ou de quando você abriu), usa o título original guardado, e marca os só para membros.
     */
    private suspend fun withOriginal(items: List<Item>): List<Item> = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext items
        val known = runCatching { App.app.db.videos().getMany(items.map { it.id }) }.getOrDefault(emptyList()).associateBy { it.id }
        items.map { i -> known[i.id]?.let { k -> i.copy(title = k.title.ifBlank { i.title }, membersOnly = i.membersOnly || k.membersOnly) } ?: i }
    }

    /**
     * Vários vídeos de uma vez para a fila: uma leitura e uma gravação no banco, em vez de uma por vídeo.
     * Os que o app já conhece vêm com o título original e a posição guardada.
     */
    suspend fun videosFor(items: List<Item>): List<Pair<Video, String?>> = withContext(Dispatchers.IO) {
        val list = items.filter { !it.isPlaylist }.distinctBy { it.id }
        if (list.isEmpty()) return@withContext emptyList()
        val db = App.app.db.videos()
        val known = HashMap<String, Video>()
        list.map { it.id }.chunked(500).forEach { c -> db.getMany(c).forEach { known[it.id] = it } }
        val fresh = list.filter { it.id !in known }.map {
            Video(it.id, it.channelId ?: "", it.title, 0, it.thumb,
                if (it.isShort) VType.SHORT else if (it.isLive) VType.LIVE else VType.VIDEO,
                durationSec = it.durationSec, external = true, membersOnly = it.membersOnly)
        }
        if (fresh.isNotEmpty()) App.app.db.withTransaction { fresh.chunked(500).forEach { db.insertNew(it) } }
        fresh.forEach { known[it.id] = it }
        list.map { known.getValue(it.id) to it.channelName }
    }

    /**
     * A fila começou só com as páginas já abertas. Aqui o resto da playlist é lido em segundo plano
     * e entra no fim da fila, se você ainda estiver nela. Uma importação em andamento da mesma lista tem preferência.
     */
    fun continueQueue(listId: String, token: Long) {
        if (importPids.containsKey(listId)) return
        App.app.scope.launch {
            val all = runCatching { fetchWholePlaylist(listId).second }.getOrNull() ?: return@launch
            if (!PlayerHolder.sameQueue(token)) return@launch
            val have = PlayerHolder.queue.map { it.first.id }.toHashSet()
            val rest = all.filter { it.id !in have }
            if (rest.isNotEmpty()) PlayerHolder.appendQueue(token, videosFor(rest))
        }
    }

    /** Garante que o vídeo existe no banco (marcado como "de fora"), para tocar, guardar posição, pôr na fila ou na playlist. */
    suspend fun ensureVideo(it: Item): Video {
        val db = App.app.db.videos()
        db.get(it.id)?.let { return it }
        val v = Video(it.id, it.channelId ?: "", it.title, 0, it.thumb,
            if (it.isShort) VType.SHORT else if (it.isLive) VType.LIVE else VType.VIDEO,
            durationSec = it.durationSec, external = true, membersOnly = it.membersOnly)
        db.insertNew(listOf(v))
        return db.get(it.id) ?: v
    }

    /** Segue um canal (mesmo processo da aba Canais). Devolve o nome do canal. */
    suspend fun follow(channelId: String): String {
        val app = App.app
        val ch = Youtube.resolveChannel(channelId)
        val old = app.db.channels().get(ch.id)
        if (old == null) app.db.channels().upsert(ch)
        withContext(Dispatchers.IO) { runCatching { Checker.syncChannel(app, app.db.channels().get(ch.id)!!) } }
        return ch.name
    }

    fun views(n: Long?): String? = n?.let {
        when {
            it >= 1_000_000 -> "%.1f mi de views".format(it / 1_000_000.0).replace(".0 ", " ")
            it >= 1_000 -> "${it / 1_000} mil views"
            else -> "$it views"
        }
    }

    @Suppress("unused") private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
