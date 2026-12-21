package com.fotos.ytfav

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.Writer
import java.util.concurrent.Executors
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Um Python com o yt-dlp já carregado, que fica aberto entre um vídeo e outro.
 *
 * Proteções:
 * - Um pedido parado por mais de [JOB_TIMEOUT_MS] encerra o Python; o vídeo segue pelo jeito antigo.
 * - O toque no vídeo nunca espera uma busca em segundo plano: vai na frente da fila e, se o Python
 *   estiver ocupado, roda na hora pelo jeito antigo.
 * - Se o Android fechar o Python, o próximo pedido abre outro.
 * - Depois de atualizar o yt-dlp (ou quando os arquivos dele mudam), abre um Python novo.
 * - A cada [MAX_JOBS] vídeos recomeça do zero, e fecha depois de [IDLE_MS] sem uso.
 * - Se o Python não abrir duas vezes seguidas, fica desligado até o yt-dlp mudar de versão.
 */
object YtServer {
    private const val TAG = "YtServer"
    private const val JOB_TIMEOUT_MS = 40_000L
    private const val START_TIMEOUT_MS = 25_000L
    private const val IDLE_MS = 5 * 60_000L
    private const val MAX_JOBS = 50

    private class Job(val opts: List<String>, val url: String, val pri: Int, val tag: String?, val seq: Long) {
        val result = CompletableDeferred<String?>()
        @Volatile var cancelled = false
    }

    private sealed class Out {
        class Ok(val out: String) : Out()
        class Err(val err: String) : Out()
        object Fallback : Out()
    }

    private const val PRI_USER = 0
    private const val PRI_BACKGROUND = 1
    private const val PRI_WARM = 2

    private val seq = AtomicLong()
    private val queue = PriorityBlockingQueue<Job>(8, compareBy<Job>({ it.pri }, { it.seq }))
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ytserver-timer").apply { isDaemon = true } }
    @Volatile private var running: Job? = null
    @Volatile private var worker: Thread? = null

    // Só a thread do servidor mexe nestes, a não ser o processo, que [kill] pode encerrar de qualquer thread.
    @Volatile private var proc: Process? = null
    private var reader: BufferedReader? = null
    private var writer: Writer? = null
    private var sig: String? = null
    private var jobs = 0
    private var startFails = 0
    private var internalFails = 0
    private var counter = 0L

    /** Quanto o último pedido levou no Python aberto (diagnóstico). */
    @Volatile var lastJobMs = 0L; private set
    @Volatile var version: String? = null; private set

    private fun prefs() = App.app.getSharedPreferences("ytserver", Context.MODE_PRIVATE)

    /** Identifica a versão do yt-dlp em uso: muda quando ele é atualizado ou trocado de pasta para arquivo. */
    private fun signature(): String {
        val f = ytdlpFile()
        val v = runCatching { YoutubeDL.getInstance().version(App.app) }.getOrNull()
        return "$v|${f.isDirectory}|${f.lastModified()}"
    }

    private fun disabled(s: String = signature()) = prefs().getString("offSig", null) == s

    private fun base() = File(App.app.noBackupFilesDir, "youtubedl-android")
    private fun ytdlpFile() = File(File(base(), "yt-dlp"), "yt-dlp")

    /** Leva o vídeo ao Python aberto. Devolve null quando é para usar o jeito antigo agora. */
    suspend fun run(req: YoutubeDLRequest, user: Boolean, tag: String?): String? {
        if (disabled()) return null
        // O toque não espera nada que já esteja rodando.
        if (user && running != null) return null
        val cmd = req.buildCommand()
        if (cmd.isEmpty()) return null
        val bin = App.app.applicationInfo.nativeLibraryDir
        val opts = cmd.dropLast(1) + listOf("--js-runtimes", "quickjs:$bin/libqjs.so", "--ffmpeg-location", "$bin/libffmpeg.so")
        val job = Job(opts, cmd.last(), if (user) PRI_USER else PRI_BACKGROUND, tag, seq.incrementAndGet())
        startWorker()
        queue.add(job)
        try {
            return job.result.await()
        } catch (e: CancellationException) {
            job.cancelled = true; queue.remove(job); throw e
        }
    }

    /** Para a busca com esse id (o vídeo saiu da tela ou a busca antecipada foi interrompida). */
    fun cancel(tag: String) {
        queue.filter { it.tag == tag }.forEach { j ->
            if (queue.remove(j)) { j.cancelled = true; j.result.completeExceptionally(YoutubeDL.CanceledException()) }
        }
        running?.takeIf { it.tag == tag }?.let { j -> j.cancelled = true; j.result.completeExceptionally(YoutubeDL.CanceledException()) }
    }

    @Volatile private var oneOffWarmed = false

    /**
     * Ao abrir o app: abre o Python com o yt-dlp carregado, sem buscar nada. Se o Python aberto estiver
     * desligado, roda uma vez o yt-dlp à toa, para os arquivos dele já estarem na memória.
     */
    suspend fun warm() {
        val pm = App.app.getSystemService(PowerManager::class.java)
        if (pm?.isPowerSaveMode == true) return
        if (disabled()) {
            if (oneOffWarmed) return
            oneOffWarmed = true
            App.app.ensureYtDlp()
            runCatching { YoutubeDL.getInstance().execute(YoutubeDLRequest(emptyList<String>()).apply { addOption("--version") }) }
            return
        }
        if (queue.any { it.pri == PRI_WARM }) return
        startWorker()
        queue.add(Job(emptyList(), "", PRI_WARM, null, seq.incrementAndGet()))
    }

    /** Fecha o Python agora (antes e depois de atualizar o yt-dlp, ou com pouca memória). O próximo vídeo abre outro. */
    fun stop(why: String) { if (proc != null) Log.i(TAG, "fechando: $why"); kill(null) }

    @Synchronized private fun kill(only: Process?) {
        val p = proc ?: return
        if (only != null && p !== only) return
        runCatching { p.destroy() }
        proc = null
    }

    @Synchronized private fun startWorker() {
        if (worker?.isAlive == true) return
        worker = Thread({ loop() }, "ytserver").apply { isDaemon = true; start() }
    }

    private fun loop() {
        while (true) {
            val job = try { queue.poll(IDLE_MS, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { null }
            if (job == null) { if (proc != null) stop("sem uso"); continue }
            if (job.pri == PRI_WARM) { runCatching { ensureStarted() }; continue }
            if (job.cancelled || job.result.isCompleted) continue
            running = job
            val t0 = System.currentTimeMillis()
            val r = try { runJob(job) } catch (e: Throwable) { Log.w(TAG, "falha no servidor", e); kill(null); Out.Fallback }
            running = null
            lastJobMs = System.currentTimeMillis() - t0
            when (r) {
                is Out.Ok -> job.result.complete(r.out)
                is Out.Err -> job.result.completeExceptionally(YoutubeDLException(r.err))
                Out.Fallback -> job.result.complete(null)
            }
            // Recomeça do zero de tempos em tempos, já deixando o próximo pronto.
            if (jobs >= MAX_JOBS) { stop("$MAX_JOBS vídeos"); runCatching { ensureStarted() } }
        }
    }

    private fun runJob(job: Job): Out {
        if (!ensureStarted()) return Out.Fallback
        val p = proc ?: return Out.Fallback
        val w = writer ?: return Out.Fallback
        val rd = reader ?: return Out.Fallback
        val n = ++counter
        val line = JSONObject().put("n", n).put("opts", JSONArray(job.opts)).put("url", job.url).toString()
        val watchdog = timer.schedule({ Log.w(TAG, "pedido parado, fechando o Python"); kill(p) }, JOB_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        try {
            w.write(line); w.write("\n"); w.flush()
            while (true) {
                val l = rd.readLine() ?: run { kill(p); return Out.Fallback }
                val j = runCatching { JSONObject(l) }.getOrNull() ?: continue
                if (j.optLong("n", -1) != n) continue
                jobs++
                return when (j.optInt("code", 3)) {
                    0 -> { internalFails = 0; Out.Ok(j.optString("out")) }
                    1 -> { internalFails = 0; Out.Err(j.optString("err")) }
                    else -> {
                        Log.w(TAG, "erro interno: " + j.optString("err").takeLast(500))
                        kill(p)
                        if (++internalFails >= 2) disable("erro interno")
                        Out.Fallback
                    }
                }
            }
        } catch (e: java.io.IOException) {
            kill(p); return Out.Fallback
        } finally { watchdog.cancel(false) }
    }

    private fun disable(why: String) {
        Log.w(TAG, "desligado até o yt-dlp mudar: $why")
        sig?.let { prefs().edit().putString("offSig", it).apply() } ?: prefs().edit().putString("offSig", signature()).apply()
    }

    /** Deixa um Python pronto. Devolve false quando é para usar o jeito antigo. */
    private fun ensureStarted(): Boolean {
        runBlocking { App.app.ensureYtDlp() }
        val s = signature()
        val cur = proc
        if (cur != null && cur.isAlive && s == sig) return true
        kill(null)
        if (disabled(s)) return false
        val ok = runCatching { start(s) }.onFailure { Log.w(TAG, "não abriu", it) }.getOrDefault(false)
        if (ok) { startFails = 0; return true }
        kill(null)
        if (++startFails >= 2) { sig = s; disable("não abriu"); startFails = 0 }
        return false
    }

    private fun script(): File {
        val dir = File(App.app.filesDir, "ytserver").apply { mkdirs() }
        val f = File(dir, "ytserver.py")
        val text = App.app.assets.open("ytserver.py").use { it.readBytes() }
        if (!f.isFile || !f.readBytes().contentEquals(text)) f.writeBytes(text)
        return f
    }

    private fun start(s: String): Boolean {
        val ctx = App.app
        val bin = File(ctx.applicationInfo.nativeLibraryDir)
        val pk = File(base(), "packages")
        val py = File(pk, "python")
        val pb = ProcessBuilder(File(bin, "libpython.so").absolutePath, script().absolutePath, ytdlpFile().absolutePath)
        pb.environment().apply {
            this["LD_LIBRARY_PATH"] = py.absolutePath + "/usr/lib:" + File(pk, "ffmpeg").absolutePath + "/usr/lib:" + File(pk, "aria2c").absolutePath + "/usr/lib"
            this["SSL_CERT_FILE"] = py.absolutePath + "/usr/etc/tls/cert.pem"
            this["PATH"] = System.getenv("PATH") + ":" + bin.absolutePath
            this["PYTHONHOME"] = py.absolutePath + "/usr"
            this["HOME"] = py.absolutePath + "/usr"
            this["TMPDIR"] = ctx.cacheDir.absolutePath
            this["PYTHONIOENCODING"] = "utf-8"
        }
        val t0 = System.currentTimeMillis()
        val p = pb.start()
        synchronized(this) { proc = p }
        // A saída de erro do Python é lida à parte, para nunca travar o processo.
        Thread { runCatching { p.errorStream.bufferedReader().forEachLine { Log.w(TAG, it) } } }.apply { isDaemon = true; start() }
        val rd = p.inputStream.bufferedReader(Charsets.UTF_8)
        val wr = p.outputStream.bufferedWriter(Charsets.UTF_8)
        val watchdog = timer.schedule({ kill(p) }, START_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        try {
            val first = rd.readLine() ?: return false
            val j = JSONObject(first)
            if (j.optInt("ready", 0) != 1) { Log.w(TAG, "yt-dlp não carregou: " + j.optString("err").takeLast(500)); return false }
            version = j.optString("v")
        } finally { watchdog.cancel(false) }
        reader = rd; writer = wr; sig = s; jobs = 0
        Log.i(TAG, "pronto em ${System.currentTimeMillis() - t0} ms (yt-dlp $version)")
        return true
    }
}
