package com.fotos.ytfav

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.launch
import androidx.room.withTransaction
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.util.concurrent.ConcurrentHashMap

/** Modo sono: pausa o player depois de X minutos, baixando o volume devagar no último minuto. */
object SleepTimer {
    var endAt by androidx.compose.runtime.mutableStateOf<Long?>(null)
    /** Pausar no fim do vídeo que está tocando (o player acerta o horário a cada segundo). */
    var atEnd by androidx.compose.runtime.mutableStateOf(false)
    fun set(minutes: Int) { atEnd = false; endAt = System.currentTimeMillis() + minutes * 60_000L }
    fun add(minutes: Int) {
        val now = System.currentTimeMillis()
        atEnd = false
        endAt = maxOf(now + 60_000L, (endAt ?: now) + minutes * 60_000L)
    }
    fun untilEnd() { atEnd = true; if (endAt == null) endAt = System.currentTimeMillis() + 60_000L }
    /** Minutos que faltam, arredondados para cima (null sem timer). */
    fun minutesLeft(now: Long = System.currentTimeMillis()): Int? = endAt?.let { (((it - now).coerceAtLeast(0) + 59_999) / 60_000).toInt() }
    fun cancel() { endAt = null; atEnd = false }
    fun remainingText(now: Long = System.currentTimeMillis()): String? {
        val e = endAt ?: return null
        val s = ((e - now) / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }
}

/** Endereços já resolvidos pelo yt-dlp, por ID do vídeo (nunca guardados em disco). */
/** Links prontos para o player: só os últimos vídeos ficam na memória. */
object Resolved { val map = Lru<String, Youtube.Resolved>(20) }

/**
 * Link recusado pelo YouTube (403 ou 410): repete uma vez na hora e depois busca um link novo em segundo plano,
 * tentando de novo a cada 3 s enquanto o som segue pelo que já está guardado. O próximo pedaço vem pelo link
 * novo, sem parar o vídeo. Só depois de várias buscas sem sucesso o erro chega ao player.
 */
@UnstableApi
object LinkPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val code = (info.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        if (code == null || !Streams.deadLink(code) || info.errorCount <= 1) return super.getRetryDelayMsFor(info)
        return if (Links.onDeadLink(info.loadEventInfo.dataSpec.uri.toString())) 3_000 else C.TIME_UNSET
    }
}

@UnstableApi
class YtSourceFactory(ctx: Context) : MediaSource.Factory {
    private companion object {
        /**
         * Com vídeo e som separados, o player carrega um de cada vez e só troca a cada tanto de bytes. No padrão (1 MB), o
         * som podia esperar 1 MB de imagem baixar para o vídeo começar: 1,6 s a mais numa internet de 5 Mbps.
         */
        const val TURN = 32 * 1024
    }
    private val def = DefaultMediaSourceFactory(ctx)
    override fun setDrmSessionManagerProvider(p: DrmSessionManagerProvider) = apply { def.setDrmSessionManagerProvider(p) }
    override fun setLoadErrorHandlingPolicy(p: LoadErrorHandlingPolicy) = apply { def.setLoadErrorHandlingPolicy(p) }
    override fun getSupportedTypes(): IntArray = def.supportedTypes
    override fun createMediaSource(item: MediaItem): MediaSource {
        val r = Resolved.map[item.mediaId] ?: return def.createMediaSource(item)
        val http = DefaultHttpDataSource.Factory().setDefaultRequestProperties(r.headers).setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000).setReadTimeoutMs(15_000)
        if (r.live && r.videoUrl != null) return androidx.media3.exoplayer.hls.HlsMediaSource.Factory(http).createMediaSource(item.buildUpon().setUri(r.videoUrl).build())
        // Pedido em partes só enquanto não tiver falhado neste celular; senão, o jeito simples da 1.1.
        Links.register(item.mediaId, r.videoUrl, r.audioUrl, r.bgAudio)
        val pf = (if (Streams.chunkingFor(item.mediaId)) ProgressiveMediaSource.Factory { ChunkedDataSource(http.createDataSource()) }
            else ProgressiveMediaSource.Factory(androidx.media3.datasource.ResolvingDataSource.Factory(http) { it.withUri(Links.resolve(it.uri)) }))
            .setLoadErrorHandlingPolicy(LinkPolicy).setContinueLoadingCheckIntervalBytes(TURN)
        // Tela apagada: um vídeo de arquivo único toca pelo arquivo só de som, sem baixar a imagem.
        if (r.videoUrl != null && r.audioUrl == null && r.bgAudio != null && BgVideo.useAudioFor(item.mediaId)) {
            val ha = DefaultHttpDataSource.Factory().setDefaultRequestProperties(r.bgHeaders.ifEmpty { r.headers }).setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000).setReadTimeoutMs(15_000)
            val pa = (if (Streams.chunkingFor(item.mediaId)) ProgressiveMediaSource.Factory { ChunkedDataSource(ha.createDataSource()) }
                else ProgressiveMediaSource.Factory(androidx.media3.datasource.ResolvingDataSource.Factory(ha) { it.withUri(Links.resolve(it.uri)) }))
                .setLoadErrorHandlingPolicy(LinkPolicy)
            return pa.createMediaSource(item.buildUpon().setUri(r.bgAudio).build())
        }
        val urls = listOfNotNull(r.videoUrl, r.audioUrl)
        val first = pf.createMediaSource(item.buildUpon().setUri(urls[0]).build())
        return if (urls.size == 1) first else MergingMediaSource(first, pf.createMediaSource(MediaItem.fromUri(urls[1])))
    }
}

@UnstableApi
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val main = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main + kotlinx.coroutines.SupervisorJob())
    private var pendingMs = 0L
    private var lastTick = 0L
    private var notifKey: String? = "inicio"
    /** Trechos do SponsorBlock do item atual (vazio para arquivos baixados, que já vêm cortados). */
    @Volatile private var segs: List<SponsorBlock.Seg> = emptyList()
    private var segsFor: String? = null

    private fun loadSegments(mediaId: String?) {
        segs = emptyList(); segsFor = mediaId
        if (mediaId == null || mediaId.startsWith("file:")) return
        val a = application as App
        main.launch {
            val st = a.prefs.get()
            if (!st.sbOn) return@launch
            val list = SponsorBlock.segments(mediaId, st.sbCats)
            if (segsFor == mediaId) segs = list
        }
    }

    /** ID do vídeo do item atual (também para arquivos baixados). */
    private suspend fun videoIdOf(mediaId: String?): String? {
        val id = mediaId ?: return null
        if (!id.startsWith("file:")) return id
        val dl = id.removePrefix("file:").toLongOrNull() ?: return null
        return (application as App).db.downloads().get(dl)?.videoId
    }

    /**
     * Fila única de gravações: posição, tempo assistido e "terminou" vão ao banco na ordem em que aconteceram,
     * então o fim do vídeo sempre prevalece sobre uma gravação de posição que chegou antes.
     */
    private val writes = kotlinx.coroutines.channels.Channel<suspend () -> Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    init { App.app.scope.launch(kotlinx.coroutines.Dispatchers.IO) { for (w in writes) runCatching { w() } } }
    private fun enqueue(w: suspend () -> Unit) { writes.trySend(w) }
    /** Canal do vídeo atual, guardado para não reler o vídeo a cada 10 s. */
    private var chFor: String? = null; private var chOf: String = ""

    /** Guarda o ponto onde parou e soma o tempo assistido. */
    private fun flush(p: Player) {
        val ms = pendingMs; pendingMs = 0
        val pos = p.currentPosition; val dur = p.duration; val mid = p.currentMediaItem?.mediaId
        val a = application as App
        val live = p.isCurrentMediaItemLive
        enqueue {
            val vid = videoIdOf(mid) ?: return@enqueue
            val keep = if (live) 0L else if (dur > 0 && pos > dur - 30_000) 0L else if (pos < 10_000) 0L else pos
            val now = System.currentTimeMillis()
            if (ms <= 0) { a.db.videos().savePlay(vid, keep, false, now); return@enqueue }
            if (chFor != vid) { chOf = a.db.videos().channelOf(vid) ?: ""; chFor = vid }
            val day = java.time.LocalDate.now(ZONE).toEpochDay()
            a.db.withTransaction {
                a.db.videos().savePlay(vid, keep, true, now)
                a.db.stats().ensure(vid, day, chOf)
                a.db.stats().add(vid, day, ms)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Volume igual entre vídeos: o medidor entra no caminho do som do próprio player (um por player).
        val level = LevelProcessor()
        AudioFx.level = level
        val renderers = object : androidx.media3.exoplayer.DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): androidx.media3.exoplayer.audio.AudioSink =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(level))
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
        }
        val player = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(YtSourceFactory(this))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // Guarda de 1,5 a 3 min à frente: a internet liga em rajadas a cada ~1,5 min em vez de a cada ~35 s.
            // O teto de 96 MB dá ~1,5 min mesmo em 1080p; em 360p os 3 min ocupam ~14 MB. Começa com 0,5 s guardado.
            .setLoadControl(androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(90_000, 180_000, 500, 2_000)
                .setTargetBufferBytes(96 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                // Guarda também os últimos 30 s já tocados: voltar 10 s usa o que está na memória, sem baixar tudo de novo.
                .setBackBuffer(30_000, true)
                .build())
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
            .build()
        PlayerHolder.servicePlayer = player
        val shown = SleepAwarePlayer(player)
        AudioFx.attach(player.audioSessionId)
        main.launch { (application as App).prefs.flow.collect { AudioFx.apply(it) } }
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    flush(player)
                    // Modo sono "fim do vídeo": para aqui, sem abrir o próximo da fila.
                    if (SleepTimer.atEnd) { SleepTimer.cancel(); player.volume = 1f }
                    // Fila ou playlist: terminou um vídeo, abre o próximo (funciona com a tela apagada).
                    else main.launch { if (!PlayerHolder.next()) PlayerHolder.finishedAll() }
                    val mid = player.currentMediaItem?.mediaId
                    (application as App).let { a -> enqueue { videoIdOf(mid)?.let { a.db.videos().finished(it) } } }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying) flush(player) }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                var c: Throwable? = error
                while (c != null && c !is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) c = c.cause
                Streams.lastHttpCode = (c as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode ?: 0
                // A recuperação fica aqui no serviço: funciona também com a tela apagada e o app em segundo plano.
                PlayerHolder.onPlayerError(error)
            }
            override fun onAudioSessionIdChanged(audioSessionId: Int) { AudioFx.attach(audioSessionId) }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // O mesmo vídeo recarregado (troca entre imagem e só som): mantém o tempo assistido e os trechos.
                if (mediaItem?.mediaId == null || mediaItem.mediaId != segsFor) { pendingMs = 0; loadSegments(mediaItem?.mediaId) }
                AudioFx.setLocal(mediaItem?.mediaId?.startsWith("file:") == true)
                level.newTrack(mediaItem?.mediaId)
            }
            override fun onMediaMetadataChanged(m: androidx.media3.common.MediaMetadata) { if (SleepTimer.endAt != null) main.launch { shown.refresh() } }
        })
        var ticks = 0
        main.launch {
            while (true) {
                // Parado e sem modo sono: olha a cada 5 s em vez de 1 s, para não acordar o celular à toa.
                kotlinx.coroutines.delay(if (player.isPlaying || player.playWhenReady || SleepTimer.endAt != null) 1000 else 5000)
                val now = System.currentTimeMillis()
                if (player.isPlaying) {
                    if (lastTick > 0) pendingMs += (now - lastTick).coerceIn(0, 2000)
                    if (++ticks % 10 == 0) flush(player)
                    // Vídeo longo: renova o link antes de ele vencer, sem parar o que está tocando.
                    if (ticks % 60 == 0) Links.renewIfNeeded(player.currentMediaItem?.mediaId)
                }
                lastTick = now
                if (player.isPlaying && segs.isNotEmpty()) {
                    val pos = player.currentPosition
                    segs.firstOrNull { pos >= it.startMs - 300 && pos < it.endMs - 500 }?.let { s ->
                        val target = if (player.duration > 0) minOf(s.endMs, player.duration - 1000) else s.endMs
                        if (target > pos) {
                            player.seekTo(target)
                            android.widget.Toast.makeText(this@PlaybackService, "${SponsorBlock.label(s.category)} pulado", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                // Live não tem fim marcado: espera ela acabar.
                if (SleepTimer.atEnd && player.isCurrentMediaItemLive) SleepTimer.endAt = now + 3600_000L
                else if (SleepTimer.atEnd && player.duration > 0) {
                    val sp = player.playbackParameters.speed.coerceAtLeast(0.25f)
                    SleepTimer.endAt = now + ((player.duration - player.currentPosition).coerceAtLeast(0) / sp).toLong() + 1500
                }
                val key = SleepNotif.key()
                if (key != notifKey) { notifKey = key; shown.refresh(); session?.setMediaButtonPreferences(SleepNotif.buttons()); SleepPanel.update(this@PlaybackService) }
                val end = SleepTimer.endAt
                if (end == null) { if (player.volume < 1f) player.volume = 1f }
                else {
                    val left = end - now
                    when {
                        left <= 0 -> { player.pause(); player.volume = 1f; SleepTimer.cancel() }
                        // Último minuto: o volume desce devagar (curva suave) até o player pausar.
                        left < 60_000 && player.isPlaying -> { val x = left / 60_000f; player.volume = (x * x).coerceAtLeast(0.03f) }
                        else -> if (player.volume < 1f) player.volume = 1f
                    }
                }
            }
        }
        val open = PendingIntent.getActivity(this, 6, Intent(this, MainActivity::class.java).putExtra("tab", "player").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, shown)
            .setSessionActivity(open)
            .setMediaButtonPreferences(SleepNotif.buttons())
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(s: MediaSession, c: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
                    MediaSession.ConnectionResult.AcceptedResultBuilder(s)
                        .setAvailableSessionCommands(SleepNotif.withCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS))
                        .setMediaButtonPreferences(SleepNotif.buttons())
                        .build()
                override fun onCustomCommand(s: MediaSession, c: MediaSession.ControllerInfo, cmd: androidx.media3.session.SessionCommand, args: android.os.Bundle): ListenableFuture<androidx.media3.session.SessionResult> {
                    SleepNotif.handle(cmd.customAction)
                    notifKey = SleepNotif.key(); shown.refresh(); s.setMediaButtonPreferences(SleepNotif.buttons()); SleepPanel.update(this@PlaybackService)
                    return Futures.immediateFuture(androidx.media3.session.SessionResult(androidx.media3.session.SessionResult.RESULT_SUCCESS))
                }
                override fun onAddMediaItems(s: MediaSession, c: MediaSession.ControllerInfo, items: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> =
                    Futures.immediateFuture(items.map { it.buildUpon().setUri(it.requestMetadata.mediaUri ?: android.net.Uri.parse("yt://" + it.mediaId)).build() }.toMutableList())
            })
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        SleepPanel.hide(this)
        PlayerHolder.servicePlayer = null
        AudioFx.release()
        session?.player?.let { flush(it) }
        writes.close() // grava o que estiver na fila e encerra
        main.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}

/**
 * Vídeo fora da tela: com a tela apagada ou o app em segundo plano, o player deixa de decodificar a imagem
 * (e, com vídeo e som em arquivos separados, deixa de baixar a imagem). Num arquivo único, depois de 30 s
 * troca para o arquivo só de som. Ao reabrir o app, a imagem volta onde o som está.
 */
@UnstableApi
object BgVideo {
    private val h = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile var hidden = false; private set
    /** Vídeos de arquivo único tocando pelo arquivo só de som. */
    private val audioOnly = java.util.Collections.synchronizedSet(HashSet<String>())
    private val hide = Runnable { videoOff() }
    private val swap = Runnable { swapToAudio() }

    /** O app ficou visível (true) ou saiu da tela (false). Espera 3 s antes de esconder, para trocas rápidas de app. */
    fun onUiVisible(visible: Boolean) {
        h.removeCallbacks(hide); h.removeCallbacks(swap)
        if (visible) videoOn() else h.postDelayed(hide, 3_000)
    }

    /** Com a tela apagada, um vídeo novo (o próximo da fila) já começa pelo arquivo só de som. */
    fun useAudioFor(id: String): Boolean {
        if (hidden) audioOnly += id
        return id in audioOnly
    }

    private fun player() = PlayerHolder.servicePlayer

    private fun videoOff() {
        val p = player() ?: return
        hidden = true
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        h.postDelayed(swap, 30_000)
    }

    private fun swapToAudio() {
        val p = player() ?: return
        if (!hidden) return
        val item = p.currentMediaItem ?: return
        if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) return
        val r = Resolved.map[item.mediaId] ?: return
        if (r.videoUrl == null || r.audioUrl != null || r.bgAudio == null || item.mediaId in audioOnly) return
        audioOnly += item.mediaId
        reload(p, item)
    }

    private fun videoOn() {
        hidden = false
        val p = player() ?: run { audioOnly.clear(); return }
        if (p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO))
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false).build()
        val item = p.currentMediaItem
        val was = item != null && item.mediaId in audioOnly
        audioOnly.clear()
        if (was && p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED) reload(p, item!!)
    }

    /** Recarrega o mesmo vídeo no mesmo ponto, mantendo tocando ou pausado. */
    private fun reload(p: Player, item: MediaItem) {
        val pos = p.currentPosition; val play = p.playWhenReady
        p.setMediaItem(item, pos); p.prepare(); p.playWhenReady = play
    }
}
