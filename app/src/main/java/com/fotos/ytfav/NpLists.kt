package com.fotos.ytfav

import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.ListExtractor
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.stream.ContentAvailability
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

/**
 * Pesquisa, telas de canal e playlists pelo extrator do NewPipe: sem Python, e cada rolagem continua de onde parou.
 * As funções travam a thread enquanto falam com o YouTube. Se falharem, o [Browse] cai no yt-dlp.
 */
object NpLists {
    /** [tab]: "videos", "shorts" ou "playlists" (os nomes do extrator). */
    fun channel(id: String, tab: String): Chunk<Browse.Item> {
        NpExtract.init()
        val ex = ServiceList.YouTube.getChannelTabExtractorFromId("channel/$id", tab)
        ex.fetchPage()
        return chunk(ex, ex.initialPage, id)
    }

    /** [type]: "all", "videos", "channels" ou "playlists". */
    fun search(query: String, type: String): Chunk<Browse.Item> {
        NpExtract.init()
        val ex = ServiceList.YouTube.getSearchExtractor(query, listOf(type), "")
        ex.fetchPage()
        return chunk(ex, ex.initialPage, null)
    }

    fun playlist(id: String): Chunk<Browse.Item> {
        NpExtract.init()
        val ex = ServiceList.YouTube.getPlaylistExtractor(Browse.playlistUrl(id))
        ex.fetchPage()
        return chunk(ex, ex.initialPage, null, runCatching { ex.name }.getOrNull())
    }

    private fun <R : InfoItem> chunk(ex: ListExtractor<R>, p: ListExtractor.InfoItemsPage<R>, channelId: String?, title: String? = null): Chunk<Browse.Item> {
        val items = p.items.mapNotNull { item(it, channelId) }
        // Nada aproveitável e com erros de leitura: o YouTube mudou alguma coisa.
        if (items.isEmpty()) p.errors.firstOrNull()?.let { throw it }
        val next = if (p.hasNextPage()) p.nextPage else null
        return Chunk(items, title, if (next == null) null else ({ chunk(ex, ex.getPage(next), channelId) }))
    }

    private val VIDEO = Regex("(?:[?&]v=|/shorts/)([\\w-]{11})")
    private val LIST = Regex("[?&]list=([\\w-]+)")
    private val CHANNEL = Regex("/channel/(UC[\\w-]{22})")
    private fun Regex.id(s: String?) = s?.let { find(it)?.groupValues?.get(1) }

    private fun item(i: InfoItem, channelId: String?): Browse.Item? {
        val title = i.name.ifBlank { "(sem título)" }
        val pic = i.thumbnails.maxByOrNull { it.width }?.url
        return when (i) {
            is StreamInfoItem -> {
                val id = VIDEO.id(i.url) ?: return null
                Browse.Item(
                    id = id, title = title, durationSec = i.duration.takeIf { it > 0 }?.toInt(), thumb = "https://i.ytimg.com/vi/$id/mqdefault.jpg",
                    channelId = CHANNEL.id(i.uploaderUrl) ?: channelId, channelName = i.uploaderName?.ifBlank { null },
                    isShort = i.isShortFormContent, isLive = i.streamType == StreamType.LIVE_STREAM, views = i.viewCount.takeIf { it >= 0 },
                    membersOnly = i.contentAvailability == ContentAvailability.MEMBERSHIP,
                )
            }
            is PlaylistInfoItem -> Browse.Item(
                id = LIST.id(i.url) ?: return null, title = title, durationSec = null, thumb = pic,
                channelId = CHANNEL.id(i.uploaderUrl) ?: channelId, channelName = i.uploaderName?.ifBlank { null },
                isPlaylist = true, count = i.streamCount.takeIf { it >= 0 }?.toInt(),
            )
            is ChannelInfoItem -> {
                val id = CHANNEL.id(i.url) ?: return null
                Browse.Item(id = id, title = title, durationSec = null, thumb = pic, channelId = id, channelName = title, isChannel = true)
            }
            else -> null
        }
    }
}
