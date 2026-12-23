package com.fotos.ytfav

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.room.Room
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class App : Application(), SingletonImageLoader.Factory {
    val db by lazy { Room.databaseBuilder(this, AppDb::class.java, "ytfav.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8).build() }
    val prefs by lazy { Prefs(this) }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        app = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_NEW, "Vídeos novos", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_DL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_WORK, "Checagem", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel(CH_VIP, "Canais VIP", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_WEEK, "Resumo semanal", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_UPD, "Atualização do NewPipe", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_APP, "Atualização do app", NotificationManager.IMPORTANCE_DEFAULT))
        nm.deleteNotificationChannel(SleepPanel.OLD_CH)
        nm.createNotificationChannel(NotificationChannel(SleepPanel.CH, "Modo sono", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Botões grandes para mudar ou desligar o modo sono, também na tela bloqueada"
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC; setShowBadge(false)
            setSound(null, null); enableVibration(false); enableLights(false)
        })
        scope.launch { Scheduler.scheduleNext(this@App); Scheduler.scheduleWeekly(this@App); Scheduler.syncVip(this@App) }
        // O yt-dlp não é mais iniciado aqui: as checagens de canais só leem RSS e não precisam dele.
        Scheduler.scheduleYtUpdate(this)
        NewPipe.init(this)
        SelfUpdate.schedule(this)
        // ffmpeg ou Python que ficaram rodando sozinhos de uma vez anterior: encerra.
        scope.launch(Dispatchers.IO) { runCatching { Procs.killOrphans() } }
    }

    /**
     * Imagens na memória: 48 MB, umas 140 miniaturas. Sem isso o limite seria 20% da memória grande que o app pede para o
     * vídeo (uns 100 MB), e o Android fecharia o app mais cedo em segundo plano.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .memoryCache { MemoryCache.Builder().maxSizeBytes(48L * 1024 * 1024).build() }
        .build()

    private val initLock = Mutex()
    @Volatile var ytReady = false; private set

    /**
     * Inicia Python + yt-dlp uma vez. Só isso fica no caminho do toque: a atualização diária roda
     * num trabalho separado (Wi-Fi) e o FFmpeg só é iniciado quando um download começa.
     */
    suspend fun ensureYtDlp() {
        // Já pronto: segue direto, sem esperar uma atualização do yt-dlp que esteja rodando em segundo plano.
        if (ytReady) return
        initLock.withLock { initOnce() }
    }

    private suspend fun initOnce() {
        if (ytReady) return
        withContext(Dispatchers.IO) {
            YoutubeDL.getInstance().init(this@App)
            YtDir.prepare(this@App)
        }
        ytReady = true
    }

    private val ffLock = Mutex()
    @Volatile private var ffReady = false
    /** FFmpeg: só para downloads (juntar vídeo e áudio, cortar o SponsorBlock). */
    suspend fun ensureFfmpeg() { ensureYtDlp(); ffLock.withLock { if (!ffReady) { withContext(Dispatchers.IO) { FFmpeg.getInstance().init(this@App) }; ffReady = true } } }

    /** Botão "Atualizar yt-dlp": atualiza na hora e prepara a pasta de novo. */
    suspend fun manualYtUpdate(): YoutubeDL.UpdateStatus? {
        ensureYtDlp()
        return initLock.withLock { withContext(Dispatchers.IO) {
            YtServer.stop("atualizando o yt-dlp")
            val st = YoutubeDL.getInstance().updateYoutubeDL(this@App, YoutubeDL.UpdateChannel.STABLE)
            ytPrefs.edit().putLong("updatedAt", System.currentTimeMillis()).apply()
            YtDir.prepare(this@App); YtServer.stop("yt-dlp atualizado"); st
        } }
    }

    /** Atualização diária, chamada pelo trabalho em segundo plano. */
    suspend fun dailyYtUpdate() { ensureYtDlp(); initLock.withLock { withContext(Dispatchers.IO) { updateNow(20 * 3600_000L) } } }

    private val ytPrefs get() = getSharedPreferences("ytdlp", MODE_PRIVATE)

    /** Atualiza o yt-dlp se a última atualização tiver mais de [maxAgeMs]. Nunca falha: sem internet, segue com o atual. */
    private fun updateNow(maxAgeMs: Long): Boolean {
        val lastAt = ytPrefs.getLong("updatedAt", 0)
        if (System.currentTimeMillis() - lastAt < maxAgeMs) return false
        return runCatching {
            YtServer.stop("atualizando o yt-dlp")
            val st = com.yausername.youtubedl_android.YoutubeDL.getInstance().updateYoutubeDL(this, com.yausername.youtubedl_android.YoutubeDL.UpdateChannel.STABLE)
            ytPrefs.edit().putLong("updatedAt", System.currentTimeMillis()).apply()
            // A atualização grava o arquivo compactado de novo: descompacta outra vez.
            YtDir.prepare(this)
            // O Python aberto ainda tem a versão antiga carregada: o próximo vídeo abre um novo.
            YtServer.stop("yt-dlp atualizado")
            st == com.yausername.youtubedl_android.YoutubeDL.UpdateStatus.DONE
        }.getOrDefault(false)
    }

    /** Depois de um 403: atualiza o yt-dlp (no máximo uma vez por hora). Devolve true se mudou de versão. */
    suspend fun updateYtDlpAfterError(): Boolean { ensureYtDlp(); return initLock.withLock { withContext(Dispatchers.IO) { updateNow(3600_000L) } } }

    /** Com pouca memória, fecha o Python aberto; o próximo vídeo abre outro. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_BACKGROUND) YtServer.stop("pouca memória")
    }

    fun ytVersion(): String? = runCatching { com.yausername.youtubedl_android.YoutubeDL.getInstance().version(this) }.getOrNull()

    companion object {
        lateinit var app: App
        const val CH_NEW = "novos"
        const val CH_DL = "downloads"
        const val CH_WORK = "checagem"
        const val CH_VIP = "vip"
        const val CH_WEEK = "semanal"
        const val CH_UPD = "newpipe"
        const val CH_APP = "app-update"
    }
}
