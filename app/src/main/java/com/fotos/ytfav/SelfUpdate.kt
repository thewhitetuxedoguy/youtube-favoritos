package com.fotos.ytfav

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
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
import java.security.MessageDigest

/**
 * O app se atualiza sozinho: uma vez por dia (Wi-Fi) olha a última versão publicada no GitHub do projeto,
 * baixa o APK, confere se foi assinado com a mesma chave deste app e entrega ao instalador do Android.
 * As versões novas são compiladas pelo GitHub Actions do repositório, por exemplo quando sai extrator novo do NewPipe.
 */
object SelfUpdate {
    /** Repositório que publica as versões (dono/nome). Vem do app/build.gradle.kts. */
    val REPO: String = BuildConfig.UPDATE_REPO
    private const val APK_NAME = "YouTubeFavoritos.apk"
    private const val NOTIF_ID = 77101
    private const val UA = "YouTubeFavoritos (Android; atualizador)"

    val status = MutableStateFlow<String?>(null)

    fun currentVersion(): String = BuildConfig.VERSION_NAME

    data class Release(val version: String, val apkUrl: String, val size: Long)

    /** Última versão publicada. Primeiro pela API do GitHub; se ela recusar, pela página de versões. */
    suspend fun latest(): Release = withContext(Dispatchers.IO) {
        try { latestApi() } catch (e: Throwable) { runCatching { latestPage() }.getOrElse { throw e } }
    }

    private fun latestApi(): Release {
        val c = (URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", UA)
        }
        try {
            if (c.responseCode == 404) error("ainda não há versão publicada")
            if (c.responseCode != 200) error("o GitHub respondeu ${c.responseCode}")
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = j.getString("tag_name").trim().removePrefix("v")
            val assets = j.getJSONArray("assets")
            var url: String? = null; var size = 0L
            for (k in 0 until assets.length()) {
                val a = assets.getJSONObject(k)
                if (a.getString("name").endsWith(".apk", ignoreCase = true)) { url = a.getString("browser_download_url"); size = a.optLong("size"); break }
            }
            return Release(tag, url ?: error("a versão $tag não tem APK"), size)
        } finally { c.disconnect() }
    }

    /** .../releases/latest redireciona para .../releases/tag/vX.Y; o APK sempre se chama YouTubeFavoritos.apk. */
    private fun latestPage(): Release {
        val c = (URL("https://github.com/$REPO/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 20_000; instanceFollowRedirects = false; requestMethod = "HEAD"
            setRequestProperty("User-Agent", UA)
        }
        val loc = try { c.responseCode; c.getHeaderField("Location") } finally { c.disconnect() }
            ?: error("o GitHub não informou a versão")
        val tag = loc.substringAfterLast("/tag/", "").substringBefore('?').ifBlank { error("o GitHub não informou a versão") }
        return Release(tag.removePrefix("v"), "https://github.com/$REPO/releases/download/$tag/$APK_NAME", 0)
    }

    private val lock = Mutex()

    /**
     * Procura a versão nova e, se houver, baixa, confere e manda instalar. Devolve uma frase para a tela.
     * [auto]: chamado pelo trabalho diário (não instala com o app aberto ou tocando, para não interromper).
     */
    suspend fun checkAndInstall(ctx: Context, auto: Boolean = false): String = lock.withLock {
        val app = ctx.applicationContext
        val have = currentVersion()
        status.value = "Procurando a versão mais nova..."
        val rel = try { latest() } catch (e: Throwable) { return@withLock done("Não consegui ver a versão nova: ${e.message ?: "sem internet"}") }
        if (!NewPipe.newer(rel.version, have)) return@withLock done("O app já está na última versão ($have).")
        if (!NewPipe.canInstall(app)) {
            if (auto) notify(app, "YouTube Favoritos ${rel.version} disponível",
                "Para o app se atualizar sozinho, permita que ele instale apps em Configurações.", null)
            return@withLock done("Versão ${rel.version} disponível. Falta permitir que o YouTube Favoritos instale apps. Toque em \"Permitir instalar apps\".")
        }
        if (auto && (NewPipe.visible || PlayerHolder.isPlaying)) return@withLock done("Versão ${rel.version} disponível. Vou instalar quando o app não estiver em uso.")
        val file = try { download(app, rel) } catch (e: Throwable) { return@withLock done("O download da versão ${rel.version} falhou: ${e.message ?: "sem internet"}") }
        val bad = verify(app, file)
        if (bad != null) { file.delete(); return@withLock done("Não instalei a versão ${rel.version}: $bad") }
        fallback.value = file
        // Xiaomi, Redmi e Poco costumam recusar o pedido direto: com você na tela, vai direto ao instalador do sistema.
        if (!auto && pickyInstaller && openSystemInstaller(app)) {
            fallbackOpened.add(rel.version)
            return@withLock done("Abri o instalador do sistema. Toque em Instalar para ir de $have para ${rel.version}.")
        }
        try { install(app, file, rel.version) } catch (e: Throwable) {
            onDirectInstallRefused(app, rel.version)
            return@withLock status.value ?: "Não consegui instalar: ${e.message}"
        }
        done("Atualizando de $have para ${rel.version}. O app vai fechar e abrir na versão nova.")
    }

    private fun done(m: String): String { status.value = m; return m }

    /* ---- Plano B: quando o instalador do Android recusa o pedido do app (comum em Xiaomi, Redmi e Poco), ---- */
    /* ---- o APK já baixado e conferido vai para o instalador do sistema, o mesmo de instalar à mão.        ---- */

    /** APK conferido da última tentativa, para o plano B. Null quando não há nada pendente. */
    val fallback = MutableStateFlow<File?>(null)
    /** Versões em que o plano B já abriu sozinho uma vez (para não abrir de novo se você cancelar lá). */
    private val fallbackOpened = mutableSetOf<String>()

    /** Celulares cujo sistema costuma recusar a instalação feita por outro app. */
    val pickyInstaller: Boolean get() = Build.MANUFACTURER.lowercase() in setOf("xiaomi", "redmi", "poco") ||
        Build.BRAND.lowercase() in setOf("xiaomi", "redmi", "poco")

    /** Pedido para o instalador do sistema abrir o APK. Null se o arquivo sumiu ou não confere mais. */
    fun systemInstallIntent(ctx: Context, apk: File? = fallback.value): Intent? {
        if (apk == null || !apk.isFile) return null
        if (verify(ctx, apk) != null) return null
        val uri = runCatching { FileProvider.getUriForFile(ctx, ctx.packageName + ".update", apk) }.getOrNull() ?: return null
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Abre o instalador do sistema com o APK pendente. Devolve false se não deu. */
    fun openSystemInstaller(ctx: Context): Boolean {
        val i = systemInstallIntent(ctx) ?: return false
        return runCatching { ctx.startActivity(i) }.isSuccess
    }

    /**
     * O instalador do Android recusou o pedido direto. Com o app na tela, abre o instalador do sistema uma vez;
     * fora dela, deixa uma notificação que abre esse instalador.
     */
    internal fun onDirectInstallRefused(ctx: Context, version: String) {
        val i = systemInstallIntent(ctx)
        if (i == null) { status.value = "O Android recusou a atualização para a versão $version. Toque em Procurar atualização agora para tentar de novo."; return }
        val first = fallbackOpened.add(version)
        if (first && NewPipe.visible && runCatching { ctx.startActivity(i) }.isSuccess) {
            status.value = "O Android recusou a instalação direta, então abri o instalador do sistema. Toque em Instalar para ir para a versão $version."
            return
        }
        status.value = "O Android recusou a instalação direta da versão $version. Toque em Abrir no instalador do Android."
        val tap = PendingIntent.getActivity(ctx, 77103, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notify(ctx, "Atualização do YouTube Favoritos pronta", "Toque para instalar a versão $version pelo instalador do Android.", tap)
    }

    private suspend fun download(ctx: Context, rel: Release): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "selfupdate").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "YouTubeFavoritos_${rel.version}.apk")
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
                    if (total > 0) { val p = (got * 100 / total).toInt(); if (p != lastPct) { lastPct = p; status.value = "Baixando a versão ${rel.version}: $p%" } }
                }
            } }
            if (total > 0 && got != total) error("arquivo incompleto")
            out
        } catch (e: Throwable) { out.delete(); throw e } finally { c.disconnect() }
    }

    internal fun certs(info: PackageInfo?): Set<String>? {
        val si = info?.signingInfo ?: return null
        val sigs = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        if (sigs.isNullOrEmpty()) return null
        return sigs.map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }

    /** Confere o APK baixado: mesmo pacote, versão maior e a mesma chave de assinatura deste app. Devolve o problema, ou null. */
    fun verify(ctx: Context, apk: File): String? {
        val pm = ctx.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val got = pm.getPackageArchiveInfo(apk.path, flags) ?: return "o arquivo baixado não é um APK válido."
        if (got.packageName != ctx.packageName) return "o arquivo é de outro app."
        val mine = pm.getPackageInfo(ctx.packageName, flags)
        if (got.longVersionCode <= mine.longVersionCode) return "o arquivo não é mais novo que o app instalado."
        val a = certs(got) ?: return "o arquivo não tem assinatura."
        val b = certs(mine) ?: return "não consegui ler a assinatura deste app."
        // Só o certificado atual de cada lado: tem que ser o mesmo.
        if (a.intersect(b).isEmpty()) return "a assinatura não é a mesma deste app. Pode ser um arquivo falso."
        return null
    }

    /** Entrega o APK ao instalador do Android. A resposta chega no [SelfUpdateReceiver]. */
    private fun install(ctx: Context, apk: File, version: String) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(apk.length())
            // Android 12+: atualizar a si mesmo pode ir sem perguntar depois da primeira vez.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sid = pi.createSession(params)
        try {
            pi.openSession(sid).use { s ->
                s.openWrite("YouTubeFavoritos.apk", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o) }; s.fsync(o) }
                val back = Intent(ctx, SelfUpdateReceiver::class.java).setPackage(ctx.packageName).putExtra("version", version)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                s.commit(PendingIntent.getBroadcast(ctx, sid, back, flags).intentSender)
            }
        } catch (e: Throwable) { runCatching { pi.abandonSession(sid) }; throw e }
    }

    private fun canNotify(ctx: Context) = !(Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)

    @android.annotation.SuppressLint("MissingPermission")
    fun notify(ctx: Context, title: String, text: String, tap: PendingIntent?) {
        if (!canNotify(ctx)) return
        val n = NotificationCompat.Builder(ctx, App.CH_APP).setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true).apply { if (tap != null) setContentIntent(tap) }.build()
        NotificationManagerCompat.from(ctx).notify(NOTIF_ID, n)
    }

    fun cancelNotification(ctx: Context) = NotificationManagerCompat.from(ctx).cancel(NOTIF_ID)

    /** Checagem diária, só no Wi-Fi (sem limite) e com bateria boa. Só age se a opção estiver ligada. */
    fun schedule(ctx: Context) {
        val c = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build()
        val req = PeriodicWorkRequestBuilder<SelfUpdateWorker>(java.time.Duration.ofHours(24)).setConstraints(c).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("app-update", ExistingPeriodicWorkPolicy.KEEP, req)
    }
}

class SelfUpdateWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val app = applicationContext as App
        if (!app.prefs.get().appAuto) return Result.success()
        runCatching { SelfUpdate.checkAndInstall(app, auto = true) }
        return Result.success()
    }
}

/** Resposta do instalador do Android para a atualização do próprio app. */
class SelfUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val version = i.getStringExtra("version") ?: ""
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val shown = NewPipe.visible && runCatching { ctx.startActivity(confirm) }.isSuccess
                if (shown) SelfUpdate.status.value = "Confirme a atualização para a versão $version na tela do Android."
                else {
                    SelfUpdate.status.value = "A versão $version está pronta. Toque na notificação para instalar."
                    val tap = PendingIntent.getActivity(ctx, 77102, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    SelfUpdate.notify(ctx, "Atualização do YouTube Favoritos pronta", "Toque para instalar a versão $version.", tap)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                SelfUpdate.cancelNotification(ctx)
                File(ctx.cacheDir, "selfupdate").listFiles()?.forEach { it.delete() }
                SelfUpdate.fallback.value = null
                SelfUpdate.status.value = "Atualizado para a versão $version."
                SelfUpdate.notify(ctx, "YouTube Favoritos atualizado", "Agora na versão $version.", null)
            }
            // Cancelada: pode ter sido você, ou o sistema do celular barrando o pedido direto (Xiaomi). Tenta o plano B.
            PackageInstaller.STATUS_FAILURE_ABORTED, PackageInstaller.STATUS_FAILURE_BLOCKED -> SelfUpdate.onDirectInstallRefused(ctx, version)
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> SelfUpdate.status.value =
                "O Android recusou a versão $version: a assinatura não bate com a do app instalado."
            PackageInstaller.STATUS_FAILURE_STORAGE -> SelfUpdate.status.value = "Sem espaço para instalar a atualização."
            else -> SelfUpdate.onDirectInstallRefused(ctx, version)
        }
    }
}
