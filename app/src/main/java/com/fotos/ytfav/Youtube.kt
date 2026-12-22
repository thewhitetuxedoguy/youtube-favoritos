package com.fotos.ytfav

import android.util.Xml
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime

data class FeedEntry(val id: String, val title: String, val published: Long, val thumb: String?, val isShortLink: Boolean)
data class Feed(val title: String?, val author: String?, val entries: List<FeedEntry>)

object Youtube {
    private const val UA = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

    fun http(url: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 20000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9")
        c.setRequestProperty("Cookie", "SOCS=CAI; CONSENT=YES+1")
        return try {
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            code to body
        } finally { c.disconnect() }
    }

    fun parseFeed(xml: String): Feed {
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(xml.reader())
        val list = mutableListOf<FeedEntry>()
        var feedTitle: String? = null; var author: String? = null
        var inEntry = false; var inAuthor = false
        var id = ""; var title = ""; var pub = 0L; var thumb: String? = null; var short = false
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "entry" -> { inEntry = true; id = ""; title = ""; pub = 0; thumb = null; short = false }
                    "author" -> inAuthor = true
                    "yt:videoId" -> if (inEntry) id = p.nextText()
                    "title" -> { val t = p.nextText(); if (inEntry) title = t else if (feedTitle == null) feedTitle = t }
                    "name" -> if (inAuthor && !inEntry && author == null) author = p.nextText()
                        else if (inAuthor && inEntry && author == null) author = p.nextText()
                    "published" -> if (inEntry) pub = runCatching { OffsetDateTime.parse(p.nextText()).toInstant().toEpochMilli() }.getOrDefault(0)
                    "link" -> if (inEntry && (p.getAttributeValue(null, "href") ?: "").contains("/shorts/")) short = true
                    "media:thumbnail" -> if (inEntry) thumb = p.getAttributeValue(null, "url")
                }
                XmlPullParser.END_TAG -> when (p.name) {
                    "author" -> inAuthor = false
                    "entry" -> { inEntry = false; if (id.isNotBlank()) list += FeedEntry(id, title, pub, thumb, short) }
                }
            }
            ev = p.next()
        }
        return Feed(feedTitle, author, list)
    }

    fun channelFeed(id: String): Feed? = http("https://www.youtube.com/feeds/videos.xml?channel_id=$id").let { (c, b) -> if (c == 200) parseFeed(b) else null }
    fun playlistFeed(pl: String): Feed? = http("https://www.youtube.com/feeds/videos.xml?playlist_id=$pl").let { (c, b) -> if (c == 200) parseFeed(b) else null }

    /** O que veio de um canal. [full]: as listas por tipo foram lidas (e não só o RSS geral). */
    class ChannelRead(val entries: List<Pair<FeedEntry, Int>>, val full: Boolean)

    /**
     * Lê o que há de novo num canal, já separado por tipo.
     * [nothingNew] olha o RSS geral do canal (um pedido só) e diz se dá para parar ali; null vai direto para as listas por tipo.
     * [shorts]: sem os Shorts, a lista deles não é lida.
     */
    suspend fun fetchChannel(channelId: String, shorts: Boolean, nothingNew: (suspend (List<FeedEntry>) -> Boolean)?): ChannelRead {
        val general = if (nothingNew == null) null else runCatching { channelFeed(channelId) }.getOrNull()
        if (general != null && nothingNew != null && nothingNew(general.entries)) return ChannelRead(emptyList(), false)
        val rest = channelId.removePrefix("UC")
        val out = LinkedHashMap<String, Pair<FeedEntry, Int>>()
        var videosOk = false
        for ((prefix, type) in listOf("UULF" to VType.VIDEO, "UUSH" to VType.SHORT, "UULV" to VType.LIVE)) {
            if (type == VType.SHORT && !shorts) continue
            val f = runCatching { playlistFeed(prefix + rest) }.getOrNull() ?: continue
            if (type == VType.VIDEO) videosOk = true
            f.entries.forEach { if (!out.containsKey(it.id)) out[it.id] = it to type }
        }
        // A lista de vídeos não respondeu (falha do YouTube, ou canal só de Shorts ou lives): lê o RSS geral do canal e,
        // se ele também falhar, a página do canal pelo extrator do NewPipe. Falhando tudo, o canal conta como erro.
        if (!videosOk) {
            val f = general ?: runCatching { channelFeed(channelId) }.getOrNull()
            if (f != null) f.entries.forEach { if (!out.containsKey(it.id)) out[it.id] = it to (if (it.isShortLink) VType.SHORT else VType.VIDEO) }
            else NpExtract.recentVideos(channelId).forEach { if (!out.containsKey(it.id)) out[it.id] = it to VType.VIDEO }
        }
        return ChannelRead(out.values.toList(), videosOk)
    }

    /**
     * O RSS geral do canal mostra que nada mudou? Só se houver nele algum vídeo já guardado (senão pode ter saído mais do que
     * cabe na lista) e nenhum desconhecido. Shorts escondidos não contam: eles não são guardados.
     */
    fun nothingNew(entries: List<FeedEntry>, known: Set<String>, shorts: Boolean): Boolean {
        val l = if (shorts) entries else entries.filter { !it.isShortLink }
        return l.isNotEmpty() && l.all { it.id in known }
    }

    private val ucRe = Regex("(UC[\\w-]{22})")

    /** Foto do canal no JSON do yt-dlp: a "avatar_uncropped" ou a maior miniatura quadrada. */
    private fun avatarFromJson(node: org.json.JSONObject): String? {
        val arr = node.optJSONArray("thumbnails") ?: return null
        val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        list.firstOrNull { it.optString("id") == "avatar_uncropped" }?.optString("url")?.takeIf { it.isNotBlank() }?.let { return it }
        return list.filter { it.optInt("width") > 0 && it.optInt("width") == it.optInt("height") }
            .maxByOrNull { it.optInt("width") }?.optString("url")?.takeIf { it.isNotBlank() }
    }

    /** Foto de um canal já seguido, pela página do canal; null se não achar. */
    fun avatarOf(channelId: String): String? = runCatching {
        val (code, html) = http("https://www.youtube.com/channel/$channelId")
        if (code != 200) null
        else Regex("<meta property=\"og:image\" content=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
    }.getOrNull()

    /** Canais sem foto (seguidos pelo botão Seguir nas versões antigas): busca a foto de cada um. */
    suspend fun fillMissingAvatars() = withContext(Dispatchers.IO) {
        val dao = App.app.db.channels()
        dao.list().filter { it.avatarUrl.isNullOrBlank() }.forEach { ch ->
            avatarOf(ch.id)?.let { dao.setAvatar(ch.id, it) }
        }
    }

    /** Recebe link, @ ou ID e devolve o canal com nome e foto. */
    suspend fun resolveChannel(input: String): Channel = withContext(Dispatchers.IO) {
        val s = input.trim()
        val direct = Regex("channel/(UC[\\w-]{22})").find(s)?.groupValues?.get(1)
            ?: if (Regex("^UC[\\w-]{22}$").matches(s)) s else null
        val url = when {
            // Só o ID (vindo de "Seguir" na busca ou no canal): abre a página /channel/, não /@ID.
            direct != null && !s.contains("youtube.com") -> "https://www.youtube.com/channel/$direct"
            s.startsWith("@") -> "https://www.youtube.com/$s"
            s.startsWith("http") -> s.replace("m.youtube.com", "www.youtube.com")
            s.contains("youtube.com") -> "https://" + s.replace("m.youtube.com", "www.youtube.com")
            else -> "https://www.youtube.com/@$s"
        }
        val handle = Regex("/(@[^/?#]+)").find(url)?.groupValues?.get(1) ?: s.takeIf { it.startsWith("@") }
        var id = direct; var name: String? = null; var avatar: String? = null
        runCatching {
            val (code, html) = http(url)
            if (code == 200) {
                if (id == null) id = Regex("rel=\"canonical\" href=\"https://www\\.youtube\\.com/channel/(UC[\\w-]{22})").find(html)?.groupValues?.get(1)
                    ?: Regex("\"externalId\":\"(UC[\\w-]{22})\"").find(html)?.groupValues?.get(1)
                    ?: Regex("\"channelId\":\"(UC[\\w-]{22})\"").find(html)?.groupValues?.get(1)
                name = Regex("<meta property=\"og:title\" content=\"([^\"]+)\"").find(html)?.groupValues?.get(1)?.let(::unescape)
                avatar = Regex("<meta property=\"og:image\" content=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            }
        }
        if (id == null) {
            // Plano B: o yt-dlp descobre o ID
            App.app.ensureYtDlp()
            val r = ytRequest(url).apply {
                addOption("--flat-playlist"); addOption("--playlist-items", "0"); addOption("-J")
            }
            val out = ytRun { YoutubeDL.getInstance().execute(r).out }
            val node = org.json.JSONObject(out)
            id = node.optString("channel_id").takeIf { ucRe.matches(it) }
            if (name == null) name = node.optString("channel").ifBlank { null }
            if (avatar == null) avatar = avatarFromJson(node)
        }
        val cid = id ?: throw Exception("Não achei esse canal. Confira o link ou o @.")
        val feed = runCatching { channelFeed(cid) }.getOrNull()
        Channel(id = cid, name = name ?: feed?.author ?: feed?.title ?: cid, avatarUrl = avatar, handle = handle)
    }

    private fun unescape(s: String) = s.replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">")

    fun watchUrl(id: String) = "https://www.youtube.com/watch?v=$id"

    data class Resolved(val title: String, val videoUrl: String?, val audioUrl: String?, val headers: Map<String, String>, val duration: Int, val thumb: String?,
                        /** Só o som, para trocar pelo arquivo único quando a tela apaga (null se não houver). */
                        val bgAudio: String? = null, val bgHeaders: Map<String, String> = emptyMap(),
                        /** Live em andamento: [videoUrl] é a lista HLS. */
                        val live: Boolean = false)

    /** Pede ao yt-dlp os endereços para tocar agora (eles expiram em algumas horas). */
    suspend fun resolve(videoId: String, audioOnly: Boolean, maxHeight: Int): Resolved = withContext(Dispatchers.IO) {
        App.app.ensureYtDlp()
        val f = if (audioOnly) "ba[ext=m4a]/ba"
            else "bv*[height<=$maxHeight][ext=mp4]+ba[ext=m4a]/bv*[height<=$maxHeight]+ba/b[height<=$maxHeight]/b"
        val req = ytRequest(watchUrl(videoId)).apply { addOption("-f", f); addOption("--no-playlist") }
        val info = ytRun { YoutubeDL.getInstance().getInfo(req) }
        val reqF = info.requestedFormats
        val headers = info.httpHeaders ?: emptyMap()
        if (!reqF.isNullOrEmpty() && reqF.size >= 2) {
            val v = reqF.firstOrNull { it.vcodec != null && it.vcodec != "none" } ?: reqF[0]
            val a = reqF.firstOrNull { it !== v } ?: reqF[1]
            Resolved(info.title ?: "", v.url, a.url, headers, info.duration, info.thumbnail)
        } else if (audioOnly) Resolved(info.title ?: "", null, info.url, headers, info.duration, info.thumbnail)
        else Resolved(info.title ?: "", info.url, null, headers, info.duration, info.thumbnail)
    }

    data class Choice(val label: String, val format: String, val audioOnly: Boolean, val ext: String) {
        val compact get() = format.startsWith(COMPACT)
    }

    /** Marca no formato do download: baixar o áudio e recomprimir em Opus mono 32 kbps (feito para fala). */
    const val COMPACT = "compact:"

    /**
     * Áudio compacto: Opus mono a 32 kbps, uns 14 MB por hora. Parte do áudio AAC (m4a) porque o yt-dlp
     * só copia sem recomprimir quando o original já é Opus.
     */
    fun compactChoice(durationSec: Int) = Choice("Áudio compacto · Opus 32 kbps mono ${mb(durationSec * 4_000L)}".trim(),
        COMPACT + "ba[ext=m4a]/ba[acodec^=mp4a]/ba", true, "opus")

    /** Lista de qualidades para baixar, montada na hora. */
    suspend fun choices(videoId: String): Pair<List<Choice>, List<Choice>> = withContext(Dispatchers.IO) {
        // 1) Formatos já guardados deste vídeo, mesmo com o link vencido: aparecem na hora.
        fromStream(Streams.formatsOf(App.app, videoId))?.let { return@withContext it }
        // 2) A mesma busca da tela do vídeo e do player: se ela já estiver andando, espera ela em vez de começar
        //    outra; usa o Python que fica aberto e respeita a pausa depois de um aviso de robô (um pedido só).
        try { fromStream(Streams.get(App.app, videoId, Streams.HEIGHT, pid = "vs-$videoId"))?.let { return@withContext it } }
        catch (e: Exception) {
            // Aviso de robô, só para membros ou busca cancelada: não insiste com outro pedido.
            if (isBotCheck(e) || isMembersOnly(e) || e is YoutubeDL.CanceledException || Streams.backgroundPaused()) throw e
        }
        // 3) Último recurso: a lista completa pelo jeito antigo.
        App.app.ensureYtDlp()
        val info = ytRun { YoutubeDL.getInstance().getInfo(ytRequest(watchUrl(videoId)).apply { addOption("--no-playlist") }) }
        val fmts: List<VideoFormat> = info.formats ?: emptyList()
        fun size(f: VideoFormat) = if (f.fileSize > 0) f.fileSize else f.fileSizeApproximate
        val keep = originalAudioIds(fmts)
        val audios = fmts.filter { (it.vcodec == null || it.vcodec == "none") && it.acodec != null && it.acodec != "none" && it.url?.contains("m3u8") != true }
            .filter { keep == null || it.formatId in keep }
            .sortedByDescending { it.abr }
        val bestM4a = audios.firstOrNull { it.ext == "m4a" } ?: audios.firstOrNull()
        val audioChoices = audios.distinctBy { it.ext to it.abr }.take(5).map {
            Choice("${codecName(it.acodec, it.ext)} ${if (it.abr > 0) "${it.abr} kbps" else ""} ${mb(size(it))}".trim(), it.formatId ?: "ba", true, it.ext ?: "m4a")
        }.ifEmpty { listOf(Choice("Melhor áudio", "ba[ext=m4a]/ba", true, "m4a")) }
        val vids = fmts.filter { it.vcodec != null && it.vcodec != "none" && it.height > 0 && it.url?.contains("m3u8") != true }
        val byHeight = vids.groupBy { it.height }.toSortedMap(compareByDescending { it })
        val videoChoices = byHeight.map { (h, list) ->
            val v = list.firstOrNull { it.ext == "mp4" } ?: list.first()
            val total = size(v) + (bestM4a?.let { size(it) } ?: 0)
            Choice("${h}p ${if (v.fps > 30) "${v.fps}fps " else ""}${mb(total)}".trim(), "${v.formatId}+ba[ext=m4a]/${v.formatId}+ba", false, "mp4")
        }.ifEmpty { listOf(Choice("Melhor vídeo", "bv*+ba/b", false, "mp4")) }
        if (info.duration > 0) App.app.db.videos().setDuration(videoId, info.duration)
        info.title?.takeIf { it.isNotBlank() }?.let { App.app.db.videos().setTitle(videoId, it) }
        videoChoices to (audioChoices + compactChoice(info.duration))
    }

    /** Monta as opções de download a partir dos formatos já guardados; null se faltar vídeo ou áudio. */
    private fun fromStream(s: Streams.Stream?): Pair<List<Choice>, List<Choice>>? {
        if (s == null) return null
        val auds = s.fmts.filter { it.audio }.sortedByDescending { it.kbps }
        val vids = s.fmts.filter { !it.audio && it.res > 0 }
        if (auds.isEmpty() || vids.isEmpty()) return null
        fun ext(f: Streams.Fmt) = if (f.codec == "AAC") "m4a" else "webm"
        val bestM4a = auds.firstOrNull { it.codec == "AAC" } ?: auds.first()
        val audioChoices = auds.distinctBy { ext(it) to it.kbps }.take(5).map {
            Choice("${codecName(it.codec, ext(it))} ${if (it.kbps > 0) "${it.kbps} kbps" else ""} ${mb(it.size)}".trim(), "${it.id}/ba[ext=m4a]/ba", true, ext(it))
        }
        val videoChoices = vids.groupBy { it.res }.toSortedMap(compareByDescending { it }).map { (h, list) ->
            val v = list.firstOrNull { it.codec == "H.264" } ?: list.first()
            Choice("${h}p ${if (v.fps > 30) "${v.fps}fps " else ""}${mb(v.size + bestM4a.size)}".trim(),
                "${v.id}+ba[ext=m4a]/${v.id}+ba/bv*[height<=$h]+ba/b[height<=$h]", false, "mp4")
        }
        return videoChoices to (audioChoices + compactChoice(s.duration))
    }

    /** Nome do formato de áudio pelo codec (Opus, AAC), não pelo recipiente (WEBM, M4A), que confunde. */
    private fun codecName(codec: String?, ext: String?): String {
        val c = (codec ?: "").lowercase()
        return when {
            "opus" in c -> "Opus"
            c.startsWith("mp4a") || c == "aac" -> "AAC"
            "vorbis" in c -> "Vorbis"
            c.isNotBlank() && c != "none" -> codec!!.uppercase()
            ext == "webm" -> "Opus"
            ext == "m4a" -> "AAC"
            else -> (ext ?: "").uppercase()
        }
    }

    private fun mb(b: Long) = if (b <= 0) "" else "· %.0f MB".format(b / 1_048_576.0)
}
