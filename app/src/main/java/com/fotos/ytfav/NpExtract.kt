package com.fotos.ytfav

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import java.net.HttpURLConnection
import java.net.URL

/**
 * Busca os links do vídeo com o extrator do NewPipe (biblioteca Java, roda direto no app, sem Python).
 * Costuma levar 1 a 2 s, contra vários segundos do yt-dlp no celular. O vídeo continua tocando no
 * player do app, com volume estável, SponsorBlock, gestos, timer e progresso.
 * Se falhar, o [Streams] cai no yt-dlp.
 */
object NpExtract {
    private const val TAG = "NpExtract"
    @Volatile private var ready = false
    private val LOC = Localization("pt", "BR")

    @Synchronized internal fun init() {
        if (ready) return
        org.schabi.newpipe.extractor.NewPipe.init(Http, LOC, ContentCountry("BR"))
        ready = true
    }

    /** Versão do extrator embutido (vem de app/versao.properties). */
    val VERSION: String = BuildConfig.NEWPIPE_EXTRACTOR.removePrefix("v")

    suspend fun fetch(id: String, height: Int): Streams.Stream = withContext(Dispatchers.IO) {
        init()
        val t0 = System.currentTimeMillis()
        val info = StreamInfo.getInfo(ServiceList.YouTube, Youtube.watchUrl(id))

        Regex("/channel/(UC[\\w-]{22})").find(info.uploaderUrl ?: "")?.groupValues?.get(1)?.let { ch -> runCatching { App.app.db.videos().fillChannel(id, ch) } }

        // Live em andamento: só a lista HLS serve; os formatos separados não tocam até ela acabar.
        if (info.streamType == StreamType.LIVE_STREAM || info.streamType == StreamType.AUDIO_LIVE_STREAM) {
            val hls = info.hlsUrl?.ifBlank { null } ?: error("O extrator do NewPipe não trouxe a live")
            return@withContext Streams.liveStream(id, info.name ?: "", info.thumbnails.maxByOrNull { it.width }?.url, height, hls,
                mapOf("User-Agent" to YoutubeParsingHelper.getVisionOsUserAgent(LOC)))
        }

        fun headersFor(url: String): Map<String, String> = when {
            YoutubeParsingHelper.isVisionOsStreamingUrl(url) -> mapOf("User-Agent" to YoutubeParsingHelper.getVisionOsUserAgent(LOC))
            else -> mapOf("User-Agent" to WEB_UA, "Origin" to "https://www.youtube.com", "Referer" to "https://www.youtube.com/")
        }

        val vids = info.videoOnlyStreams.filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }.mapNotNull { v ->
            val url = v.content
            val codec = (v.codec ?: "").lowercase().let { c ->
                when { c.startsWith("avc") -> "H.264"; c.startsWith("vp9") || c.startsWith("vp09") -> "VP9"; else -> return@mapNotNull null }
            }
            val w = v.width; val h = v.height
            val res = if (w > 0 && h > 0) minOf(w, h) else h
            if (res <= 0) return@mapNotNull null
            Streams.Fmt(v.itag.toString(), false, res, v.fps, codec, v.bitrate / 1000, v.itagItem?.contentLength ?: 0L, url, headersFor(url))
        }
        val auds = info.audioStreams.filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            // Só o áudio original: as dublagens automáticas ficam de fora.
            .filter { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }
            .mapNotNull { a ->
                val url = a.content
                val codec = (a.codec ?: "").lowercase().let { c ->
                    when { c.startsWith("mp4a") -> "AAC"; c.startsWith("opus") -> "Opus"; else -> return@mapNotNull null }
                }
                Streams.Fmt(a.itag.toString(), true, 0, 0, codec, a.averageBitrate, a.itagItem?.contentLength ?: 0L, url, headersFor(url))
            }
        // Vídeo e som juntos num arquivo só (abre mais rápido), até 480p.
        val progressive = info.videoStreams.filter {
            it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && !it.isVideoOnly &&
                it.format?.suffix == "mp4" && it.height in 1..480
        }.maxByOrNull { it.height }

        val all = vids + auds
        val bestV = vids.filter { it.res <= height }.let { l -> l.filter { it.codec == "H.264" }.maxByOrNull { it.res * 1000 + it.fps } ?: l.maxByOrNull { it.res * 1000 + it.fps } }
        val bestA = auds.filter { it.codec == "AAC" }.maxByOrNull { it.kbps } ?: auds.maxByOrNull { it.kbps }
        if (bestV == null && progressive == null) error("O extrator do NewPipe não trouxe o vídeo")

        val urls = all.map { it.url } + listOfNotNull(progressive?.content)
        val exp = urls.mapNotNull { Regex("[?&]expire=(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull()?.times(1000) }.minOrNull()
            ?: (System.currentTimeMillis() + 4 * 3600_000L)
        val dur = info.duration.toInt()
        if (dur > 0) runCatching { App.app.db.videos().setDuration(id, dur) }
        val thumb = info.thumbnails.maxByOrNull { it.width }?.url
        Log.i(TAG, "$id em ${System.currentTimeMillis() - t0} ms: ${vids.size} vídeos, ${auds.size} áudios")
        val pUrl = progressive?.content
        Streams.Stream(id, info.name ?: "", dur, thumb, emptyMap(),
            bestV?.url, bestA?.url, pUrl, progressive?.height ?: 0, height, exp,
            bestV?.headers ?: emptyMap(), bestA?.headers ?: emptyMap(), pUrl?.let { headersFor(it) } ?: emptyMap(), all)
    }

    /**
     * Vídeos dos últimos 2 dias pela página do canal, para quando o RSS do YouTube não responde. Os mais antigos ficam
     * de fora: a data aqui é aproximada ("há 3 dias") e eles entrariam nas Novidades como se fossem novos.
     */
    fun recentVideos(channelId: String): List<FeedEntry> {
        init()
        val ex = ServiceList.YouTube.getChannelTabExtractorFromId("channel/$channelId", ChannelTabs.VIDEOS)
        ex.fetchPage()
        val now = System.currentTimeMillis()
        return ex.initialPage.items.filterIsInstance<StreamInfoItem>().mapNotNull { v ->
            val id = Regex("[?&]v=([\\w-]{11})").find(v.url)?.groupValues?.get(1) ?: return@mapNotNull null
            val at = v.uploadDate?.instant?.toEpochMilli() ?: return@mapNotNull null
            if (at > now || now - at > 2 * 86_400_000L) return@mapNotNull null
            FeedEntry(id, v.name, at, "https://i.ytimg.com/vi/$id/mqdefault.jpg", false)
        }
    }

    private const val WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

    /** O que o extrator usa para falar com o YouTube. */
    private object Http : Downloader() {
        override fun execute(request: Request): Response {
            val c = (URL(request.url()).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 20_000
                requestMethod = request.httpMethod()
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", WEB_UA)
                request.headers().forEach { (k, vs) -> vs.forEachIndexed { i, v -> if (i == 0) setRequestProperty(k, v) else addRequestProperty(k, v) } }
            }
            try {
                request.dataToSend()?.let { body -> c.doOutput = true; c.outputStream.use { it.write(body) } }
                val code = c.responseCode
                if (code == 429) throw org.schabi.newpipe.extractor.exceptions.ReCaptchaException("O YouTube pediu verificação", request.url())
                val stream = if (code >= 400) c.errorStream else c.inputStream
                val body = stream?.bufferedReader()?.use { it.readText() }
                val headers = c.headerFields.filterKeys { it != null }
                return Response(code, c.responseMessage ?: "", headers, body, c.url.toString())
            } finally { c.disconnect() }
        }
    }
}
