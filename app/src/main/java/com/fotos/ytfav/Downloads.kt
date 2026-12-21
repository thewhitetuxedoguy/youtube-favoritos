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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

object Downloads {
    const val FOLDER = "YouTube Favoritos"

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
            runCatching { YoutubeDL.getInstance().destroyProcessById("dl-$id") }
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

    private fun notif(title: String, pct: Int): ForegroundInfo {
        val n = NotificationCompat.Builder(applicationContext, App.CH_DL)
            .setSmallIcon(R.drawable.ic_notif).setContentTitle("Baixando").setContentText(title)
            .setProgress(100, pct, pct <= 0).setOngoing(true).setSilent(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(1000 + dlId.toInt(), n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(1000 + dlId.toInt(), n)
    }

    override suspend fun getForegroundInfo() = notif("", 0)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val d = app.db.downloads().get(dlId) ?: return@withContext Result.failure()
        runCatching { setForeground(notif(d.title, 0)) }
        val tmp = File(applicationContext.cacheDir, "dl-$dlId").apply { deleteRecursively(); mkdirs() }
        val cr = applicationContext.contentResolver
        var pending: Uri? = null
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
            val progress: (Float, Long, String) -> Unit = { pct, _, _ ->
                val now = System.currentTimeMillis()
                if (now - last > 800) {
                    last = now
                    runBlocking { app.db.downloads().progress(dlId, pct / 100f) }
                    runCatching { NotificationManagerCompat.from(applicationContext).notify(1000 + dlId.toInt(), notif(d.title, pct.toInt()).notification) }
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
            try {
                run(useSb)
            } catch (e: Exception) {
                // Se só o corte do SponsorBlock falhar, baixa de novo sem cortar em vez de perder o download.
                if (!useSb || !(e.message ?: "").contains("sponsor", ignoreCase = true)) throw e
                tmp.listFiles()?.forEach { it.deleteRecursively() }
                run(false)
            }
            val file = tmp.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") }?.maxByOrNull { it.length() }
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
            cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            pending = null
            app.db.downloads().update(d.copy(status = DStatus.DONE, progress = 1f, uri = uri.toString(), sizeBytes = file.length()))
            Result.success()
        } catch (e: Throwable) {
            // Arquivo pela metade em Downloads: apaga, para não sobrar cópia escondida.
            pending?.let { u -> runCatching { cr.delete(u, null, null) } }
            val wasCanceled = e is YoutubeDL.CanceledException || e is kotlinx.coroutines.CancellationException ||
                runCatching { canceled() }.getOrDefault(false)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (wasCanceled) app.db.downloads().markCanceled(dlId)
                else app.db.downloads().update(d.copy(status = DStatus.FAILED, error = (e.message ?: e.toString()).lines().lastOrNull { it.isNotBlank() }?.take(300)))
            }
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure()
        } finally { tmp.deleteRecursively() }
    }
}
