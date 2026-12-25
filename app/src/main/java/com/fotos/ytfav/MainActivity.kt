package com.fotos.ytfav

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.selection.selectable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import android.Manifest
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import kotlinx.coroutines.flow.map
import androidx.annotation.OptIn
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import coil3.compose.AsyncImage
import com.fotos.ytfav.ui.*
import com.google.common.util.concurrent.MoreExecutors

/** Guarda o controle do player (o áudio roda no serviço e continua com a tela apagada). */
object PlayerHolder {
    var controller by mutableStateOf<MediaController?>(null)
    /** O player do próprio serviço, para a fila andar mesmo com o app fechado e a tela apagada. */
    var servicePlayer: Player? = null
    private fun player(): Player? = controller ?: servicePlayer
    var title by mutableStateOf<String?>(null)
    var isPlaying by mutableStateOf(false)
    var audioOnly by mutableStateOf(false)

    /** Etapa mostrada no player enquanto o vídeo prepara; null quando já está tocando. */
    var stage by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)
    /** Miniatura do vídeo que está abrindo, no lugar da tela preta; null depois da primeira imagem. */
    var poster by mutableStateOf<String?>(null)
        private set
    /** "fast" (arquivo único, abre rápido), "hd" (automático com vídeo e som separados), "pick" (escolhida no seletor) ou "audio". */
    var mode by mutableStateOf("hd")
    /** Formato escolhido no seletor: id do vídeo (modo pick) ou do áudio (modo audio). */
    var pickId by mutableStateOf<String?>(null)
    /** Formato que a reserva do automático (modo hd) está tocando; null se for o que o yt-dlp escolheu. */
    var autoFmt by mutableStateOf<Streams.Fmt?>(null)
    /** Qualidade escolhida que não abriu neste vídeo: a reserva não tenta a mesma de novo. */
    private var badPick: String? = null
    var loadingFormats by mutableStateOf(false)
    /** Tempo que o link levou para chegar neste vídeo (null = já estava guardado). */
    var linkMs by mutableStateOf<Long?>(null)
    /** Do toque até o vídeo começar, para conferir no celular (null se ele começou com o app fora da tela). */
    var openMs by mutableStateOf<Long?>(null)
        private set
    private var openedAt = 0L
    /** Quando o link deste vídeo chegou do yt-dlp (0 = veio do cache). */
    private var linkAt = 0L
    var stream by mutableStateOf<Streams.Stream?>(null)
    private var last: Triple<Video, String?, Boolean>? = null
    fun currentId(): String? = last?.first?.id
    private var retried = false
    private var job: kotlinx.coroutines.Job? = null
    private val scope = kotlinx.coroutines.MainScope()

    /** Fila para tocar uma playlist em sequência. */
    private var queueNow by mutableStateOf<List<Pair<Video, String?>>>(emptyList())
    private var indexNow by mutableStateOf(-1)
    var queue: List<Pair<Video, String?>>
        get() = queueNow
        set(v) { queueNow = v; persist() }
    var queueIndex: Int
        get() = indexNow
        set(v) { indexNow = v; persist() }
    var queueName by mutableStateOf<String?>(null)

    /** Fila de antes de fechar o app, esperando você tocar em continuar. Nada é buscado até lá. */
    var parked by mutableStateOf(false)
        private set
    /** A fila chegou ao fim: não há o que continuar depois. */
    private var allDone = false
    private var saveJob: kotlinx.coroutines.Job? = null

    /** Guarda a fila no celular, juntando mudanças seguidas numa gravação só. */
    private fun persist() {
        saveJob?.cancel()
        saveJob = scope.launch {
            kotlinx.coroutines.delay(500)
            val cur = last
            val q = when {
                cur == null || allDone -> null
                queue.isEmpty() -> SavedQueue(null, 0, cur.third, listOf(cur.first to cur.second))
                else -> SavedQueue.of(queueName ?: "Fila", queueIndex.coerceIn(queue.indices), cur.third, queue)
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { QueueFile.save(q) }
        }
    }
    fun finishedAll() { allDone = true; persist() }

    /** O app abriu com o player vazio: deixa a fila guardada pronta no miniplayer. */
    fun restoreSaved() {
        fun idle() = job?.isActive != true && stage == null && error == null && (player()?.mediaItemCount ?: 0) == 0
        if (parked || !idle()) return
        scope.launch {
            val q = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { QueueFile.load() } ?: return@launch
            if (parked || !idle()) return@launch
            queueToken++
            val (v, ch) = q.items[q.index]
            queueNow = if (q.name == null) emptyList() else q.items
            indexNow = if (q.name == null) -1 else q.index
            queueName = q.name; last = Triple(v, ch, q.audio); stream = null; pickId = null
            title = v.title; audioOnly = q.audio; allDone = false; parked = true
        }
    }

    /** Continua a fila guardada do ponto onde parou. */
    fun resumeSaved() {
        val l = last ?: return
        if (parked) open(l.first, l.second, l.third, keepQueue = true)
    }

    /** Muda a cada fila nova: o que chegar atrasado para uma fila antiga é ignorado. */
    private var queueToken = 0L
    fun sameQueue(token: Long) = token == queueToken && queue.isNotEmpty()
    fun appendQueue(token: Long, more: List<Pair<Video, String?>>) {
        if (!sameQueue(token) || more.isEmpty()) return
        val have = queue.map { it.first.id }.toHashSet()
        val add = more.filter { it.first.id !in have }
        if (add.isEmpty()) return
        val wasLast = !hasNext()
        queue = queue + add
        if (wasLast) prepareNext()
    }

    fun playQueue(name: String, items: List<Pair<Video, String?>>, start: Int = 0, audio: Boolean = false): Long {
        if (items.isEmpty()) return -1
        queueToken++
        queue = items; queueIndex = start.coerceIn(0, items.size - 1); queueName = name
        val (v, ch) = items[queueIndex]
        open(v, ch, audio, keepQueue = true)
        return queueToken
    }

    /**
     * Fila de reprodução: "a seguir" entra logo depois do vídeo atual, senão vai pro fim.
     * Se nada estiver tocando, começa a tocar na hora. Devolve o texto do aviso.
     */
    fun enqueue(v: Video, channel: String?, next: Boolean): String {
        val cur = last
        val p = player()
        // O vídeo atual já terminou (ou parou por erro) e nada está abrindo: não há "depois do atual"
        // para esperar, então o novo vídeo toca na hora em vez de ficar parado na fila.
        val over = !parked && job?.isActive != true && (p == null || p.playbackState == Player.STATE_ENDED || p.playbackState == Player.STATE_IDLE)
        if (queue.isEmpty()) {
            if (cur == null || !parked && (over || p?.currentMediaItem?.mediaId != cur.first.id)) {
                playQueue("Fila", listOf(v to channel), 0, false); return "Tocando agora"
            }
            queue = listOf(cur.first to cur.second, v to channel); queueIndex = 0; queueName = "Fila"
            prepareNext()
            return if (next) "Toca a seguir" else "Adicionado à fila"
        }
        val l = queue.toMutableList()
        val at = if (next) queueIndex + 1 else l.size
        l.add(at, v to channel); queue = l
        if (over && at == queueIndex + 1) { next(); return "Tocando agora" }
        if (at == queueIndex + 1) prepareNext()
        return if (next) "Toca a seguir" else "Adicionado à fila (${l.size - queueIndex - 1} na frente)"
    }

    fun jump(i: Int) {
        if (i !in queue.indices) return
        queueIndex = i
        val (v, ch) = queue[i]
        open(v, ch, audioOnly, fromStart = true, keepQueue = true)
    }

    fun removeAt(i: Int) {
        if (i !in queue.indices || i == queueIndex) return
        val l = queue.toMutableList(); l.removeAt(i); queue = l
        if (i < queueIndex) queueIndex--
        prepareNext()
    }

    fun moveItem(i: Int, d: Int) {
        val j = i + d
        if (i !in queue.indices || j !in queue.indices) return
        val l = queue.toMutableList(); val t = l[i]; l[i] = l[j]; l[j] = t; queue = l
        queueIndex = when (queueIndex) { i -> j; j -> i; else -> queueIndex }
        prepareNext()
    }

    fun hasNext() = queueIndex >= 0 && queueIndex < queue.size - 1
    fun hasPrevious() = queueIndex > 0
    fun next(): Boolean {
        if (!hasNext()) return false
        queueIndex++
        val (v, ch) = queue[queueIndex]
        open(v, ch, audioOnly, fromStart = true, keepQueue = true)
        return true
    }
    fun previous() {
        if (queueIndex <= 0) return
        queueIndex--
        val (v, ch) = queue[queueIndex]
        open(v, ch, audioOnly, fromStart = true, keepQueue = true)
    }

    /** O jeito de tocar e, se há uma qualidade escolhida para esta rede, o formato dela. */
    private fun choose(s: Streams.Stream, audio: Boolean): Pair<String, String?> {
        if (audio) return "audio" to null
        val saved = Streams.savedQuality().toIntOrNull()
        val want = if (saved != null) Streams.videoOptions(s).filter { it.res <= saved }.maxWithOrNull(compareBy<Streams.Fmt> { it.res }.thenBy { it.fps }) else null
        return if (want != null && Streams.bestAudio(s) != null) "pick" to want.id else autoMode(s) to null
    }
    private fun autoMode(s: Streams.Stream) = if (s.fast != null && Streams.fastFor(s.videoId)) "fast" else "hd"

    /** Os arquivos que tocam [s] desse jeito e o formato do automático (modo hd). [except]: qualidade que já não abriu. */
    private fun files(s: Streams.Stream, mode: String, pick: String?, except: String?): Pair<Youtube.Resolved, Streams.Fmt?> {
        val pv = pick?.let { id -> s.fmts.firstOrNull { it.id == id } }
        val hdAudio = Streams.bestAudio(s)?.url ?: s.audio
        val hd = if (mode == "hd" && hdAudio != null) Streams.autoVideo(s, except) else null
        return when {
            mode == "pick" && pv != null -> Youtube.Resolved(s.title, pv.url, Streams.bestAudio(s)?.url, pv.headers.ifEmpty { s.headers }, s.duration, s.thumb)
            mode == "audio" && pv != null && pv.audio -> Youtube.Resolved(s.title, null, pv.url, pv.headers.ifEmpty { s.headers }, s.duration, s.thumb)
            mode == "audio" -> if (s.audio != null) Youtube.Resolved(s.title, null, s.audio, s.ah.ifEmpty { s.headers }, s.duration, s.thumb)
                       else Youtube.Resolved(s.title, null, s.fast, s.fh.ifEmpty { s.headers }, s.duration, s.thumb)
            mode == "fast" -> Youtube.Resolved(s.title, s.fast, null, s.fh.ifEmpty { s.headers }, s.duration, s.thumb,
                bgAudio = s.audio, bgHeaders = s.ah.ifEmpty { s.headers })
            hd != null -> Youtube.Resolved(s.title, hd.url, hdAudio, hd.headers.ifEmpty { s.headers }, s.duration, s.thumb)
            // Último recurso: sem a lista de formatos, toca o que o yt-dlp escolheu.
            else -> if (s.video != null && s.audio != null) Youtube.Resolved(s.title, s.video, s.audio, s.vh.ifEmpty { s.headers }, s.duration, s.thumb)
                    else Youtube.Resolved(s.title, s.video ?: s.fast, null, s.vh.ifEmpty { s.headers }, s.duration, s.thumb)
        } to hd
    }

    /** O link chegou antes do toque: baixa o começo do que vai tocar. */
    private fun warm(s: Streams.Stream, audio: Boolean, resume: Boolean) {
        if (s.hls != null) return
        val (m, pick) = choose(s, audio)
        Heads.fetch(s.videoId, files(s, m, pick, null).first, resume, ahead = true)
    }

    /** Tela do vídeo aberta: deixa o Assistir pronto, com o link e, se [heads] ainda quiser quando ele chegar, o começo do vídeo. */
    suspend fun prepare(id: String, heads: suspend () -> Boolean) {
        val app = App.app
        val s = Streams.cached(app, id, Streams.HEIGHT)
            ?: if (Streams.backgroundPaused()) return else Streams.get(app, id, Streams.HEIGHT, pid = "vs-$id")
        if (!heads()) return
        val resume = (app.db.videos().get(id)?.positionMs ?: 0) > 0
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { if (!playingNow(id)) warm(s, audio = false, resume = resume) }
    }

    /**
     * Este vídeo já está aberto no player: segue de onde está, sem buscar nem carregar de novo. Como num vídeo avulso,
     * a fila some. Devolve false se for preciso abrir.
     */
    fun keepPlaying(id: String, audio: Boolean): Boolean {
        if (parked || error != null || audioOnly != audio || currentId() != id || !playingNow(id)) return false
        queueToken++; cancelNext(""); queue = emptyList(); queueIndex = -1; queueName = null
        player()?.play()
        return true
    }

    /** Abre um vídeo: usa o link guardado se houver, senão chama o yt-dlp mostrando cada etapa. */
    fun open(v: Video, channel: String?, audio: Boolean, fromStart: Boolean = false, fresh: Boolean = false, startAt: Long? = null, keepQueue: Boolean = false) {
        // Vídeo avulso: a fila antiga some, e o que ainda chegar dela em segundo plano é ignorado.
        if (!keepQueue && !fresh) { queueToken++; queue = emptyList(); queueIndex = -1; queueName = null }
        last = Triple(v, channel, audio)
        parked = false; allDone = false; persist()
        file = null; fileGone = null; badPick = null
        if (!fresh) { retried = false; netTries = 0 }
        Streams.stopPrefetch(v.id)
        cancelNext(v.id)
        job?.cancel(); error = null; title = v.title; audioOnly = audio; poster = v.thumbnail
        openedAt = System.currentTimeMillis(); openMs = null
        // Some com as qualidades do vídeo anterior: senão "Trocar" tocaria o link dele.
        if (stream?.videoId != v.id) { stream = null; pickId = null }
        player()?.let { it.stop(); it.clearMediaItems() }
        watchdog?.cancel()
        val gen = ++openGen
        var timedOut = false
        job = scope.launch {
            try {
                val app = App.app
                if (fresh) Streams.invalidate(v.id)
                linkMs = null; linkAt = 0L
                val s = Streams.cached(app, v.id, Streams.HEIGHT) ?: run {
                    // O NewPipe não usa o Python: só espera ele abrir quando a busca é direto pelo yt-dlp.
                    if (!app.ytReady && Streams.needsYtDlp(v.id)) { stage = "Preparando o yt-dlp..."; app.ensureYtDlp() }
                    stage = "Buscando o vídeo no YouTube..."
                    val t0 = System.currentTimeMillis()
                    // Vigia: avisa se demorar e, depois de 60 s, para a busca e mostra o erro com Tentar de novo.
                    val me = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                    watchdog = scope.launch {
                        kotlinx.coroutines.delay(20_000)
                        if (stillWaiting(me, gen, v.id) && error == null) stage = "O YouTube está lento, ainda buscando..."
                        kotlinx.coroutines.delay(40_000)
                        if (stillWaiting(me, gen, v.id)) {
                            timedOut = true
                            Streams.abort(v.id)
                            me?.cancel()
                            stage = null
                            error = "O YouTube não respondeu em 1 minuto. Confira a internet e toque em Tentar de novo."
                        }
                    }
                    try { Streams.get(app, v.id, Streams.HEIGHT, fresh).also { linkAt = System.currentTimeMillis(); linkMs = linkAt - t0 } }
                    finally { watchdog?.cancel() }
                }
                stream = s
                val (m, pick) = choose(s, audio)
                mode = m; pickId = pick
                stage = "Carregando..."
                // O app acabou de abrir e o player ainda está conectando: espera por ele em vez de dar erro.
                if (player() == null) kotlinx.coroutines.withTimeoutOrNull(5_000) { snapshotFlow { controller }.first { it != null } }
                start(v, channel, s, startAt ?: if (fromStart) 0L else v.positionMs)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Throwable) { if (!timedOut && gen == openGen && !playingNow(v.id)) {
                stage = null
                if (offline()) { error = "Sem internet. Volto a tocar daqui quando a conexão voltar."; resumeOnNetwork() } else error = friendlyError(e)
            } }
        }
    }
    private var watchdog: kotlinx.coroutines.Job? = null
    private var openGen = 0

    /** O vigia só age se esta ainda for a última abertura e o player não estiver tocando o vídeo. */
    private fun stillWaiting(me: kotlinx.coroutines.Job?, gen: Int, id: String): Boolean {
        if (me?.isActive != true || gen != openGen) return false
        return !playingNow(id)
    }

    private fun playingNow(id: String): Boolean {
        val c = player() ?: return false
        return c.currentMediaItem?.mediaId == id &&
            (c.isPlaying || c.playbackState == Player.STATE_READY || c.playbackState == Player.STATE_BUFFERING)
    }

    /**
     * Chamado quando o player começa a tocar: some com aviso de busca e erro que tenham ficado para trás.
     * [seen]: false se ele começou antes, com o app fora da tela.
     */
    fun onStartedPlaying(seen: Boolean = true) {
        val c = player() ?: return
        if (c.currentMediaItem?.mediaId?.startsWith("file:") == false && c.currentMediaItem?.mediaId != last?.first?.id) return
        watchdog?.cancel()
        error = null; stage = null; poster = null
        if (openedAt > 0 && seen) openMs = System.currentTimeMillis() - openedAt
        openedAt = 0
    }

    private fun start(v: Video, channel: String?, s: Streams.Stream, pos: Long, play: Boolean = true) {
        val c = player() ?: run { stage = null; error = "O player ainda não está pronto. Toque em Tentar de novo."; return }
        if (s.hls != null) { startLive(c, v, channel, s, play); return }
        limitVideo(c, null)
        val (r, hd) = files(s, mode, pickId, badPick)
        autoFmt = hd
        // O pedido sai já, enquanto o player se prepara; se a tela do vídeo pediu antes, é o mesmo.
        Heads.fetch(v.id, r, resume = pos > 0, ahead = false)
        Resolved.map[v.id] = r
        Links.reset(v.id)
        c.setMediaItem(itemFor(v, channel), pos); c.prepare(); c.playWhenReady = play
        title = v.title
        prepareNext()
    }

    private fun itemFor(v: Video, channel: String?): MediaItem = MediaItem.Builder().setMediaId(v.id).setUri("yt://" + v.id)
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse("yt://" + v.id)).build())
        .setMediaMetadata(MediaMetadata.Builder().setTitle(v.title).setArtist(channel).setArtworkUri(v.thumbnail?.let(Uri::parse)).build())
        .build()

    /** Live em andamento: começa no ponto ao vivo e a qualidade se ajusta sozinha. "Ouvir" usa a imagem mais leve. */
    private fun startLive(c: Player, v: Video, channel: String?, s: Streams.Stream, play: Boolean) {
        autoFmt = null; pickId = null; mode = if (audioOnly) "audio" else "hd"
        Resolved.map[v.id] = Youtube.Resolved(s.title, s.hls, null, s.headers, 0, s.thumb, live = true)
        limitVideo(c, if (audioOnly) 144 else if (Streams.onWifi()) 1080 else Streams.autoMax(false))
        c.setMediaItem(itemFor(v, channel)); c.prepare(); c.playWhenReady = play
        title = v.title
        prepareNext()
    }

    /** Teto de resolução das lives; null tira o teto (nos outros vídeos quem escolhe é o seletor). */
    private var limited = false
    private fun limitVideo(c: Player, max: Int?) {
        if (max == null && !limited) return
        limited = max != null
        c.trackSelectionParameters = c.trackSelectionParameters.buildUpon().setMaxVideoSize(Int.MAX_VALUE, max ?: Int.MAX_VALUE).build()
    }

    private var liveRetryAt = 0L
    private fun onLiveError(e: androidx.media3.common.PlaybackException, c: Player, net: Boolean) {
        val (v, ch, audio) = last ?: return
        val now = System.currentTimeMillis()
        when {
            // Ficou muito para trás do ponto ao vivo (pausa longa): volta para ele.
            e.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> { stage = "Voltando para o ao vivo..."; c.seekToDefaultPosition(); c.prepare() }
            net && offline() -> { stage = null; error = "Sem internet. Volto a tocar daqui quando a conexão voltar."; resumeOnNetwork() }
            // Link vencido ou live que acabou: busca de novo. Se acabou, já vem como vídeo normal.
            now - liveRetryAt > 60_000 && !Streams.backgroundPaused() -> { liveRetryAt = now; stage = "Buscando a live de novo..."; open(v, ch, audio, fresh = true, startAt = 0, keepQueue = true) }
            else -> { stage = null; error = "A live não abriu. Ela pode ter terminado; tente de novo daqui a pouco." }
        }
    }

    private var nextJob: kotlinx.coroutines.Job? = null
    @Volatile private var nextId: String? = null

    /**
     * Fila: busca o link do próximo vídeo enquanto o atual toca, para ele começar quase na hora.
     * Só o próximo, e é cancelado se você abrir outro vídeo.
     */
    private fun prepareNext() {
        if (parked) return
        val n = queue.getOrNull(queueIndex + 1)?.first
        if (n != null && n.id == nextId) return // já está buscando esse
        cancelNext(n?.id ?: "")
        if (n == null || n.id == last?.first?.id) return
        nextJob = scope.launch {
            kotlinx.coroutines.delay(8_000)
            val app = App.app
            val h = Streams.HEIGHT
            var s = Streams.cached(app, n.id, h)
            if (s == null && !Streams.backgroundPaused()) {
                nextId = n.id
                try { s = runCatching { Streams.get(app, n.id, h, pid = "nx-${n.id}") }.getOrNull() } finally { if (nextId == n.id) nextId = null }
            }
            ensureActive()
            s?.let { warm(it, audioOnly, resume = false) }
        }
    }

    private fun cancelNext(except: String) {
        val id = nextId
        if (id != null && id == except) return // é o vídeo que você abriu: deixa a busca terminar
        nextJob?.cancel()
        if (id != null) { Streams.kill("nx-$id"); nextId = null }
    }

    /**
     * Escolha feita no seletor de qualidade: "auto", "v:<id>" (vídeo) ou "a:<id>" (só áudio).
     * Continua do mesmo ponto. A resolução (ou Automática) vira o padrão da rede em uso.
     */
    fun select(choice: String) {
        val (v, ch, _) = last ?: return
        val s = stream?.takeIf { it.videoId == v.id } ?: return
        val pos = player()?.currentPosition ?: 0L
        // Pausado continua pausado depois de trocar a qualidade.
        val play = player()?.playWhenReady ?: true
        val id = choice.substringAfter(":", "")
        when {
            choice == "auto" -> {
                pickId = null; audioOnly = false
                mode = autoMode(s)
                Streams.saveQuality("auto")
            }
            choice.startsWith("v:") -> {
                val f = s.fmts.firstOrNull { it.id == id } ?: return
                pickId = id; mode = "pick"; audioOnly = false
                Streams.saveQuality(f.res.toString())
            }
            choice.startsWith("a:") -> { pickId = id; mode = "audio"; audioOnly = true }
        }
        last = Triple(v, ch, audioOnly); persist()
        error = null; stage = if (play) "Carregando..." else null
        start(v, ch, s, pos, play)
    }


    /** Vídeo aberto antes desta versão não tem a lista de formatos: busca de novo para montar o seletor. */
    fun loadFormats() {
        val (v, _, _) = last ?: return
        if (loadingFormats) return
        loadingFormats = true
        scope.launch {
            try {
                val got = Streams.get(App.app, v.id, Streams.HEIGHT, fresh = true)
                // Só usa se você ainda estiver no mesmo vídeo.
                if (last?.first?.id == v.id) stream = got
            }
            catch (_: Throwable) {} finally { loadingFormats = false }
        }
    }

    fun retry() {
        val pos = player()?.currentPosition?.takeIf { it > 0 }
        val l = last
        if (l != null) { open(l.first, l.second, l.third, fresh = true, startAt = pos); return }
        // Arquivo baixado: tenta o mesmo arquivo de novo, do mesmo ponto.
        file?.let { playFile(it, pos ?: fileStart) }
    }

    /** Pula o vídeo que deu erro e segue a fila. */
    fun skip() { error = null; if (!next()) stage = null }

    /** O arquivo baixado sumiu do aparelho: baixa de novo na mesma qualidade. */
    var fileGone by mutableStateOf<Download?>(null)
    private var file: Download? = null
    private var fileStart = 0L
    private var fileRetried = false
    fun redownload(ctx: android.content.Context) {
        val d = fileGone ?: return
        fileGone = null; error = null
        App.app.scope.launch {
            App.app.db.downloads().delete(d.id)
            Downloads.start(ctx, Video(d.videoId, "", d.title, 0, null, 0), Youtube.Choice(d.label, d.format, d.audioOnly, ""))
        }
    }

    /** Fechar o player (o X do miniplayer): para tudo, inclusive a fila, as buscas e o modo sono. */
    fun close() {
        openGen++; job?.cancel(); watchdog?.cancel(); cancelNext("")
        last?.first?.id?.let { Streams.abort(it) }
        player()?.let { it.stop(); it.clearMediaItems() }
        queueToken++; queue = emptyList(); queueIndex = -1; queueName = null
        last = null; file = null; fileGone = null; stream = null; pickId = null
        stage = null; error = null; title = null; parked = false; poster = null
        SleepTimer.cancel()
    }

    /**
     * Quando o vídeo não abre, tenta sozinho. Link guardado que o YouTube recusa (403 ou 410): primeiro um link novo, sem
     * anotar falha, porque o problema é o link e não o jeito de tocar. Se um link novo também falhar, ou em outros erros:
     * sem o pedido em partes (como na 1.1), na qualidade de reserva e por fim com um link novo. Só depois mostra o erro.
     */
    fun onPlayerError(e: androidx.media3.common.PlaybackException) {
        val c = player()
        val mid = c?.currentMediaItem?.mediaId
        if (mid != null && mid.startsWith("file:")) { onFileError(e, c); return }
        val l = last
        val s = stream
        if (l == null || c == null || mid != l.first.id) { stage = null; error = describe(e); return }
        val startPos = c.currentPosition.takeIf { it > 0 } ?: l.first.positionMs
        val id = l.first.id
        // Sem internet não adianta mudar o jeito de tocar: só um link novo quando ela voltar.
        val net = e.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            e.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        if (s?.hls != null) { onLiveError(e, c, net); return }
        // O pedido em partes só pode causar erro de rede, do servidor ou de leitura do arquivo, nunca do decodificador ou da saída de som.
        val source = e.errorCode >= androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED &&
            e.errorCode < androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        // Link que acabou de chegar e já foi recusado não está vencido: aí o problema é o jeito de tocar.
        val deadLink = Streams.deadLink(Streams.lastHttpCode) && System.currentTimeMillis() - linkAt > 60_000
        when {
            // Depois de um aviso de robô, o app não busca sozinho: mostra o aviso e espera o seu Tentar de novo.
            Streams.backgroundPaused() && deadLink -> { stage = null; error = friendlyError(Exception("not a bot")) }
            deadLink && !retried -> { retried = true; stage = "Buscando um link novo..."; open(l.first, l.second, l.third, fresh = true, startAt = startPos, keepQueue = true) }
            !net && source && Streams.chunkingFor(id) -> { Streams.chunkFailed(id); stage = "Tentando de outro jeito..."; s?.let { start(l.first, l.second, it, startPos) } ?: retry() }
            !net && mode == "pick" && s != null -> { badPick = pickId; pickId = null; mode = "hd"; stage = "Essa qualidade não abriu, voltando para a automática..."; start(l.first, l.second, s, startPos) }
            !net && mode == "fast" && s?.video != null -> { Streams.fastFailed(id); mode = "hd"; stage = "Tentando outra qualidade..."; start(l.first, l.second, s, startPos) }
            !retried && !Streams.backgroundPaused() -> { retried = true; stage = "Buscando um link novo..."; open(l.first, l.second, l.third, fresh = true, startAt = startPos, keepQueue = true) }
            net -> { stage = null; error = "Sem internet. Volto a tocar daqui quando a conexão voltar."; resumeOnNetwork() }
            else -> { stage = null; error = describe(e) }
        }
    }

    private fun offline(): Boolean {
        val cm = App.app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        return caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true
    }

    /** Caiu a internet (com a tela apagada também): quando ela voltar, continua do mesmo ponto, uma vez. */
    @Volatile private var netWait: android.net.ConnectivityManager.NetworkCallback? = null
    private var netTries = 0
    private fun resumeOnNetwork() {
        if (netWait != null || netTries >= 3) return
        netTries++
        val cm = App.app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val gen = openGen
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) || netWait !== this) return
                netWait = null
                runCatching { cm.unregisterNetworkCallback(this) }
                scope.launch {
                    kotlinx.coroutines.delay(1_500)
                    if (gen == openGen && error != null) retry()
                }
            }
        }
        netWait = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }.onFailure { netWait = null }
    }

    private fun onFileError(e: androidx.media3.common.PlaybackException, c: Player) {
        val d = file ?: run { stage = null; error = describe(e); return }
        val pos = c.currentPosition.takeIf { it > 0 } ?: fileStart
        val exists = runCatching { App.app.contentResolver.openFileDescriptor(Uri.parse(d.uri), "r")?.use { true } ?: false }.getOrDefault(false)
        when {
            !exists -> { stage = null; fileGone = d; error = "O arquivo baixado não está mais no aparelho. Você pode baixar de novo." }
            !fileRetried -> { fileRetried = true; playFile(d, pos, again = true) }
            else -> { stage = null; error = "Não deu para tocar o arquivo baixado. Toque em Tentar de novo ou baixe de novo."; fileGone = d }
        }
    }

    private fun describe(e: androidx.media3.common.PlaybackException): String {
        val code = Streams.lastHttpCode
        return if (e.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
            "O YouTube recusou o vídeo" + (if (code > 0) " (erro HTTP $code)" else "") + "."
        else "Não deu para tocar (" + e.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' ') + ")."
    }

    fun playFile(d: Download, startMs: Long = 0, again: Boolean = false) {
        val c = player() ?: return
        openGen++; watchdog?.cancel(); cancelNext("")
        file = d; fileStart = startMs; fileGone = null; parked = false
        limitVideo(c, null)
        if (!again) fileRetried = false
        audioOnly = d.audioOnly
        val item = MediaItem.Builder().setMediaId("file:${d.id}")
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(d.uri)).build())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(d.title).build()).build()
        job?.cancel(); stage = null; error = null; poster = null; last = null; stream = null; queueToken++; queue = emptyList(); queueIndex = -1; queueName = null
        c.setMediaItem(item, startMs); c.prepare(); c.play()
        title = d.title
    }
}

/** Pedido de navegação vindo de uma notificação. */
object NavRequest {
    var video by mutableStateOf<String?>(null); var tab by mutableStateOf<String?>(null)
    /** Texto que chegou pelo Compartilhar de outro app. */
    var shared by mutableStateOf<String?>(null)
}

class MainActivity : ComponentActivity() {
    private fun readIntent(i: android.content.Intent?) {
        if (i?.action == android.content.Intent.ACTION_SEND) { NavRequest.shared = i.getStringExtra(android.content.Intent.EXTRA_TEXT) ?: ""; return }
        // Só telas e vídeos que existem: um pedido estranho de outro app não derruba este.
        i?.getStringExtra("video")?.takeIf { Regex("[\\w-]{11}").matches(it) }?.let { NavRequest.video = it }
        i?.getStringExtra("tab")?.takeIf { t -> t == "player" || t == "config" || tabs.any { it.route == t } }?.let { NavRequest.tab = it }
    }
    override fun onNewIntent(intent: android.content.Intent) { super.onNewIntent(intent); readIntent(intent) }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(p: Boolean) { PlayerHolder.isPlaying = p; if (p) PlayerHolder.onStartedPlaying() }
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY && PlayerHolder.stage != null) PlayerHolder.stage = null
            if (state == Player.STATE_BUFFERING && PlayerHolder.stage == null && PlayerHolder.error == null) PlayerHolder.stage = "Carregando..."
            if (state == Player.STATE_READY) PlayerHolder.onStartedPlaying()
        }
        override fun onMediaMetadataChanged(m: MediaMetadata) { m.title?.let { PlayerHolder.title = it.toString() } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Deixa os arquivos do yt-dlp (a reserva) e o cache de links prontos, sem abrir o Python nem buscar nada.
        App.app.scope.launch { runCatching { App.app.ensureYtDlp() } }
        App.app.scope.launch { runCatching { Streams.dropOldFlags(); Streams.tidy(App.app) } }
        // Aparência guardada numa cópia rápida, lida sem travar a abertura (antes esperava o banco de preferências).
        val ui = getSharedPreferences("ui", MODE_PRIVATE)
        val savedTheme = ui.getString("theme", null) ?: "system"
        val nightNow = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        Hud.dark = when (savedTheme) { "dark" -> true; "light" -> false; else -> nightNow }
        applyBars(Hud.dark)
        // Só na primeira abertura: a tela recriada (tema, idioma) não abre de novo o mesmo vídeo.
        if (savedInstanceState == null) readIntent(intent)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        setContent {
            val pref by App.app.prefs.flow.map { it.theme }.collectAsStateWithLifecycle(initialValue = savedTheme)
            LaunchedEffect(pref) { if (ui.getString("theme", null) != pref) ui.edit().putString("theme", pref).apply() }
            val dark = isDark(pref)
            LaunchedEffect(dark) { applyBars(dark) }
            HudTheme(dark) { Root() }
        }
    }

    /** Ícones da barra de status e de navegação claros no escuro e escuros no claro. */
    private fun applyBars(dark: Boolean) {
        val t = android.graphics.Color.TRANSPARENT
        enableEdgeToEdge(
            statusBarStyle = if (dark) androidx.activity.SystemBarStyle.dark(t) else androidx.activity.SystemBarStyle.light(t, t),
            navigationBarStyle = if (dark) androidx.activity.SystemBarStyle.dark(t) else androidx.activity.SystemBarStyle.light(t, t),
        )
    }

    @OptIn(UnstableApi::class)
    override fun onStart() {
        super.onStart()
        // Só quando os vídeos vão direto pelo yt-dlp: deixa o Python carregado, para o toque não esperar ele iniciar.
        App.app.scope.launch { runCatching { if (Streams.ytDlpFirst()) YtServer.warm() else NpExtract.warm() } }
        BgVideo.onUiVisible(true)
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val f = MediaController.Builder(this, token).buildAsync()
        f.addListener({
            runCatching { f.get() }.getOrNull()?.let { c ->
                c.addListener(listener)
                PlayerHolder.controller = c
                PlayerHolder.isPlaying = c.isPlaying
                if (!PlayerHolder.parked) PlayerHolder.title = c.mediaMetadata.title?.toString()
                // A fila andou com o app fechado: o aviso de "Carregando" ficou para trás, porque ninguém ouviu o vídeo começar.
                if (c.playbackState == Player.STATE_READY || c.playbackState == Player.STATE_ENDED) PlayerHolder.onStartedPlaying(seen = false)
                PlayerHolder.restoreSaved()
            }
        }, MoreExecutors.directExecutor())
    }

    override fun onStop() {
        // Tela apagada ou app em segundo plano: o vídeo segue só com o som (a imagem volta ao reabrir).
        if (!isChangingConfigurations) BgVideo.onUiVisible(false)
        PlayerHolder.controller?.let { it.removeListener(listener); it.release() }
        PlayerHolder.controller = null
        super.onStop()
    }

    /** [tall]: vídeo em pé (Shorts) enche a tela com o celular em pé. */
    fun setFullscreen(on: Boolean, tall: Boolean = false) {
        requestedOrientation = when {
            !on -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            tall -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        val wc = WindowCompat.getInsetsController(window, window.decorView)
        wc.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (on) wc.hide(WindowInsetsCompat.Type.systemBars()) else wc.show(WindowInsetsCompat.Type.systemBars())
    }
}

private data class Tab(val route: String, val label: String, val icon: Int)
private val tabs = listOf(
    Tab("canais", "Canais", R.drawable.ic_channels),
    Tab("novidades", "Novidades", R.drawable.ic_news),
    Tab("busca", "Busca", R.drawable.ic_search),
    Tab("biblioteca", "Biblioteca", R.drawable.ic_library),
    Tab("resumo", "Resumo", R.drawable.ic_summary),
)

@Composable
fun Root() {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val showBar = tabs.any { it.route == route }
    LaunchedEffect(NavRequest.video, NavRequest.tab) {
        NavRequest.tab?.let { nav.navigate(it) { launchSingleTop = true }; NavRequest.tab = null }
        NavRequest.video?.let { nav.navigate("video/$it"); NavRequest.video = null }
    }
    val sc = rememberCoroutineScope()
    LaunchedEffect(NavRequest.shared) {
        val text = NavRequest.shared ?: return@LaunchedEffect
        NavRequest.shared = null
        sc.launch { openShared(nav, text) } // fora do efeito, que recomeça quando o pedido é zerado
    }
    Scaffold(
        containerColor = Hud.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBar) Column {
                MiniPlayer(nav)
                BottomBar(route) { r -> nav.navigate(r) { popUpTo("canais") { saveState = true }; launchSingleTop = true; restoreState = true } }
            } else if (route != "player" && PlayerHolder.title != null) Column(Modifier.background(Hud.bar).navigationBarsPadding()) { MiniPlayer(nav) }
        },
    ) { pad ->
        // O padrão da biblioteca é 0,7 s entre uma tela e outra: o app parecia lento a cada toque.
        NavHost(nav, "canais", Modifier.padding(if (route == "player") PaddingValues(0.dp) else pad),
            enterTransition = { fadeIn(tween(150)) }, exitTransition = { fadeOut(tween(100)) }) {
            composable("novidades") { NovidadesScreen(nav) }
            composable("canais") { CanaisScreen(nav) }
            composable("busca") { SearchScreen(nav) }
            composable("biblioteca") { BibliotecaScreen(nav) }
            composable("channel/{id}") { ChannelScreen(nav, it.arguments?.getString("id") ?: "") }
            composable("ytlist/{id}?t={t}") { RemotePlaylistScreen(nav, it.arguments?.getString("id") ?: "", it.arguments?.getString("t") ?: "Playlist") }
            composable("playlist/{id}") { MyPlaylistScreen(nav, it.arguments?.getString("id")?.toLongOrNull() ?: 0) }
            composable("resumo") { ResumoScreen() }
            composable("config") { ConfigScreen(nav) }
            composable("video/{id}?pl={pl}", arguments = listOf(androidx.navigation.navArgument("pl") { type = androidx.navigation.NavType.StringType; nullable = true; defaultValue = null })) { VideoScreen(nav, it.arguments?.getString("id") ?: "", it.arguments?.getString("pl") == "1") }
            composable("player") { PlayerScreen(nav) }
        }
    }
}

/** Abre no app o que veio pelo Compartilhar. */
private suspend fun openShared(nav: NavHostController, text: String) {
    fun toast(m: String) = android.widget.Toast.makeText(App.app, m, android.widget.Toast.LENGTH_LONG).show()
    when (val l = SharedLink.parse(text)) {
        is SharedLink.OfVideo -> {
            // Vídeo que o app ainda não conhece: título, duração e canal chegam com a busca da própria tela do vídeo.
            App.app.db.videos().insertNew(listOf(Video(l.id, "", "Vídeo do YouTube", 0, "https://i.ytimg.com/vi/${l.id}/mqdefault.jpg", VType.VIDEO, external = true)))
            nav.navigate("video/${l.id}")
        }
        is SharedLink.OfPlaylist -> nav.navigate("ytlist/${l.id}?t=Playlist")
        is SharedLink.OfChannel -> {
            toast("Abrindo o canal...")
            runCatching { Youtube.resolveChannel(l.url) }.onSuccess { nav.navigate("channel/${it.id}") }.onFailure { toast("Não achei esse canal. Confira a internet e tente de novo.") }
        }
        null -> toast("Não achei um link do YouTube nesse texto.")
    }
}

@Composable
private fun BottomBar(route: String?, go: (String) -> Unit) {
    Column(Modifier.background(Hud.frame)) {
        Box(Modifier.fillMaxWidth().height(3.dp).background(Hud.frameInner))
        // Cinco áreas iguais que dividem a largura: não aperta nem corta em tela estreita.
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(vertical = 6.dp, horizontal = 4.dp)) {
            tabs.forEach { t ->
                val on = t.route == route
                Column(Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                    .selectable(selected = on, role = androidx.compose.ui.semantics.Role.Tab) { go(t.route) }
                    .padding(horizontal = 2.dp, vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.fillMaxWidth().widthIn(max = 60.dp).height(36.dp).clip(RoundedCornerShape(8.dp)).background(if (on) Hud.accentShade else Color.Transparent)
                            .padding(bottom = if (on) 3.dp else 0.dp).clip(RoundedCornerShape(8.dp)).background(if (on) Hud.accent else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) { PixelIcon(t.icon, 30.dp) }
                    Text(t.label, style = MaterialTheme.typography.labelMedium, color = if (on) Color.White else Hud.onFrameMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun MiniPlayer(nav: NavHostController) {
    val c = PlayerHolder.controller ?: return
    val title = PlayerHolder.title ?: return
    val parked = PlayerHolder.parked
    if (c.mediaItemCount == 0 && !parked) return
    Row(
        Modifier.fillMaxWidth().background(Hud.bar).clickable { PlayerHolder.resumeSaved(); nav.navigate("player") }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PixelIcon(if (PlayerHolder.audioOnly) R.drawable.ic_audio else R.drawable.ic_video, 24.dp)
        Spacer(Modifier.width(10.dp))
        Text(if (parked) "Continuar: $title" else title, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        SleepChip()
        // Ícones de 48 dp no lugar de "Pausar" e "X": sobra mais espaço para o título.
        IconButton({ if (parked) PlayerHolder.resumeSaved() else if (c.isPlaying) c.pause() else c.play() }, Modifier.size(48.dp)) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(Hud.accent), contentAlignment = Alignment.Center) {
                if (PlayerHolder.isPlaying) Row(Modifier.semantics { contentDescription = "Pausar" }, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    repeat(2) { Box(Modifier.size(5.dp, 18.dp).background(OnGold)) }
                } else Icon(Icons.Default.PlayArrow, "Tocar", tint = OnGold)
            }
        }
        IconButton({ PlayerHolder.close() }, Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Fechar o player", tint = Color.White) }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(nav: NavHostController) {
    val act = androidx.activity.compose.LocalActivity.current as MainActivity
    var full by remember { mutableStateOf(false) }
    val land = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    DisposableEffect(Unit) { onDispose { act.setFullscreen(false); resetBrightness(act) } }
    val c = PlayerHolder.controller
    val settings by App.app.prefs.flow.collectAsStateWithLifecycle(initialValue = null)
    val gestOn = rememberUpdatedState(settings?.gestures ?: true)
    var hint by remember { mutableStateOf<String?>(null) }
    var panel by remember { mutableStateOf(false) }
    // Voltar sai primeiro da tela cheia (e fecha o painel de opções).
    androidx.activity.compose.BackHandler(enabled = full || panel) {
        if (panel) panel = false else { full = false; act.setFullscreen(false) }
    }
    Column(Modifier.fillMaxSize().background(Color.Black).then(if (full) Modifier else Modifier.statusBarsPadding())) {
        if (!full) Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            BlockButton("Voltar", { nav.popBackStack() }, variant = Btn.Ghost, small = true)
            Spacer(Modifier.width(10.dp))
            Text(PlayerHolder.title ?: "", color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        }
        Box(Modifier.fillMaxWidth().then(if (full || land) Modifier.fillMaxHeight() else Modifier.aspectRatio(16f / 9f)), contentAlignment = Alignment.Center) {
            if (c != null) AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = c
                        setShowNextButton(false); setShowPreviousButton(false)
                        setFullscreenButtonClickListener { on ->
                            full = on
                            act.setFullscreen(on, tall = PlayerHolder.controller?.videoSize?.let { it.height > it.width } == true)
                        }
                        attachGestures(this, act, { gestOn.value }) { hint = it }
                    }
                },
                update = {
                    it.player = c
                    // Quem sai da tela cheia pelo Voltar não passa pelo botão: sem isto, ele pedia dois toques para entrar de novo.
                    it.setFullscreenButtonState(full)
                    // Tela acesa enquanto a imagem toca; pausado ou só com som, ela apaga normalmente.
                    it.keepScreenOn = PlayerHolder.isPlaying && !PlayerHolder.audioOnly
                },
                // Sem isto, cada abertura do player deixava uma tela antiga presa a ele.
                onRelease = { it.player = null },
                modifier = Modifier.fillMaxSize(),
            ) else CircularProgressIndicator(color = Hud.accent)
            PlayerHolder.poster?.let { AsyncImage(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = 0.6f) }
            // Deitado ou em tela cheia: fila, qualidade e modo sono num painel por cima do vídeo.
            if (full || land) {
                if (!panel) Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                    BlockButton("Opções", { panel = true }, variant = Btn.Ghost, small = true)
                } else Column(Modifier.align(Alignment.CenterEnd).fillMaxHeight().widthIn(max = 380.dp).fillMaxWidth(0.55f)
                    .background(Color(0xE6000000)).verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(vertical = 8.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Opções", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        IconButton({ panel = false }, Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Fechar as opções", tint = Color.White) }
                    }
                    if (PlayerHolder.queue.isNotEmpty()) Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BlockButton("Anterior", { PlayerHolder.previous() }, Modifier.weight(1f), Btn.Ghost, small = true, enabled = PlayerHolder.queueIndex > 0)
                        BlockButton("Próximo", { PlayerHolder.next() }, Modifier.weight(1f), Btn.Ghost, small = true, enabled = PlayerHolder.hasNext())
                    }
                    if (PlayerHolder.queue.isNotEmpty()) QueueRow()
                    if (PlayerHolder.stream != null && PlayerHolder.error == null) QualityRow()
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Modo sono", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        SleepChip(big = true)
                    }
                }
            }
            hint?.let { h ->
                Text(h, color = Color.White, style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xB3000000)).padding(horizontal = 16.dp, vertical = 10.dp))
            }
            // Pular para um ponto já guardado leva milésimos: o aviso só aparece se demorar, em vez de piscar a cada toque.
            val busy = PlayerHolder.stage != null
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(busy) { if (busy && PlayerHolder.poster == null) kotlinx.coroutines.delay(400); slow = busy }
            PlayerHolder.stage?.takeIf { slow }?.let { st ->
                Column(Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xCC000000)).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Hud.accent)
                    Spacer(Modifier.height(10.dp))
                    Text(st, color = Color.White, style = MaterialTheme.typography.titleSmall)
                }
            }
            PlayerHolder.error?.let { err ->
                Column(Modifier.padding(16.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xE6000000)).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(err, color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(10.dp))
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (PlayerHolder.fileGone != null) BlockButton("Baixar de novo", { PlayerHolder.redownload(ctx) }, variant = Btn.Gold, small = true)
                        BlockButton("Tentar de novo", { PlayerHolder.retry() }, variant = if (PlayerHolder.fileGone != null) Btn.Ghost else Btn.Gold, small = true)
                        if (PlayerHolder.hasNext()) BlockButton("Pular", { PlayerHolder.skip() }, variant = Btn.Ghost, small = true)
                    }
                }
            }
        }
        if (!full && !land) Column(Modifier.weight(1f).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
        if (!full && !land && PlayerHolder.queue.isNotEmpty()) QueueRow()
        if (!full && !land && PlayerHolder.stream != null && PlayerHolder.error == null) QualityRow()
        if (!full && !land) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Modo sono", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                SleepChip(big = true)
            }
            val steady = settings?.steadyVolume ?: true
            val sc = rememberCoroutineScope()
            Row(Modifier.fillMaxWidth().clickable { sc.launch { App.app.prefs.setSteady(!steady) } }.padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Volume estável", color = Color.White, style = MaterialTheme.typography.titleMedium)
                    val fxNow by AudioFx.status.collectAsStateWithLifecycle()
                    Text(fxNow.line()?.takeIf { steady || settings?.voiceBoost == true }
                        ?: if (steady) "Ligado: segura os estouros de som alto"
                        else if (settings?.voiceBoost == true) "Desligado. O realce de voz continua ligado"
                        else "Desligado: som do jeito que o vídeo veio",
                        color = Hud.onFrameMuted, style = MaterialTheme.typography.bodySmall)
                }
                Switch(steady, { v -> sc.launch { App.app.prefs.setSteady(v) } },
                    colors = SwitchDefaults.colors(checkedTrackColor = Hud.accent, checkedThumbColor = OnGold))
            }
            val st = settings
            // Modo noite só vale com o Volume estável ligado; ligar o modo noite liga os dois.
            val nightOn = st != null && st.nightMode && steady
            val setNight: (Boolean) -> Unit = { v -> sc.launch { if (v) { App.app.prefs.setNight(true); App.app.prefs.setSteady(true) } else App.app.prefs.setNight(false) } }
            if (st != null) Row(Modifier.fillMaxWidth().clickable { setNight(!nightOn) }.padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Modo noite", color = Color.White, style = MaterialTheme.typography.titleMedium)
                    Text(if (nightOn) "Ligado: som baixo e por igual, sem graves fortes"
                        else if (st.nightMode) "Pausado com o Volume estável desligado" else "Desligado",
                        color = Hud.onFrameMuted, style = MaterialTheme.typography.bodySmall)
                }
                Switch(nightOn, setNight,
                    colors = SwitchDefaults.colors(checkedTrackColor = Hud.accent, checkedThumbColor = OnGold))
            }
            if (steady && st != null) {
                var more by remember { mutableStateOf(false) }
                Text(if (more) "Esconder ajustes do volume" else "Ajustar força e reforço do volume",
                    color = Hud.accent, style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.clickable { more = !more }.padding(horizontal = 16.dp, vertical = 8.dp))
                if (more) Box(Modifier.padding(horizontal = 16.dp)) { SteadyOptions(st, Hud.onFrameMuted, Color.White) }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "O som continua com a tela apagada ou com outro app aberto. Com o modo sono ligado, o volume vai baixando devagar no último minuto e o player pausa.",
                color = Hud.onFrameMuted, modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
            )
        }
        }
    }
}

/** Botão do modo sono: mostra o tempo que falta e abre as opções. */
@Composable
fun SleepChip(big: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(SleepTimer.endAt) { while (SleepTimer.endAt != null) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1000) } }
    val left = SleepTimer.remainingText(now)
    BlockButton(left?.let { "Zz $it" } ?: if (big) "Ligar timer" else "Zz", { open = true }, variant = if (left != null) Btn.Gold else Btn.Ghost, small = true)
    if (open) AlertDialog(onDismissRequest = { open = false }, containerColor = Hud.surface,
        title = { Text("Modo sono", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (left != null) Text(if (SleepTimer.atEnd) "Pausa no fim do vídeo ($left)" else "Pausa em $left", style = MaterialTheme.typography.titleMedium, color = Hud.link)
                listOf(listOf(5, 10, 15), listOf(20, 30, 45), listOf(60, 90, 120)).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { m -> BlockButton(if (m < 60) "$m min" else "${m / 60} h${if (m % 60 > 0) " ${m % 60}" else ""}", { SleepTimer.set(m); open = false }, Modifier.weight(1f), Btn.Ghost, small = true) }
                    }
                }
                BlockButton(if (SleepTimer.atEnd) "✓ Pausar no fim do vídeo" else "Pausar no fim do vídeo", { SleepTimer.untilEnd(); open = false }, Modifier.fillMaxWidth(), Btn.Ghost, small = true)
                if (left != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BlockButton("+10 min", { SleepTimer.add(10); open = false }, Modifier.weight(1f), small = true)
                    BlockButton("Desligar", { SleepTimer.cancel(); open = false }, Modifier.weight(1f), Btn.Danger, small = true)
                }
            }
        },
        confirmButton = {}, dismissButton = { TextButton({ open = false }) { Text("Fechar") } })
}
