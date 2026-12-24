package com.fotos.ytfav

import android.content.ContentValues
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.*
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

object Downloads {
    const val FOLDER = "YouTube Favoritos"

    /** O que o download está fazendo depois de baixar (converter, cortar, juntar), para a tela não ficar em "100%". */
    val stage = androidx.compose.runtime.mutableStateMapOf<Long, String>()

    /** Tentativa de cada download que está rodando neste processo: uma nova só começa depois que a anterior acabou. */
    val active = java.util.concurrent.ConcurrentHashMap<Long, kotlinx.coroutines.CompletableJob>()

    /** Depois de tantas interrupções do Android, o download para com um aviso em vez de recomeçar sem fim. */
    const val MAX_ATTEMPTS = 3

    /** Encerra o yt-dlp deste download e o ffmpeg que ele tenha aberto. */
    fun stopProcesses(id: Long) {
        runCatching { YoutubeDL.getInstance().destroyProcessById("dl-$id") }
        // O ffmpeg aberto pelo Python continua sozinho depois que o Python fecha: espera ele ficar órfão e encerra.
        Thread { runCatching { Thread.sleep(1500); Procs.killOrphans() } }.apply { isDaemon = true; start() }
    }

    /** Texto do passo a partir da linha que o yt-dlp escreveu, ou null se a linha não muda o passo. */
    fun stageOf(line: String?): String? {
        val l = line?.trimStart() ?: return null
        return when {
            l.startsWith("[ExtractAudio]") -> "Convertendo para áudio compacto. Em vídeos longos isso leva vários minutos"
            l.startsWith("[SponsorBlock]") || l.startsWith("[ModifyChapters]") -> "Cortando os trechos do SponsorBlock"
            l.startsWith("[Merger]") || l.startsWith("[VideoConvertor]") || l.startsWith("[VideoRemuxer]") -> "Juntando vídeo e som"
            l.startsWith("[download]") && "Destination" in l -> "Baixando"
            else -> null
        }
    }

    suspend fun start(ctx: Context, video: Video, choice: Youtube.Choice) {
        val app = ctx.applicationContext as App
        val id = app.db.downloads().insert(Download(videoId = video.id, title = video.title, audioOnly = choice.audioOnly, format = choice.format, label = choice.label))
        val req = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf("id" to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag("dl").build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("dl-$id", ExistingWorkPolicy.KEEP, req)
    }

    /** Cancela: grava "Cancelado" antes de tudo, para não ficar preso em "Na fila" se o trabalho nem começou. */
    fun cancel(ctx: Context, id: Long) {
        val app = ctx.applicationContext as App
        app.scope.launch {
            app.db.downloads().markCanceled(id)
            stopProcesses(id)
            WorkManager.getInstance(ctx).cancelUniqueWork("dl-$id")
        }
    }

    /**
     * Download antigo cujo vídeo sumiu do banco (canal removido antes da 1.18): recria o registro com o que
     * o download guarda, para o app voltar a lembrar onde você parou e pôr no histórico.
     */
    suspend fun ensureVideoRow(app: App, d: Download) {
        val dao = app.db.videos()
        if (dao.get(d.videoId) == null) dao.insertNew(listOf(Video(d.videoId, "", d.title, 0, "https://i.ytimg.com/vi/${d.videoId}/mqdefault.jpg", VType.VIDEO, external = true)))
    }

    /** Tenta apagar o arquivo. Devolve false se o Android pedir confirmação. */
    fun deleteFile(ctx: Context, uri: String?): Boolean {
        if (uri == null) return true
        return try { ctx.contentResolver.delete(Uri.parse(uri), null, null); true }
        catch (e: SecurityException) { false }
    }

    fun mime(ext: String) = when (ext.lowercase()) {
        "mp4" -> "video/mp4"; "webm" -> "video/webm"; "mkv" -> "video/x-matroska"
        "m4a" -> "audio/mp4"; "opus" -> "audio/ogg"; "mp3" -> "audio/mpeg"; "ogg" -> "audio/ogg"
        else -> "application/octet-stream"
    }
}

class DownloadWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    private val app = ctx.applicationContext as App
    private val dlId = p.inputData.getLong("id", -1)

    private fun notif(title: String, pct: Int, what: String = "Baixando"): ForegroundInfo {
        val n = NotificationCompat.Builder(applicationContext, App.CH_DL)
            .setSmallIcon(R.drawable.ic_notif).setContentTitle(what.substringBefore('.')).setContentText(title)
            .setProgress(100, pct.coerceAtLeast(0), pct <= 0).setOngoing(true).setSilent(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(1000 + dlId.toInt(), n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(1000 + dlId.toInt(), n)
    }

    override suspend fun getForegroundInfo() = notif("", 0)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val d = app.db.downloads().get(dlId) ?: return@withContext Result.failure()
        // Já terminou, falhou ou foi cancelado: não abre o yt-dlp de novo, nem se o Android pedir outra tentativa.
        if (d.status == DStatus.DONE || d.status == DStatus.FAILED || d.status == DStatus.CANCELED) {
            runCatching { NotificationManagerCompat.from(applicationContext).cancel(1000 + dlId.toInt()) }
            return@withContext Result.failure()
        }
        // O Android já interrompeu este download várias vezes (limite de tempo em segundo plano, economia de bateria):
        // para aqui com um aviso, em vez de baixar e converter tudo de novo sem fim.
        if (runAttemptCount >= Downloads.MAX_ATTEMPTS) {
            File(applicationContext.cacheDir, "dl-$dlId").deleteRecursively()
            app.db.downloads().update(d.copy(status = DStatus.FAILED,
                error = "o Android interrompeu este download ${Downloads.MAX_ATTEMPTS} vezes. Tente de novo com o app aberto e o celular carregando."))
            return@withContext Result.failure()
        }
        // A tentativa anterior deste download ainda está fechando (o Android a interrompeu): encerra e espera ela sair.
        Downloads.active[dlId]?.let { prev ->
            Downloads.stopProcesses(dlId)
            kotlinx.coroutines.withTimeoutOrNull(20_000) { prev.join() }
        }
        val me = kotlinx.coroutines.Job()
        Downloads.active[dlId] = me
        runCatching { setForeground(notif(d.title, 0)) }
        // Depois de uma interrupção, continua de onde parou: o yt-dlp aproveita o que já foi baixado.
        val tmp = File(applicationContext.cacheDir, "dl-$dlId").apply { if (runAttemptCount == 0) deleteRecursively(); mkdirs() }
        var keepTmp = false
        val cr = applicationContext.contentResolver
        var pending: Uri? = null
        // O Android parou este trabalho: encerra o yt-dlp na hora, para ele não rodar junto com a próxima tentativa.
        val guard = launch {
            try { awaitCancellation() }
            finally { if (isStopped) Downloads.stopProcesses(dlId) }
        }
        suspend fun canceled() = isStopped || app.db.downloads().status(dlId) == DStatus.CANCELED
        try {
            // Cancelado enquanto esperava na fila: não começa.
            if (app.db.downloads().markRunning(dlId) == 0 && app.db.downloads().status(dlId) != DStatus.RUNNING) return@withContext Result.failure()
            app.ensureFfmpeg()
            val st = app.prefs.get()
            fun req(sb: Boolean) = ytRequest(Youtube.watchUrl(d.videoId)).apply {
                val compact = d.format.startsWith(Youtube.COMPACT)
                addOption("-f", d.format.removePrefix(Youtube.COMPACT))
                if (compact) {
                    // Áudio compacto: recomprime com o ffmpeg do app em Opus mono 32 kbps, voltado para fala.
                    addOption("-x"); addOption("--audio-format", "opus"); addOption("--audio-quality", "32K")
                    addOption("--postprocessor-args", "ExtractAudio:-ac 1 -application voip")
                }
                addOption("--no-playlist")
                addOption("-o", tmp.absolutePath + "/%(id)s.%(ext)s")
                if (!d.audioOnly) addOption("--merge-output-format", "mp4")
                // SponsorBlock: corta do arquivo os trechos escolhidos nas Configurações.
                if (sb) addOption("--sponsorblock-remove", st.sbCats.sorted().joinToString(","))
            }
            var last = 0L
            val progress: (Float, Long, String) -> Unit = { pct, _, line ->
                Downloads.stageOf(line)?.let { s ->
                    if (Downloads.stage[dlId] != s) {
                        Downloads.stage[dlId] = s
                        // Na lista: o passo vai para o banco, que é o que a tela observa.
                        runBlocking { app.db.downloads().setStage(dlId, s.takeIf { it != "Baixando" }) }
                        runCatching { NotificationManagerCompat.from(applicationContext).notify(1000 + dlId.toInt(), notif(d.title, if (s == "Baixando") 0 else -1, s).notification) }
                    }
                }
                val now = System.currentTimeMillis()
                if (now - last > 800) {
                    last = now
                    // Linhas que não são de progresso vêm com -1: não mexe na barra.
                    if (pct >= 0) runBlocking { app.db.downloads().progress(dlId, (pct / 100f).coerceIn(0f, 1f)) }
                    runCatching { NotificationManagerCompat.from(applicationContext).notify(1000 + dlId.toInt(), (Downloads.stage[dlId]?.takeIf { it != "Baixando" }?.let { notif(d.title, -1, it) } ?: notif(d.title, pct.toInt())).notification) }
                }
            }
            val useSb = st.sbOn && st.sbCats.isNotEmpty()
            fun run(sb: Boolean) = try {
                ytRun { YoutubeDL.getInstance().execute(req(sb), "dl-$dlId", progress) }
            } catch (e: Exception) {
                // 403 costuma ser yt-dlp desatualizado: atualiza e tenta mais uma vez.
                if (!(e.message ?: "").contains("403")) throw e
                tmp.listFiles()?.forEach { it.deleteRecursively() }
                runBlocking { app.updateYtDlpAfterError() }
                YoutubeDL.getInstance().execute(req(sb), "dl-$dlId", progress)
            }
            // Arquivo pronto na pasta: sem pedaços pela metade nem temporários do yt-dlp e do ffmpeg.
            val compact = d.format.startsWith(Youtube.COMPACT)
            fun finished(): File? = tmp.listFiles()?.filter { f ->
                f.isFile && f.length() > 0 && !f.name.endsWith(".part") && !f.name.endsWith(".ytdl") && !f.name.endsWith(".json") &&
                    ".temp." !in f.name && ".orig." !in f.name && ".part-" !in f.name &&
                    (!compact || f.extension == "opus") && (d.audioOnly || f.extension == "mp4")
            }?.maxByOrNull { it.length() }
            try {
                run(useSb)
            } catch (e: Exception) {
                val m = e.message ?: ""
                // O corte do SponsorBlock falhou (por exemplo "durations mismatch" quando o download continua de uma
                // interrupção): o arquivo já está baixado e convertido, então termina sem cortar em vez de falhar.
                val cutFailed = m.contains("sponsor", true) || m.contains("Cannot cut", true) || m.contains("durations mismatch", true) || m.contains("ModifyChapters", true)
                if (!cutFailed) throw e
                if (finished() == null) {
                    if (!useSb) throw e
                    tmp.listFiles()?.forEach { it.deleteRecursively() }
                    run(false)
                }
            }
            val file = finished() ?: tmp.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") }?.maxByOrNull { it.length() }
                ?: throw Exception("o arquivo não apareceu")
            val ext = file.extension
            val name = d.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120) + (if (d.audioOnly) " (áudio)" else "") + ".$ext"
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, Downloads.mime(ext))
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + Downloads.FOLDER)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            if (canceled()) throw YoutubeDL.CanceledException()
            val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw Exception("não consegui criar o arquivo em Downloads")
            pending = uri
            cr.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            if (canceled()) throw YoutubeDL.CanceledException()
            // Publicar o arquivo e anotar "concluído" andam juntos, mesmo se o Android parar o trabalho bem aqui.
            withContext(kotlinx.coroutines.NonCancellable) {
                cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                pending = null
                app.db.downloads().update(d.copy(status = DStatus.DONE, progress = 1f, uri = uri.toString(), sizeBytes = file.length(), error = null))
            }
            Result.success()
        } catch (e: Throwable) {
            // Arquivo pela metade em Downloads: apaga, para não sobrar cópia escondida.
            pending?.let { u -> runCatching { cr.delete(u, null, null) } }
            var again = false
            withContext(kotlinx.coroutines.NonCancellable) {
                val dao = app.db.downloads()
                if (dao.status(dlId) == DStatus.CANCELED) Unit // você cancelou
                // O Android parou o trabalho: volta para a fila, e o WorkManager começa de novo quando puder.
                else if (isStopped) { keepTmp = true; dao.requeue(dlId) }
                else if (e is YoutubeDL.CanceledException || e is kotlinx.coroutines.CancellationException) dao.markCanceled(dlId)
                // O yt-dlp desistiu antes de o Android avisar que a rede caiu: também volta para a fila.
                else if (noNetwork()) { again = true; dao.requeue(dlId) }
                else dao.update(d.copy(status = DStatus.FAILED, error = (e.message ?: e.toString()).lines().lastOrNull { it.isNotBlank() }?.take(300)))
            }
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (again) Result.retry() else Result.failure()
        } finally {
            me.complete(); Downloads.active.remove(dlId, me)
            guard.cancel(); Downloads.stage.remove(dlId); if (!keepTmp) tmp.deleteRecursively()
            // A notificação de "Convertendo" é postada à parte: some junto com o download, terminando bem ou mal.
            runCatching { NotificationManagerCompat.from(applicationContext).cancel(1000 + dlId.toInt()) }
            // Se o yt-dlp parou no meio da conversão, o ffmpeg que ele abriu não continua sozinho.
            Downloads.stopProcesses(dlId)
        }
    }

    private fun noNetwork() = applicationContext.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork == null
}
