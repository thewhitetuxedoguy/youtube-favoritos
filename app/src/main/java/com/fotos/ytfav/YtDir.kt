package com.fotos.ytfav

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipInputStream

/**
 * O yt-dlp vem como um arquivo compactado, e o Python recompila tudo a cada vídeo.
 * Aqui ele é descompactado numa pasta com o mesmo nome (o Python roda a pasta pelo __main__.py)
 * e pré-compilado uma vez. Se algo der errado, volta para o arquivo original.
 */
object YtDir {
    private const val TAG = "YtDir"
    private fun base(ctx: Context) = File(File(ctx.noBackupFilesDir, "youtubedl-android"), "yt-dlp")
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ytdlp", Context.MODE_PRIVATE)
    private fun cacheDir(ctx: Context) = File(ctx.filesDir, "ytdlp-cache")

    /** Pasta de cache do yt-dlp (player do YouTube e funções de assinatura já preparadas). */
    fun cachePath(ctx: Context): String = cacheDir(ctx).apply { mkdirs() }.absolutePath

    var broken: Boolean
        get() = prefs(App.app).getBoolean("dirBroken", false)
        set(v) { prefs(App.app).edit().putBoolean("dirBroken", v).apply() }

    fun isDir(ctx: Context) = File(base(ctx), "yt-dlp").isDirectory

    @Synchronized
    fun prepare(ctx: Context) {
        if (broken) return
        val bin = File(base(ctx), "yt-dlp")
        if (!bin.isFile) return
        val tmp = File(base(ctx), "yt-dlp.tmp")
        val zip = File(base(ctx), "yt-dlp.zip")
        try {
            tmp.deleteRecursively(); tmp.mkdirs()
            unzip(bin, tmp)
            if (!File(tmp, "__main__.py").isFile || !File(tmp, "yt_dlp").isDirectory) error("pacote sem __main__.py")
            zip.delete()
            if (!bin.renameTo(zip)) error("não deu para guardar o original")
            if (!tmp.renameTo(bin)) { zip.renameTo(bin); error("não deu para trocar pela pasta") }
            compile(ctx, bin)
        } catch (e: Throwable) {
            Log.w(TAG, "seguindo com o arquivo compactado", e)
            tmp.deleteRecursively()
        }
    }

    /** Volta para o arquivo compactado original (quando a pasta não rodou). */
    @Synchronized
    fun restore(ctx: Context) {
        broken = true
        YtServer.stop("voltando ao arquivo original")
        val bin = File(base(ctx), "yt-dlp")
        val zip = File(base(ctx), "yt-dlp.zip")
        if (bin.isDirectory && zip.isFile) { bin.deleteRecursively(); zip.renameTo(bin) }
    }

    /** Erros que indicam que o Python não conseguiu rodar a pasta. */
    fun looksBroken(e: Throwable): Boolean {
        val m = e.message ?: return false
        return "__main__" in m || "No module named 'yt_dlp" in m || "ModuleNotFoundError" in m || "can't find" in m
    }

    private fun unzip(src: File, dest: File) {
        val raw = BufferedInputStream(FileInputStream(src))
        raw.use { input ->
            // O arquivo começa com uma linha "#!/usr/bin/env python3"; o zip vem logo depois.
            input.mark(256)
            val head = ByteArray(256); val n = input.read(head)
            var start = -1
            for (i in 0 until n - 3) if (head[i] == 'P'.code.toByte() && head[i + 1] == 'K'.code.toByte() && head[i + 2] == 3.toByte() && head[i + 3] == 4.toByte()) { start = i; break }
            if (start < 0) error("cabeçalho do zip não encontrado")
            input.reset(); input.skip(start.toLong())
            val root = dest.canonicalPath + File.separator
            ZipInputStream(input).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val out = File(dest, e.name)
                    if (!out.canonicalPath.startsWith(root)) continue
                    if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { z.copyTo(it) } }
                }
            }
        }
    }

    /** Roda "python -m compileall" uma vez, com o mesmo ambiente que a biblioteca monta. */
    private fun compile(ctx: Context, dir: File) {
        runCatching {
            val bin = File(ctx.applicationInfo.nativeLibraryDir)
            val py = File(File(File(ctx.noBackupFilesDir, "youtubedl-android"), "packages"), "python")
            val pb = ProcessBuilder(File(bin, "libpython.so").absolutePath, "-m", "compileall", "-q", dir.absolutePath)
                .redirectErrorStream(true)
            pb.environment().apply {
                this["LD_LIBRARY_PATH"] = py.absolutePath + "/usr/lib"
                this["SSL_CERT_FILE"] = py.absolutePath + "/usr/etc/tls/cert.pem"
                this["PYTHONHOME"] = py.absolutePath + "/usr"
                this["HOME"] = py.absolutePath + "/usr"
                this["TMPDIR"] = ctx.cacheDir.absolutePath
            }
            val p = pb.start()
            // Lê a saída em paralelo, para o prazo de 3 min valer de verdade.
            Thread { runCatching { p.inputStream.bufferedReader().readText() } }.apply { isDaemon = true; start() }
            if (!p.waitFor(180, java.util.concurrent.TimeUnit.SECONDS)) p.destroy()
        }.onFailure { Log.w(TAG, "compileall falhou (o Python compila sozinho no primeiro uso)", it) }
    }
}

/** Todo pedido ao yt-dlp passa por aqui: liga o cache que a biblioteca desliga por padrão. */
fun ytRequest(url: String) = com.yausername.youtubedl_android.YoutubeDLRequest(url).apply {
    addOption("--cache-dir", YtDir.cachePath(App.app))
    // Conexão parada não fica esperando para sempre.
    addOption("--socket-timeout", "15")
}

fun ytRequest(urls: List<String>) = com.yausername.youtubedl_android.YoutubeDLRequest(urls).apply {
    addOption("--cache-dir", YtDir.cachePath(App.app))
}

/** Roda o yt-dlp; se a pasta descompactada não rodar, volta pro arquivo original e tenta de novo. */
fun <T> ytRun(block: () -> T): T = try { block() } catch (e: Exception) {
    if (!YtDir.looksBroken(e) || !YtDir.isDir(App.app)) throw e
    YtDir.restore(App.app); block()
}

class YtUpdateWorker(ctx: Context, p: androidx.work.WorkerParameters) : androidx.work.CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        runCatching { (applicationContext as App).dailyYtUpdate() }
        return Result.success()
    }
}

/** O YouTube pediu para confirmar que não é um robô (vale para a conexão, não para o vídeo). */
fun isBotCheck(e: Throwable): Boolean {
    val m = (e.message ?: "").lowercase()
    return "not a bot" in m || "confirm you" in m
}

/** O erro do yt-dlp diz que o vídeo é só para membros do canal. */
fun isMembersOnly(e: Throwable): Boolean {
    val m = (e.message ?: "").lowercase()
    return "members-only" in m || "members only" in m || "join this channel" in m || "channel's members" in m
}

/**
 * Ids dos formatos de áudio na língua original. Quando o YouTube oferece dublagens, o yt-dlp marca a faixa
 * original com "(original)" (ou "(default)"); devolve null quando o vídeo só tem uma língua.
 */
fun originalAudioIds(fmts: List<com.yausername.youtubedl_android.mapper.VideoFormat>): Set<String>? {
    val audio = fmts.filter { (it.vcodec == null || it.vcodec == "none") && it.acodec != null && it.acodec != "none" }
    val orig = audio.filter { (it.formatNote ?: "").contains("original", true) }
    val pick = orig.ifEmpty { audio.filter { (it.formatNote ?: "").contains("(default)", true) } }
    return pick.mapNotNull { it.formatId }.toSet().ifEmpty { null }
}
