package com.fotos.ytfav

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.PowerManager
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Endereços de stream resolvidos pelo yt-dlp, guardados até perto de expirarem.
 * Uma só chamada do yt-dlp traz três opções: vídeo HD, áudio e um formato único que abre rápido.
 */
object Streams {
    data class Stream(
        val videoId: String, val title: String, val duration: Int, val thumb: String?,
        val headers: Map<String, String>,
        val video: String?, val audio: String?, val fast: String?, val fastHeight: Int, val height: Int,
        val expireAt: Long,
        // Cabeçalhos que o yt-dlp devolveu para cada formato (o YouTube recusa o link sem eles).
        val vh: Map<String, String> = emptyMap(), val ah: Map<String, String> = emptyMap(), val fh: Map<String, String> = emptyMap(),
        /** Todos os formatos separados (vídeo sem som e só áudio), para o seletor de qualidade. */
        val fmts: List<Fmt> = emptyList(),
        /** Live em andamento: endereço da lista HLS. Os outros links ficam vazios. */
        val hls: String? = null,
    ) {
        fun valid(now: Long = System.currentTimeMillis()) = now < expireAt
    }

    /** Live: vale por pouco tempo, porque quando ela acaba o vídeo passa a ter links normais. */
    fun liveStream(id: String, title: String, thumb: String?, height: Int, hls: String, headers: Map<String, String>) =
        Stream(id, title, 0, thumb, headers, null, null, null, 0, height, System.currentTimeMillis() + 25 * 60_000L, hls = hls)

    /** Um formato do YouTube: res é o lado menor (1080 num vídeo deitado ou em pé). */
    data class Fmt(
        val id: String, val audio: Boolean, val res: Int, val fps: Int, val codec: String,
        val kbps: Int, val size: Long, val url: String, val headers: Map<String, String>,
    )

    private fun fmtJson(f: Fmt) = JSONObject().put("i", f.id).put("au", f.audio).put("r", f.res).put("fp", f.fps).put("c", f.codec)
        .put("k", f.kbps).put("s", f.size).put("u", f.url).put("h", JSONObject(f.headers))
    private fun fmtFrom(j: JSONObject) = Fmt(j.getString("i"), j.getBoolean("au"), j.optInt("r"), j.optInt("fp"), j.optString("c"),
        j.optInt("k"), j.optLong("s"), j.getString("u"),
        j.optJSONObject("h")?.let { h -> h.keys().asSequence().associateWith { h.getString(it) } } ?: emptyMap())

    /** Opções de vídeo: uma por resolução e fps, preferindo H.264 (mais leve no celular) e depois VP9. */
    fun videoOptions(s: Stream): List<Fmt> = s.fmts.filter { !it.audio }
        .groupBy { it.res to it.fps }
        .mapNotNull { (_, l) -> l.filter { it.codec == "H.264" }.maxByOrNull { it.kbps } ?: l.filter { it.codec == "VP9" }.maxByOrNull { it.kbps } }
        .sortedWith(compareByDescending<Fmt> { it.res }.thenByDescending { it.fps })

    fun audioOptions(s: Stream): List<Fmt> = s.fmts.filter { it.audio }
        .distinctBy { it.codec to (it.kbps + 8) / 16 }
        .sortedByDescending { it.kbps }

    /** Melhor áudio para juntar com um vídeo escolhido (AAC primeiro, que combina com MP4). */
    fun bestAudio(s: Stream): Fmt? = s.fmts.filter { it.audio && it.codec == "AAC" }.maxByOrNull { it.kbps }
        ?: s.fmts.filter { it.audio }.maxByOrNull { it.kbps }

    /** Resolução máxima da reserva do modo automático: 720p no Wi-Fi, 480p nos dados móveis. */
    fun autoMax(wifi: Boolean = onWifi()) = if (wifi) 720 else 480

    /**
     * Vídeo da reserva do modo automático (quando o arquivo único não existe ou não abriu): o melhor até [autoMax],
     * ou o menor que houver acima disso. Vem de [videoOptions], então é H.264 ou VP9, nunca AV1, que muitos
     * celulares só decodificam pelo processador. [except] é o formato que acabou de falhar.
     */
    fun autoVideo(s: Stream, except: String? = null, wifi: Boolean = onWifi()): Fmt? {
        val l = videoOptions(s).filter { it.id != except }
        return l.firstOrNull { it.res <= autoMax(wifi) } ?: l.lastOrNull()
    }

    /** Tamanho aproximado do vídeo inteiro nesse formato. */
    fun sizeBytes(f: Fmt, duration: Int): Long = if (f.size > 0) f.size else f.kbps.toLong() * 1000 / 8 * duration.coerceAtLeast(0)

    fun sizeText(b: Long): String = when {
        b <= 0 -> ""
        b >= 1_000_000_000 -> String.format(java.util.Locale("pt", "BR"), "%.1f GB", b / 1e9)
        b >= 1_000_000 -> "${b / 1_000_000} MB"
        else -> "${(b / 1000).coerceAtLeast(1)} KB"
    }

    fun label(f: Fmt): String = if (f.audio) "${f.codec} ${f.kbps} kbps" else "${f.res}p" + (if (f.fps > 30) "${f.fps}" else "")

    /** Altura máxima pedida ao yt-dlp. A qualidade que toca é escolhida depois, pela rede ([autoVideo] ou a do seletor). */
    const val HEIGHT = 1080

    private val cache = ConcurrentHashMap<String, Stream>()
    private val searches = SharedSearch<Stream>()
    /** Links guardados no celular. A trava deste objeto vale para o arquivo e a memória juntos. */
    private val files by lazy { LinkFiles(File(App.app.noBackupFilesDir, "links")) }

    private fun toJson(s: Stream) = JSONObject().put("t", s.title).put("d", s.duration).put("th", s.thumb ?: "")
        .put("h", JSONObject(s.headers)).put("v", s.video ?: "").put("a", s.audio ?: "").put("f", s.fast ?: "")
        .put("fh", s.fastHeight).put("hh", s.height).put("e", s.expireAt)
        .put("vh", JSONObject(s.vh)).put("ah", JSONObject(s.ah)).put("fhh", JSONObject(s.fh))
        .put("fm", org.json.JSONArray().apply { s.fmts.forEach { put(fmtJson(it)) } })

    private fun fromJson(id: String, j: JSONObject): Stream {
        fun m(k: String) = j.optJSONObject(k)?.let { h -> h.keys().asSequence().associateWith { h.getString(it) } } ?: emptyMap()
        return Stream(id, j.optString("t"), j.optInt("d"), j.optString("th").ifBlank { null }, m("h"),
            j.optString("v").ifBlank { null }, j.optString("a").ifBlank { null }, j.optString("f").ifBlank { null },
            j.optInt("fh"), j.optInt("hh"), j.getLong("e"), m("vh"), m("ah"), m("fhh"),
            j.optJSONArray("fm")?.let { a -> (0 until a.length()).mapNotNull { runCatching { fmtFrom(a.getJSONObject(it)) }.getOrNull() } } ?: emptyList())
    }

    /** Traz para a memória o link guardado deste vídeo, se houver. Lê só o arquivo dele, fora da tela. */
    private suspend fun load(id: String) {
        if (cache.containsKey(id)) return
        withContext(Dispatchers.IO) {
            // Com a mesma trava do [invalidate]: um link recusado não volta do arquivo.
            synchronized(files) {
                val text = files.read(id)
                val s = text?.let { runCatching { fromJson(id, JSONObject(it)) }.getOrNull() }
                if (s != null && s.valid()) cache.putIfAbsent(id, s) else if (text != null) files.delete(id)
            }
        }
    }

    /** Grava em segundo plano o link que acabou de chegar. A live fica de fora: o link dela dura pouco. */
    private fun saveLater(id: String) {
        App.app.scope.launch(Dispatchers.IO) {
            synchronized(files) { cache[id]?.takeIf { it.hls == null && it.valid() }?.let { files.write(id, toJson(it).toString(), it.expireAt) } }
        }
    }

    /** Ao abrir o app: tira os links vencidos e o arquivo único das versões até a 1.42. */
    fun tidy(ctx: Context) {
        File(ctx.filesDir, "streams.json").delete(); File(ctx.filesDir, "streams2.json").delete()
        files.prune()
    }

    suspend fun cached(ctx: Context, id: String, height: Int): Stream? {
        load(id)
        // Margem de 20 min para não começar a tocar um link prestes a expirar.
        return cache[id]?.takeIf { it.valid(System.currentTimeMillis() + 20 * 60_000) && it.height == height }
    }

    fun invalidate(id: String) {
        synchronized(files) { cache.remove(id); files.delete(id) }
    }

    /** Lista de formatos guardada deste vídeo, mesmo com o link já vencido (os formatos não mudam). */
    suspend fun formatsOf(ctx: Context, id: String): Stream? { load(id); return cache[id] }

    /** Quando vence o link guardado deste vídeo (null se não houver). */
    fun expireAt(id: String): Long? = cache[id]?.expireAt
    /** O vídeo está tocando como live (lista HLS): o próprio player renova a lista, não há link a trocar. */
    fun isLive(id: String): Boolean = cache[id]?.hls != null
    /** Buscas de link desde que o app abriu (para o diagnóstico de bateria nas Configurações). */
    val fetches = java.util.concurrent.atomic.AtomicInteger(0)

    /** Na memória: tira os links vencidos e guarda no máximo 40, mantendo o vídeo atual. */
    private fun trimMemory(keep: String) {
        cache.entries.removeIf { !it.value.valid() && it.key != keep }
        if (cache.size <= 40) return
        cache.entries.filter { it.key != keep }.sortedBy { it.value.expireAt }.take(cache.size - 40).forEach { cache.remove(it.key) }
    }

    /** O que já falhou neste celular fica desligado, para não repetir o erro em todo vídeo. */
    private fun flags() = App.app.getSharedPreferences("player", Context.MODE_PRIVATE)
    /*
     * Uma falha muda o jeito de tocar só daquele vídeo. Só vira regra do aparelho quando se repete
     * em 3 vídeos diferentes em 24 h, e essa regra vale 3 dias; depois o app tenta de novo o jeito rápido.
     */
    private val noChunk = java.util.Collections.synchronizedSet(HashSet<String>())
    private val noFast = java.util.Collections.synchronizedSet(HashSet<String>())
    private const val RULE_MS = 3 * 24 * 3600_000L
    private const val WINDOW_MS = 24 * 3600_000L
    private fun ruleOn(key: String) = System.currentTimeMillis() - flags().getLong("${key}At", 0) < RULE_MS
    private fun strike(key: String, id: String) {
        val now = System.currentTimeMillis()
        val p = flags()
        val list = (p.getString("${key}Hits", "") ?: "").split(';').mapNotNull { e ->
            val (t, v) = e.split('|').takeIf { it.size == 2 } ?: return@mapNotNull null
            (t.toLongOrNull() ?: return@mapNotNull null) to v
        }.filter { now - it.first < WINDOW_MS && it.second != id } + (now to id)
        val e = p.edit().putString("${key}Hits", list.takeLast(5).joinToString(";") { "${it.first}|${it.second}" })
        if (list.size >= 3) e.putLong("${key}At", now).putString("${key}Hits", "")
        e.apply()
    }
    /** Pedido em partes para este vídeo? */
    fun chunkingFor(id: String?) = !ruleOn("chunk") && (id == null || id !in noChunk)
    fun chunkFailed(id: String) { noChunk += id; strike("chunk", id) }
    /** Modo rápido (um arquivo só) para este vídeo? */
    fun fastFor(id: String?) = !ruleOn("fast") && (id == null || id !in noFast)
    fun fastFailed(id: String) { noFast += id; strike("fast", id) }
    /** Some com as regras antigas, que antes desta versão não tinham prazo. */
    fun dropOldFlags() { flags().edit().remove("chunking").remove("fastBroken").apply() }
    /** Qualidade lembrada: "auto" ou a resolução escolhida, separada para Wi-Fi e dados móveis. */
    fun onWifi(): Boolean {
        val cm = App.app.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        return !cm.isActiveNetworkMetered
    }
    fun savedQuality(wifi: Boolean = onWifi()): String = flags().getString(if (wifi) "qWifi" else "qMobile", "auto") ?: "auto"
    fun saveQuality(v: String, wifi: Boolean = onWifi()) { flags().edit().putString(if (wifi) "qWifi" else "qMobile", v).apply() }

    /** Último código HTTP recusado pelo YouTube (anotado pelo player). */
    @Volatile var lastHttpCode: Int = 0
    /** Código de link recusado ou vencido: o que resolve é um link novo, não outro jeito de tocar. */
    fun deadLink(code: Int) = code == 403 || code == 410

    /** Quanto o último link levou para chegar do yt-dlp (para comparar antes e depois das melhorias). */
    @Volatile var lastFetchMs: Long = 0

    /** Para uma busca, esteja ela num processo próprio ou no Python que fica aberto. */
    fun kill(pid: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
        YtServer.cancel(pid)
    }

    /** Para qualquer busca do yt-dlp deste vídeo (a do player, a da tela do vídeo, a antecipada e a da fila). */
    fun abort(id: String) {
        listOf("pl-", "vs-", "pf-", "nx-").forEach { pre -> kill(pre + id) }
    }

    /** Devolve do cache ou chama o yt-dlp; se já estiver buscando esse vídeo, espera a mesma busca. */
    suspend fun get(ctx: Context, id: String, height: Int, fresh: Boolean = false, pid: String? = null): Stream {
        if (!fresh) cached(ctx, id, height)?.let { return it }
        return searches.run(id) {
            fetches.incrementAndGet()
            try { search(ctx, id, height, fresh, pid) } catch (e: Throwable) {
                if (isMembersOnly(e)) runCatching { App.app.db.videos().setMembersOnly(id, true) }
                throw e
            }
        }
    }

    /** A busca de verdade: extrator do NewPipe primeiro, yt-dlp de reserva. */
    private suspend fun search(ctx: Context, id: String, height: Int, fresh: Boolean, pid: String?): Stream {
        val t0 = System.currentTimeMillis()
        // 1) Extrator do NewPipe (sem Python, bem mais rápido). Se o link dele foi recusado pelo YouTube,
        //    este vídeo vai direto para o yt-dlp.
        val npDead = fresh && deadLink(lastHttpCode) && id in npIds
        if (npDead) npFailed(id)
        if (useNp(id)) {
            val st = try { NpExtract.fetch(id, height) } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                android.util.Log.w("Streams", "extrator do NewPipe falhou em $id, indo para o yt-dlp", e); null
            }
            if (st != null) {
                npIds += id; lastSource = "NewPipe"
                if (pid == null) lastFetchMs = System.currentTimeMillis() - t0
                cache[id] = st; trimMemory(id); saveLater(id)
                saveTitle(id, st.title)
                return st
            }
        }
        npIds -= id
        // 2) yt-dlp. O player levou 403 com o link: a atualização do yt-dlp vai para segundo plano, sem você esperar.
        if (fresh && lastHttpCode == 403 && !npDead) updateInBackground()
        val p = pid ?: "pl-$id"
        // O pedido do jeito que o próprio yt-dlp faz; se falhar, uma vez com outros clientes do YouTube.
        // Depois de um aviso de robô, os outros clientes vão primeiro por 30 min.
        // Primeiro o cliente que não precisa resolver o desafio em JavaScript do YouTube (bem mais rápido no
        // celular e com menos pedidos); se ele não trouxer o vídeo, o jeito padrão do yt-dlp.
        val levels = if (altFirst()) listOf(Level.ALT, Level.MAIN) else listOf(Level.FAST, Level.MAIN)
        var s: Stream? = null
        for ((i, lv) in levels.withIndex()) {
            try { s = fetch(id, height, p, lv); break } catch (e: Exception) {
                if (e is YoutubeDL.CanceledException || isMembersOnly(e)) throw e
                // Aviso de robô: para aqui, sem a segunda tentativa, porque cada pedido a mais prolonga o bloqueio.
                if (isBotCheck(e)) { botCheckSeen(lv); updateInBackground(); throw e }
                if ((e.message ?: "").contains("403")) updateInBackground()
                if (i == levels.lastIndex) {
                    // Sem nenhum formato comum: pode ser uma live em andamento, que só tem a lista HLS.
                    val m = e.message ?: ""
                    if (!m.contains("format is not available") && !m.contains("No video formats")) throw e
                    s = try { fetch(id, height, p, Level.LIVE) } catch (x: YoutubeDL.CanceledException) { throw x } catch (_: Exception) { throw e }
                }
            }
        }
        val st = s!!
        lastSource = "yt-dlp"
        if (pid == null) lastFetchMs = System.currentTimeMillis() - t0
        cache[id] = st; trimMemory(id); saveLater(id)
        saveTitle(id, st.title)
        return st
    }

    /** Guarda o título na língua original (a lista do YouTube pode vir traduzida), sem o vídeo esperar pelo banco. */
    private fun saveTitle(id: String, title: String) {
        if (title.isNotBlank()) App.app.scope.launch { runCatching { App.app.db.videos().setTitle(id, title) } }
    }

    private enum class Level { FAST, MAIN, ALT, LIVE }

    /* ---- Extrator do NewPipe ---- */
    /** Vídeos cujo link atual veio do extrator do NewPipe. */
    private val npIds = java.util.Collections.synchronizedSet(HashSet<String>())
    private val noNp = java.util.Collections.synchronizedSet(HashSet<String>())
    /** Quem trouxe o último link: "NewPipe" ou "yt-dlp". */
    @Volatile var lastSource: String = ""
    /** O link do NewPipe foi recusado neste vídeo; se acontecer em 3 vídeos em 24 h, o yt-dlp vira o padrão por 3 dias. */
    private fun npFailed(id: String) { noNp += id; strike("np", id) }
    private suspend fun useNp(id: String) = App.app.prefs.get().source == "newpipe" && !ruleOn("np") && id !in noNp
    /** Este vídeo vai direto para o yt-dlp, sem passar pelo extrator do NewPipe? */
    suspend fun needsYtDlp(id: String) = !useNp(id)
    /** Os vídeos estão indo direto para o yt-dlp? Só aí vale deixar o Python aberto à espera. */
    suspend fun ytDlpFirst() = App.app.prefs.get().source != "newpipe" || ruleOn("np")
    /** O extrator do NewPipe está fora por ter falhado seguido? */
    fun npPaused() = ruleOn("np")

    /**
     * Rápido: só o cliente visionos, que o próprio yt-dlp usa sem JavaScript. Pula o player do YouTube em
     * JavaScript e o desafio que ele resolve com o QuickJS a cada vídeo novo, que é o passo mais lento no celular.
     * Ainda busca a página do vídeo (a identificação de visitante). Não serve para vídeos "para crianças":
     * esses caem no jeito principal.
     */
    private const val FAST_ARGS = "youtube:player_client=visionos;skip=hls,translated_subs"

    /**
     * Jeito principal: os clientes que o próprio yt-dlp escolhe, com a página do vídeo e as configurações
     * de cada cliente (a identificação de visitante que o YouTube confere). Só pula a lista HLS e as legendas
     * traduzidas, que o app não usa. Até a 1.29 o app pulava as configurações para ganhar tempo; com os
     * clientes de TV do yt-dlp atual isso deixava o pedido incompleto e o YouTube pedia para confirmar que
     * não é um robô.
     */
    private const val MAIN_ARGS = "youtube:skip=hls,translated_subs"
    /** Reserva: outros clientes do YouTube que não precisam de token, para quando o principal é barrado. */
    private const val ALT_ARGS = "youtube:player_client=tv,ios_producer;skip=hls,translated_subs"

    /**
     * O YouTube pediu "confirme que não é um robô": por 1 hora o app não faz nenhum pedido sozinho (busca
     * antecipada, próximo da fila, link novo, tela do vídeo). Só o seu toque busca, com um pedido só.
     * Fica guardado, então vale também se o app for fechado e aberto de novo.
     */
    private const val BOT_PAUSE_MS = 60 * 60_000L
    private var botUntil: Long
        get() = flags().getLong("botUntil", 0)
        set(v) { flags().edit().putLong("botUntil", v).apply() }
    @Volatile private var altUntil = 0L
    private fun botCheckSeen(lv: Level) {
        val now = System.currentTimeMillis()
        botUntil = now + BOT_PAUSE_MS
        // A reserva vai primeiro na próxima vez se o principal foi barrado.
        if (lv != Level.ALT) altUntil = now + BOT_PAUSE_MS
    }
    private fun altFirst() = System.currentTimeMillis() < altUntil
    fun backgroundPaused() = System.currentTimeMillis() < botUntil

    @Volatile private var updating = false
    /** Atualiza o yt-dlp sem segurar o vídeo que você abriu. */
    private fun updateInBackground() {
        if (updating) return
        updating = true
        App.app.scope.launch(Dispatchers.IO) {
            // Espera a nova tentativa do vídeo terminar antes de trocar os arquivos do yt-dlp.
            kotlinx.coroutines.delay(20_000)
            try { runCatching { App.app.updateYtDlpAfterError() } }
            finally { updating = false }
        }
    }

    private suspend fun fetch(id: String, height: Int, pid: String? = null, level: Level = Level.MAIN): Stream = withContext(Dispatchers.IO) {
        App.app.ensureYtDlp()
        val f = if (level == Level.LIVE) "b[protocol^=m3u8]" else "bv*[height<=$height][ext=mp4]+ba[ext=m4a]/bv*[height<=$height]+ba/b[height<=$height]/b"
        val ytReq = ytRequest(Youtube.watchUrl(id)).apply {
            addOption("-f", f); addOption("--no-playlist"); addOption("--dump-json")
            addOption("--extractor-args", when (level) { Level.FAST -> FAST_ARGS; Level.ALT -> ALT_ARGS; Level.MAIN -> MAIN_ARGS; Level.LIVE -> "youtube:skip=translated_subs" })
        }
        // Primeiro o Python que já está aberto; a busca antecipada e a da fila nunca passam na frente do toque.
        val background = pid != null && (pid.startsWith("pf-") || pid.startsWith("nx-"))
        val out = YtServer.run(ytReq, user = !background, tag = pid) ?: ytRun {
            // Com id de processo, a busca antecipada pode ser interrompida quando você toca num vídeo.
            try { YoutubeDL.getInstance().execute(ytReq, pid, null).out }
            catch (e: Exception) {
                // Um processo antigo com o mesmo id ficou registrado: encerra e tenta uma vez de novo.
                if (pid == null || !(e.message ?: "").contains("Process ID already exists")) throw e
                runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
                YoutubeDL.getInstance().execute(ytReq, pid, null).out
            }
        }
        val info = YoutubeDL.objectMapper.readValue(out, com.yausername.youtubedl_android.mapper.VideoInfo::class.java)
            ?: error("O yt-dlp não devolveu as informações do vídeo")
        if (level == Level.LIVE) return@withContext liveStream(id, info.title ?: "", info.thumbnail, height,
            info.url?.takeIf { it.contains("m3u8") } ?: error("não é uma live"), info.httpHeaders ?: emptyMap())
        val req = info.requestedFormats
        var video: String? = null; var audio: String? = null
        val base = info.httpHeaders ?: emptyMap()
        var vh = base; var ah = base
        if (!req.isNullOrEmpty() && req.size >= 2) {
            val v = req.firstOrNull { it.vcodec != null && it.vcodec != "none" } ?: req[0]
            val a = req.firstOrNull { it !== v } ?: req[1]
            video = v.url; audio = a.url
            vh = v.httpHeaders ?: base; ah = a.httpHeaders ?: base
        } else video = info.url
        val fmts = info.formats ?: emptyList()
        // Formato com vídeo e som juntos num arquivo só: abre bem mais rápido no celular.
        val progressive = fmts.filter {
            it.vcodec != null && it.vcodec != "none" && it.acodec != null && it.acodec != "none" &&
                it.ext == "mp4" && it.url?.startsWith("https") == true && it.url?.contains("m3u8") != true && it.height in 1..480
        }.maxByOrNull { it.height }
        val origAudio = originalAudioIds(fmts)
        if (audio == null) fmts.filter { (it.vcodec == null || it.vcodec == "none") && it.ext == "m4a" && it.url?.contains("m3u8") != true &&
                (origAudio == null || it.formatId in origAudio) }
            .maxByOrNull { it.abr }?.let { audio = it.url; ah = it.httpHeaders ?: base }
        val urls = listOfNotNull(video, audio, progressive?.url)
        val exp = urls.mapNotNull { Regex("[?&]expire=(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull() }.minOrNull()
            ?.let { it * 1000 } ?: (System.currentTimeMillis() + 4 * 3600_000L)
        if (info.duration > 0) runCatching { App.app.db.videos().setDuration(id, info.duration) }
        // Só o áudio original do vídeo: as dublagens automáticas do YouTube ficam de fora.
        val keepAudio = origAudio
        val all = fmts.mapNotNull { f ->
            val url = f.url ?: return@mapNotNull null
            if (!url.startsWith("https") || url.contains("m3u8") || f.manifestUrl != null) return@mapNotNull null
            val hasV = f.vcodec != null && f.vcodec != "none"
            val hasA = f.acodec != null && f.acodec != "none"
            val id0 = f.formatId ?: return@mapNotNull null
            if (id0.contains("drc")) return@mapNotNull null
            if (hasV && !hasA) {
                val vc = f.vcodec!!
                val codec = when { vc.startsWith("avc") -> "H.264"; vc.startsWith("vp09") || vc.startsWith("vp9") -> "VP9"; else -> return@mapNotNull null }
                val res = if (f.width > 0 && f.height > 0) minOf(f.width, f.height) else f.height
                if (res <= 0) return@mapNotNull null
                Fmt(id0, false, res, f.fps, codec, f.tbr, f.fileSize.takeIf { it > 0 } ?: f.fileSizeApproximate, url, f.httpHeaders ?: base)
            } else if (hasA && !hasV) {
                if (keepAudio != null && id0 !in keepAudio) return@mapNotNull null
                val ac = f.acodec!!
                val codec = when { ac.startsWith("mp4a") -> "AAC"; ac.startsWith("opus") -> "Opus"; else -> return@mapNotNull null }
                val kb = if (f.abr > 0) f.abr else f.tbr
                Fmt(id0, true, 0, 0, codec, kb, f.fileSize.takeIf { it > 0 } ?: f.fileSizeApproximate, url, f.httpHeaders ?: base)
            } else null
        }
        if (video == null && progressive == null) error("O YouTube não mandou o vídeo")
        val exp2 = all.mapNotNull { Regex("[?&]expire=(\\d+)").find(it.url)?.groupValues?.get(1)?.toLongOrNull()?.times(1000) }.minOrNull()
        Stream(id, info.title ?: "", info.duration, info.thumbnail, base,
            video, audio, progressive?.url, progressive?.height ?: 0, height, exp2?.let { minOf(it, exp) } ?: exp,
            vh, ah, progressive?.httpHeaders ?: base, all)
    }

    private val prefetchLock = Mutex()
    @Volatile private var prefetchStop = false
    @Volatile private var prefetchingId: String? = null
    @Volatile private var lastPrefetchAt = 0L

    /** Você tocou num vídeo: a busca antecipada para na hora, a não ser que já esteja buscando justo esse. */
    fun stopPrefetch(except: String?) {
        prefetchStop = true
        val cur = prefetchingId
        if (cur != null && cur != except) kill("pf-$cur")
    }

    /**
     * Busca com antecedência os vídeos que você provavelmente vai abrir (até 4: os da fila Depois e os
     * não vistos mais novos). No máximo uma rodada a cada 30 min; fora do app, só no Wi-Fi e carregando.
     */
    suspend fun prefetch(ctx: Context, background: Boolean = false) {
        val now = System.currentTimeMillis()
        if (now - lastPrefetchAt < 30 * 60_000L || backgroundPaused()) return
        if (!prefetchLock.tryLock()) return
        try {
            val app = ctx.applicationContext as App
            val st = app.prefs.get()
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            if ((st.wifiOnly || background) && cm.isActiveNetworkMetered) return
            val pm = ctx.getSystemService(PowerManager::class.java)
            if (pm.isPowerSaveMode) return
            if (background) {
                val bm = ctx.getSystemService(android.os.BatteryManager::class.java)
                if (!bm.isCharging) return
            }
            lastPrefetchAt = now
            prefetchStop = false
            val ids = (app.db.videos().later().first().take(2) + app.db.videos().feed(false, null).first().take(4))
                .map { it.v }.filter { it.type != VType.LIVE }.map { it.id }.distinct().take(4)
            for (id in ids) {
                if (prefetchStop) break
                if (cached(ctx, id, HEIGHT) != null) continue
                prefetchingId = id
                runCatching { get(ctx, id, HEIGHT, pid = "pf-$id") }
                prefetchingId = null
            }
        } finally { prefetchingId = null; prefetchLock.unlock() }
    }
}

/**
 * Pede o arquivo ao YouTube em pedaços de 10 MB, como o próprio yt-dlp faz:
 * pedidos sem limite costumam ser servidos devagar.
 */
@UnstableApi
class ChunkedDataSource(private val up: HttpDataSource) : DataSource {
    private val chunk = 10L * 1024 * 1024
    private lateinit var spec: DataSpec
    private var pos = 0L          // posição absoluta no arquivo
    private var end = C.LENGTH_UNSET.toLong()   // fim absoluto (exclusivo), se conhecido
    private var chunkEnd = 0L
    private var opened = false
    /** Começo do arquivo já na memória (ou chegando); null quando a leitura já é pela rede. */
    private var head: Head? = null
    /** Começo que o player acabou de largar para ir a outro ponto. */
    private var last: Head? = null

    override fun addTransferListener(l: TransferListener) = up.addTransferListener(l)

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec; pos = dataSpec.position
        end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) pos + dataSpec.length else C.LENGTH_UNSET.toLong()
        head = Heads.of(dataSpec.uri.toString())?.takeIf { it.covers(pos) }
        head?.let { h ->
            if (end == C.LENGTH_UNSET.toLong() && h.total > 0) end = h.total
            return if (end == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else end - pos
        }
        if (!openChunk()) return 0
        val total = totalFromHeaders()
        if (end == C.LENGTH_UNSET.toLong() && total > 0) end = total
        return if (end == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else end - dataSpec.position
    }

    private fun openChunk(): Boolean {
        var len = chunk
        if (end != C.LENGTH_UNSET.toLong()) len = minOf(len, end - pos)
        if (len <= 0) return false
        last?.settle(); last = null
        // Cada pedaço usa o link mais novo deste formato (o antigo pode ter vencido no meio do vídeo).
        val s = spec.subrange(pos - spec.position, len).let { it.withUri(Links.resolve(it.uri)) }
        val got = try { up.open(s) } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode == 416 && pos > spec.position) return false else throw e
        }
        opened = true
        if (got == 0L) { up.close(); opened = false; return false } // já estava no fim do arquivo
        chunkEnd = pos + (if (got != C.LENGTH_UNSET.toLong()) got else len)
        return true
    }

    private fun totalFromHeaders(): Long {
        val cr = up.responseHeaders.entries.firstOrNull { it.key.equals("Content-Range", true) }?.value?.firstOrNull() ?: return -1
        return cr.substringAfter('/').trim().toLongOrNull() ?: -1
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (end != C.LENGTH_UNSET.toLong() && pos >= end) return C.RESULT_END_OF_INPUT
        head?.let { h ->
            val n = h.read(pos, buffer, offset, length)
            if (n > 0) { pos += n; return n }
            // O que estava na memória acabou: o resto vem pela rede.
            head = null
            if (!openChunk()) return C.RESULT_END_OF_INPUT
        }
        if (!opened) return C.RESULT_END_OF_INPUT
        var n = up.read(buffer, offset, length)
        if (n == C.RESULT_END_OF_INPUT) {
            if (pos < chunkEnd) return C.RESULT_END_OF_INPUT // o servidor terminou antes: é o fim do arquivo
            up.close(); opened = false
            if (!openChunk()) return C.RESULT_END_OF_INPUT
            n = up.read(buffer, offset, length)
            if (n == C.RESULT_END_OF_INPUT) return n
        }
        pos += n
        return n
    }

    override fun getUri(): Uri? = if (head != null) spec.uri else up.uri
    override fun getResponseHeaders(): Map<String, List<String>> = head?.headers ?: up.responseHeaders
    override fun close() { head?.let { it.leave(); last = it }; head = null; if (opened) { opened = false; up.close() } }
}
