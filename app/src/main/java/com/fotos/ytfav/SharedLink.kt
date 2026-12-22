package com.fotos.ytfav

/** O que veio num texto compartilhado (o app do YouTube manda o link, às vezes com o título junto). */
sealed interface SharedLink {
    data class OfVideo(val id: String) : SharedLink
    data class OfPlaylist(val id: String) : SharedLink
    /** Endereço da página do canal; o ID ainda precisa ser descoberto. */
    data class OfChannel(val url: String) : SharedLink

    companion object {
        private val URL = Regex("https?://(?:(?:www|m|music)\\.)?(youtube\\.com|youtu\\.be)/(\\S+)", RegexOption.IGNORE_CASE)
        private val SHORT = Regex("^([\\w-]{11})(?![\\w-])")
        private val PATH = Regex("^(?:shorts|live|embed|v)/([\\w-]{11})(?![\\w-])")
        private val V = Regex("^watch/?\\?(?:\\S*&)?v=([\\w-]{11})(?![\\w-])")
        private val LIST = Regex("^playlist/?\\?(?:\\S*&)?list=([\\w-]+)")
        private val CHANNEL = Regex("^(@[^/?#\\s]+|channel/UC[\\w-]{22}|(?:c|user)/[^/?#\\s]+)")

        fun parse(text: String?): SharedLink? = URL.findAll(text ?: "").firstNotNullOfOrNull { m ->
            val path = m.groupValues[2]
            fun Regex.id() = find(path)?.groupValues?.get(1)
            if (m.groupValues[1].equals("youtu.be", true)) SHORT.id()?.let(::OfVideo)
            else (V.id() ?: PATH.id())?.let(::OfVideo) ?: LIST.id()?.let(::OfPlaylist) ?: CHANNEL.id()?.let { OfChannel("https://www.youtube.com/$it") }
        }
    }
}
