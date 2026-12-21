package com.fotos.ytfav

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * NewPipe como player: o "Assistir" pode abrir o vídeo no NewPipe em vez do player do app.
 * Também baixa o NewPipe oficial (versões do GitHub do NewPipe) e instala ou atualiza pelo instalador do Android.
 */
object NewPipe {
    const val PKG = "org.schabi.newpipe"
    private const val API = "https://api.github.com/repos/TeamNewPipe/NewPipe/releases/latest"
    private const val NOTIF_ID = 77001
    /** SHA-256 do certificado oficial do NewPipe, publicado em newpipe.net. */
    private const val CERT = "cb84069bd68116bafae5ee4ee5b08a567aa6d898404e7cb12f9e756df5cf5cab"

    /** O que está acontecendo com a instalação, para a tela de Configurações. */
    val status = MutableStateFlow<String?>(null)
    /** Muda quando o NewPipe é instalado ou atualizado, para a tela reler a versão. */
    val changed = MutableStateFlow(0)

    /** Versão instalada do NewPipe, ou null se não estiver no aparelho. */
    fun installedVersion(ctx: Context): String? = runCatching {
        ctx.packageManager.getPackageInfo(PKG, 0).versionName ?: "?"
    }.getOrNull()

    /** Abre o vídeo no NewPipe. Devolve false se o NewPipe não estiver instalado. */
    fun open(ctx: Context, id: String, startSec: Int = 0): Boolean {
        val url = Youtube.watchUrl(id) + if (startSec > 5) "&t=${startSec}s" else ""
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(PKG)
        if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { ctx.startActivity(i); true } catch (e: ActivityNotFoundException) { false } catch (e: SecurityException) { false }
    }

    /** O Android deixa este app instalar outros? (Configuração "Instalar apps desconhecidos"). */
    fun canInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        val i = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
        if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }
    }

    data class Release(val version: String, val apkUrl: String, val size: Long)

    /**
     * Última versão oficial no GitHub do NewPipe. Primeiro pela API; se ela recusar (limite de pedidos,
     * comum em rede de celular), pela página de versões do GitHub, que não tem esse limite.
     */
    suspend fun latest(): Release = withContext(Dispatchers.IO) {
        try { latestApi() } catch (e: Throwable) {
            runCatching { latestPage() }.getOrElse { throw e }
        }
    }

    /** O endereço .../releases/latest redireciona para .../releases/tag/vX.Y.Z; o APK segue o nome NewPipe_vX.Y.Z.apk. */
    private fun latestPage(): Release {
        val c = (URL("https://github.com/TeamNewPipe/NewPipe/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 20_000; instanceFollowRedirects = false; requestMethod = "HEAD"
            setRequestProperty("User-Agent", UA)
        }
        val loc = try { c.responseCode; c.getHeaderField("Location") } finally { c.disconnect() }
            ?: error("o GitHub não informou a versão")
        val tag = loc.substringAfterLast("/tag/", "").substringBefore('?').ifBlank { error("o GitHub não informou a versão") }
        val ver = tag.removePrefix("v")
        return Release(ver, "https://github.com/TeamNewPipe/NewPipe/releases/download/$tag/NewPipe_v$ver.apk", 0)
    }

    private val UA = "YouTubeFavoritos/${BuildConfig.VERSION_NAME} (Android)"

    private suspend fun latestApi(): Release = withContext(Dispatchers.IO) {
        val c = (URL(API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", UA)
        }
        try {
            if (c.responseCode != 200) error("o GitHub respondeu ${c.responseCode}")
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = j.getString("tag_name").trim().removePrefix("v")
            val assets = j.getJSONArray("assets")
            var url: String? = null; var size = 0L
            for (k in 0 until assets.length()) {
                val a = assets.getJSONObject(k)
                if (a.getString("name").endsWith(".apk", ignoreCase = true)) { url = a.getString("browser_download_url"); size = a.optLong("size"); break }
            }
            Release(tag, url ?: error("a versão $tag não tem APK"), size)
        } finally { c.disconnect() }
    }

    /** true se [a] for mais nova que [b] (compara número a número: 0.28.1 > 0.28.0). */
    fun newer(a: String, b: String?): Boolean {
        if (b == null) return true
        fun parts(s: String) = s.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }.map { it.toLongOrNull() ?: 0 }
        val x = parts(a); val y = parts(b)
        for (k in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrElse(k) { 0 }).compareTo(y.getOrElse(k) { 0 })
            if (d != 0) return d > 0
        }
        return false
    }

    private val lock = Mutex()

    /**
     * Procura a versão nova e, se houver, baixa e manda instalar.
     * [onlyUpdate]: no trabalho automático, não instala o NewPipe se ele não estiver no aparelho.
     * Devolve uma frase para mostrar na tela.
     */
    suspend fun checkAndInstall(ctx: Context, onlyUpdate: Boolean = false): String = lock.withLock {
        val app = ctx.applicationContext
        val have = installedVersion(app)
        if (onlyUpdate && have == null) return@withLock "NewPipe não instalado."
        status.value = "Procurando a versão mais nova..."
        val rel = try { latest() } catch (e: Throwable) { return@withLock done("Não consegui ver a versão nova: ${e.message ?: "sem internet"}") }
        if (!newer(rel.version, have)) return@withLock done("O NewPipe já está na última versão (${rel.version}).")
        if (!canInstall(app)) return@withLock done("Falta permitir que o YouTube Favoritos instale apps. Toque em \"Permitir instalar apps\".")
        val file = try { download(app, rel) } catch (e: Throwable) { return@withLock done("O download do NewPipe falhou: ${e.message ?: "sem internet"}") }
        val bad = withContext(Dispatchers.IO) { verify(app, file) }
        if (bad != null) { file.delete(); return@withLock done("Não instalei o NewPipe ${rel.version}: $bad") }
        try { install(app, file, rel.version) } catch (e: Throwable) { return@withLock done("Não consegui instalar: ${e.message}") }
        val msg = if (have == null) "Instalando o NewPipe ${rel.version}..." else "Atualizando o NewPipe de $have para ${rel.version}..."
        status.value = msg; msg
    }

    private fun done(m: String): String { status.value = m; return m }

    private suspend fun download(ctx: Context, rel: Release): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "newpipe").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "NewPipe_${rel.version}.apk")
        val c = (URL(rel.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
        }
        try {
            if (c.responseCode != 200) error("resposta ${c.responseCode}")
            val total = c.contentLengthLong.takeIf { it > 0 } ?: rel.size
            var got = 0L; var lastPct = -1
            c.inputStream.use { inp -> out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    o.write(buf, 0, n); got += n
                    if (total > 0) { val p = (got * 100 / total).toInt(); if (p != lastPct) { lastPct = p; status.value = "Baixando o NewPipe ${rel.version}: $p%" } }
                }
            } }
            if (total > 0 && got != total) error("arquivo incompleto")
            out
        } catch (e: Throwable) { out.delete(); throw e } finally { c.disconnect() }
    }

    /** Confere o APK baixado: é o NewPipe e foi assinado com a chave oficial. Devolve o problema, ou null. */
    private fun verify(ctx: Context, apk: File): String? {
        val got = ctx.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: return "o arquivo baixado não é um APK válido."
        if (got.packageName != PKG) return "o arquivo é de outro app."
        if (SelfUpdate.certs(got)?.contains(CERT) != true) return "a assinatura não é a oficial do NewPipe. Pode ser um arquivo falso."
        return null
    }

    /** Entrega o APK ao instalador do Android. A resposta chega no [NewPipeInstallReceiver]. */
    private fun install(ctx: Context, apk: File, version: String) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(PKG)
            setSize(apk.length())
            // Android 12+: se foi este app que instalou o NewPipe, as próximas atualizações podem ir sem perguntar.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sid = pi.createSession(params)
        try {
            pi.openSession(sid).use { s ->
                s.openWrite("NewPipe.apk", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o) }; s.fsync(o) }
                val back = Intent(ctx, NewPipeInstallReceiver::class.java).setPackage(ctx.packageName).putExtra("version", version)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                s.commit(PendingIntent.getBroadcast(ctx, sid, back, flags).intentSender)
            }
        } catch (e: Throwable) { runCatching { pi.abandonSession(sid) }; throw e }
    }

    /* ---- Se o app está na tela (para mostrar a confirmação do Android na hora ou por notificação). ---- */
    @Volatile private var resumed = 0
    val visible get() = resumed > 0

    fun init(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { resumed++ }
            override fun onActivityPaused(a: Activity) { resumed = (resumed - 1).coerceAtLeast(0) }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        schedule(app)
    }

    private fun canNotify(ctx: Context) = !(Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)

    @android.annotation.SuppressLint("MissingPermission")
    fun notify(ctx: Context, title: String, text: String, tap: PendingIntent?) {
        if (!canNotify(ctx)) return
        val n = NotificationCompat.Builder(ctx, App.CH_UPD).setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true).apply { if (tap != null) setContentIntent(tap) }.build()
        NotificationManagerCompat.from(ctx).notify(NOTIF_ID, n)
    }

    fun cancelNotification(ctx: Context) = NotificationManagerCompat.from(ctx).cancel(NOTIF_ID)

    /** Checagem diária, só no Wi-Fi (sem limite) e com bateria boa. Só age se a opção estiver ligada. */
    fun schedule(ctx: Context) {
        val c = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build()
        val req = PeriodicWorkRequestBuilder<NewPipeUpdateWorker>(java.time.Duration.ofHours(24)).setConstraints(c).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("newpipe-update", ExistingPeriodicWorkPolicy.KEEP, req)
    }
}

class NewPipeUpdateWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val app = applicationContext as App
        if (!app.prefs.get().newpipeAuto) return Result.success()
        val have = NewPipe.installedVersion(app) ?: return Result.success()
        if (!NewPipe.canInstall(app)) {
            // Sem a permissão não dá para instalar: só avisa se houver versão nova.
            val rel = runCatching { NewPipe.latest() }.getOrNull() ?: return Result.success()
            if (NewPipe.newer(rel.version, have)) NewPipe.notify(app, "NewPipe ${rel.version} disponível",
                "Para o YouTube Favoritos atualizar o NewPipe sozinho, permita que ele instale apps em Configurações.",
                PendingIntent.getActivity(app, 77002, Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            return Result.success()
        }
        runCatching { NewPipe.checkAndInstall(app, onlyUpdate = true) }
        return Result.success()
    }
}

/** Resposta do instalador do Android. */
class NewPipeInstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val version = i.getStringExtra("version") ?: ""
        val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (st) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val shown = NewPipe.visible && runCatching { ctx.startActivity(confirm) }.isSuccess
                if (shown) NewPipe.status.value = "Confirme a instalação do NewPipe $version na tela do Android."
                else {
                    NewPipe.status.value = "O NewPipe $version está pronto. Toque na notificação para confirmar a instalação."
                    val tap = PendingIntent.getActivity(ctx, 77003, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    NewPipe.notify(ctx, "Atualização do NewPipe pronta", "Toque para instalar o NewPipe $version.", tap)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                NewPipe.cancelNotification(ctx)
                File(ctx.cacheDir, "newpipe").listFiles()?.forEach { it.delete() }
                NewPipe.status.value = "NewPipe $version instalado."
                NewPipe.changed.value++
                if (!NewPipe.visible) NewPipe.notify(ctx, "NewPipe atualizado", "Agora na versão $version.", null)
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> NewPipe.status.value = "Instalação do NewPipe cancelada."
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> NewPipe.status.value =
                "O Android recusou: o NewPipe do seu aparelho foi assinado por outra fonte. Atualize pela loja de onde ele veio, ou desinstale e instale uma vez por aqui."
            PackageInstaller.STATUS_FAILURE_STORAGE -> NewPipe.status.value = "Sem espaço para instalar o NewPipe."
            else -> NewPipe.status.value = "A instalação do NewPipe falhou" + (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)?.let { ": $it" } ?: ".")
        }
    }
}
