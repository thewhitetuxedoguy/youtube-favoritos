package com.fotos.ytfav

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import androidx.room.withTransaction
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

val ZONE: ZoneId = ZoneId.of("America/Sao_Paulo")

object Scheduler {
    private const val REQ = 4242

    /** Atualização do yt-dlp uma vez por dia, só no Wi-Fi e com bateria boa, fora do caminho do toque. */
    fun scheduleYtUpdate(ctx: Context) {
        val c = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build()
        val req = PeriodicWorkRequestBuilder<YtUpdateWorker>(java.time.Duration.ofHours(24)).setConstraints(c).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("ytdlp-update", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun nextTime(times: List<String>, now: ZonedDateTime = ZonedDateTime.now(ZONE)): ZonedDateTime? {
        val parsed = times.mapNotNull { runCatching { LocalTime.parse(it) }.getOrNull() }.sorted()
        if (parsed.isEmpty()) return null
        for (d in 0..1) for (t in parsed) {
            val c = now.toLocalDate().plusDays(d.toLong()).atTime(t).atZone(ZONE)
            if (c.isAfter(now.plusSeconds(30))) return c
        }
        return null
    }

    suspend fun scheduleNext(ctx: Context) {
        val s = (ctx.applicationContext as App).prefs.get()
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(ctx, REQ, Intent(ctx, AlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        am.cancel(pi)
        val next = nextTime(s.times) ?: return
        val at = next.toInstant().toEpochMilli()
        if (s.exact && canExact(ctx)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        else am.setWindow(AlarmManager.RTC_WAKEUP, at, 10 * 60_000L, pi)
    }

    /** Resumo semanal: domingo no horário escolhido. */
    suspend fun scheduleWeekly(ctx: Context) {
        val s = (ctx.applicationContext as App).prefs.get()
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(ctx, REQ + 1, Intent(ctx, WeeklyReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        am.cancel(pi)
        if (!s.weekly) return
        val now = ZonedDateTime.now(ZONE)
        var t = now.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY)).withHour(s.weeklyHour).withMinute(0).withSecond(0).withNano(0)
        if (!t.isAfter(now.plusSeconds(30))) t = t.plusWeeks(1)
        am.setWindow(AlarmManager.RTC_WAKEUP, t.toInstant().toEpochMilli(), 15 * 60_000L, pi)
    }

    /** Canais VIP: checagem frequente só deles, com uma notificação por vídeo. */
    suspend fun syncVip(ctx: Context) {
        val app = ctx.applicationContext as App
        val s = app.prefs.get()
        val wm = WorkManager.getInstance(ctx)
        if (app.db.channels().vips().isEmpty()) { wm.cancelUniqueWork("vip"); return }
        val c = Constraints.Builder()
            .setRequiredNetworkType(if (s.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(s.skipLowBattery).build()
        val req = PeriodicWorkRequestBuilder<VipWorker>(java.time.Duration.ofMinutes(s.vipMinutes.toLong().coerceAtLeast(15)))
            .setConstraints(c).build()
        wm.enqueueUniquePeriodicWork("vip", ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    fun canExact(ctx: Context) = Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    fun enqueueCheck(ctx: Context, manual: Boolean, wifiOnly: Boolean, skipLow: Boolean) {
        val c = Constraints.Builder()
            .setRequiredNetworkType(if (wifiOnly && !manual) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(skipLow && !manual)
            .build()
        val req = OneTimeWorkRequestBuilder<CheckWorker>()
            .setConstraints(c)
            .setInputData(workDataOf("manual" to manual))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, java.time.Duration.ofMinutes(5))
            .apply { if (manual) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("check", ExistingWorkPolicy.KEEP, req)
    }

    /** Alguns canais não responderam: tenta só eles daqui a 15 min (e mais duas vezes, com espera maior). */
    suspend fun enqueueRetry(ctx: Context) {
        val s = (ctx.applicationContext as App).prefs.get()
        val c = Constraints.Builder()
            .setRequiredNetworkType(if (s.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(s.skipLowBattery).build()
        val req = OneTimeWorkRequestBuilder<RetryWorker>().setConstraints(c)
            .setInitialDelay(java.time.Duration.ofMinutes(15))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, java.time.Duration.ofMinutes(15)).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("check-retry", ExistingWorkPolicy.REPLACE, req)
    }
}

/** Lê de novo só os canais que falharam na última checagem. */
class RetryWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val ids = Checker.failed.value
        if (ids.isEmpty()) return Result.success()
        val r = Checker.run(applicationContext, only = ids)
        return if (r.errors > 0 && runAttemptCount < 2) Result.retry() else Result.success()
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pr = goAsync()
        val app = ctx.applicationContext as App
        app.scope.launch {
            try {
                val s = app.prefs.get()
                Scheduler.enqueueCheck(ctx, false, s.wifiOnly, s.skipLowBattery)
                Scheduler.scheduleNext(ctx)
            } finally { pr.finish() }
        }
    }
}

class WeeklyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pr = goAsync()
        val app = ctx.applicationContext as App
        app.scope.launch {
            try { Checker.weekly(ctx); Scheduler.scheduleWeekly(ctx) } finally { pr.finish() }
        }
    }
}

class VipWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val app = applicationContext as App
        val now = System.currentTimeMillis()
        val found = app.db.channels().vips().flatMap { ch -> runCatching { Checker.syncChannel(app, ch) }.getOrDefault(emptyList()).filter { ch.mutedUntil < now } }
        found.forEach { (v, ch) -> Checker.notifyOne(applicationContext, v, ch) }
        return Result.success()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pr = goAsync()
        val app = ctx.applicationContext as App
        app.scope.launch { try { Scheduler.scheduleNext(ctx); Scheduler.scheduleWeekly(ctx) } finally { pr.finish() } }
    }
}


class CheckWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val n = NotificationCompat.Builder(applicationContext, App.CH_WORK)
            .setSmallIcon(R.drawable.ic_notif).setContentTitle("Procurando vídeos novos").setSilent(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(7, n)
    }

    override suspend fun doWork(): Result {
        val r = Checker.run(applicationContext)
        if (r.failedAll && runAttemptCount < 3) return Result.retry()
        if (r.errors > 0 && !r.failedAll) Scheduler.enqueueRetry(applicationContext)
        return Result.success()
    }
}

object Checker {
    data class Outcome(val newVideos: List<Pair<Video, String>>, val errors: Int, val failedAll: Boolean)

    private fun store() = App.app.getSharedPreferences("checagem", Context.MODE_PRIVATE)
    /** Canais que não responderam na última checagem, para o aviso em Novidades e a nova tentativa. */
    val failed = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(store().getStringSet("falhas", null)?.toSet() ?: emptySet())

    /** [only]: lê só estes canais (nova tentativa dos que falharam). */
    suspend fun run(ctx: Context, only: Set<String>? = null): Outcome = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext as App
        val channels = app.db.channels().list().filter { only == null || it.id in only }
        val sem = Semaphore(4)
        val errors = AtomicInteger(0)
        val bad = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val found = coroutineScope {
            channels.map { ch ->
                async {
                    sem.withPermit {
                        try { syncChannel(app, ch) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Throwable) { android.util.Log.w("Checker", "canal ${ch.id} não respondeu", e); errors.incrementAndGet(); bad += ch.id; emptyList() }
                    }
                }
            }.awaitAll().flatten()
        }
        failed.value = bad.toSet()
        store().edit().putStringSet("falhas", bad.toSet()).apply()
        val vipIds = channels.filter { it.vip }.map { it.id }.toSet()
        // Canais silenciados: o vídeo entra nas Novidades, mas sem aviso.
        val muted = channels.filter { it.mutedUntil > System.currentTimeMillis() }.map { it.id }.toSet()
        val loud = found.filter { it.first.channelId !in muted }
        loud.filter { it.first.channelId in vipIds }.forEach { (v, ch) -> notifyOne(ctx, v, ch) }
        loud.filter { it.first.channelId !in vipIds }.takeIf { it.isNotEmpty() }?.let { notify(ctx, it) }
        app.scope.launch { Streams.prefetch(app, background = true) }
        Outcome(found, errors.get(), channels.isNotEmpty() && errors.get() == channels.size)
    }

    /** Busca um canal e guarda só o que for novo. Na primeira vez, o que tem mais de 2 dias entra como visto. */
    /** Uma checagem por canal de cada vez: a manual, a automática e a do VIP não avisam o mesmo vídeo duas vezes. */
    private val locks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    /** [full]: lê as listas por tipo mesmo que o RSS geral diga que não há nada novo. */
    suspend fun syncChannel(app: App, ch: Channel, full: Boolean = false): List<Pair<Video, String>> {
        val dao = app.db.videos()
        val now = System.currentTimeMillis()
        val st = store()
        // Os Shorts estavam escondidos (e sem leitura) e agora aparecem: os antigos entram como vistos.
        val shortsBack = ch.showShorts && st.getBoolean("semShorts:${ch.id}", false)
        // Uma vez por dia a leitura é completa, mesmo que o RSS geral diga que não há nada novo.
        val fullDue = now - st.getLong("completa:${ch.id}", 0) !in 0 until FULL_MS
        val nothingNew: suspend (List<FeedEntry>) -> Boolean = { entries ->
            val ids = entries.map { it.id }
            // O que você abriu pela pesquisa ainda não conta como do canal: precisa entrar nas Novidades.
            Youtube.nothingNew(entries, dao.presentAmong(ids).toSet() - dao.externalAmong(ch.id, ids).toSet(), ch.showShorts)
        }
        val r = Youtube.fetchChannel(ch.id, ch.showShorts, nothingNew.takeIf { !full && !fullDue })
        val found = locks.getOrPut(ch.id) { kotlinx.coroutines.sync.Mutex() }.withLock { saveEntries(app, ch, r.entries, shortsBack) }
        if (r.full) st.edit().putLong("completa:${ch.id}", now)
            .putBoolean("semShorts:${ch.id}", !ch.showShorts || (shortsBack && r.entries.none { it.second == VType.SHORT })).apply()
        return found
    }
    private const val FULL_MS = 20 * 3600_000L

    private suspend fun saveEntries(app: App, ch: Channel, entries: List<Pair<FeedEntry, Int>>, shortsBack: Boolean): List<Pair<Video, String>> {
        val dao = app.db.videos()
        val first = !dao.hasAny(ch.id)
        val cutoff = System.currentTimeMillis() - 2 * 86_400_000L
        val ids = entries.map { it.first.id }
        if (ids.isEmpty()) return emptyList()
        // Vídeos que você já tinha aberto pela pesquisa ou pela grade passam a contar como do canal seguido.
        // Com a data, o canal e o tipo do RSS, para entrar no lugar certo das Novidades.
        val adopted = dao.externalAmong(ch.id, ids).toHashSet()
        val news = ArrayList<Pair<Video, String>>()
        if (adopted.isNotEmpty()) {
            val before = dao.getMany(adopted.toList()).associateBy { it.id }
            app.db.withTransaction {
                entries.filter { it.first.id in adopted }.forEach { (e, t) -> dao.adoptFrom(e.id, ch.id, e.published, t, e.thumb) }
            }
            // Avisa como novo só se for recente e você ainda não viu nem começou a ver.
            if (!first) entries.filter { it.first.id in adopted }.forEach { (e, t) ->
                val b = before[e.id] ?: return@forEach
                if (!b.seen && b.watchedAt == 0L && b.positionMs == 0L && e.published >= cutoff && enabled(ch, t))
                    news += b.copy(channelId = ch.id, published = e.published, type = t, external = false) to ch.name
            }
        }
        val existing = dao.presentAmong(ids).toHashSet()
        val fresh = entries.filter { it.first.id !in existing }.map { (e, t) ->
            Video(e.id, ch.id, e.title, e.published, e.thumb, t,
                seen = (first || (shortsBack && t == VType.SHORT)) && e.published < cutoff)
        }
        if (fresh.isEmpty()) return news
        // Só avisa o que de fato entrou no banco.
        val rows = dao.insertNew(fresh)
        return news + fresh.filterIndexed { i, v -> rows.getOrNull(i) != -1L && !v.seen && !first && enabled(ch, v.type) }.map { it to ch.name }
    }

    fun enabled(ch: Channel, type: Int) = when (type) {
        VType.SHORT -> ch.showShorts; VType.LIVE -> ch.showLives; else -> ch.showVideos
    }

    private fun allowed(ctx: Context) = !(Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)

    fun openVideo(ctx: Context, id: String?, req: Int): PendingIntent = PendingIntent.getActivity(ctx, req,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).apply { if (id != null) putExtra("video", id) },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Canal VIP: uma notificação por vídeo, que abre direto nele. */
    fun notifyOne(ctx: Context, v: Video, ch: String) {
        if (!allowed(ctx)) return
        val n = NotificationCompat.Builder(ctx, App.CH_VIP)
            .setSmallIcon(R.drawable.ic_notif).setContentTitle(ch).setContentText(v.title)
            .setStyle(NotificationCompat.BigTextStyle().bigText(v.title))
            .setContentIntent(openVideo(ctx, v.id, v.id.hashCode())).setAutoCancel(true).build()
        NotificationManagerCompat.from(ctx).notify(v.id.hashCode(), n)
    }

    /** Resumo semanal: o que saiu nos seus canais e o que você assistiu. */
    suspend fun weekly(ctx: Context) {
        if (!allowed(ctx)) return
        val app = ctx.applicationContext as App
        val from = java.time.LocalDate.now(ZONE).minusDays(6)
        val released = app.db.videos().publishedSince(from.atStartOfDay(ZONE).toInstant().toEpochMilli())
        val watchedMs = app.db.stats().totalNow(from.toEpochDay())
        val watched = app.db.stats().videosNow(from.toEpochDay())
        val top = app.db.stats().topNow(from.toEpochDay()).firstOrNull()
        val text = buildString {
            append("$released vídeos saíram nos seus canais. Você assistiu $watched, em ${hm(watchedMs)}.")
            if (top?.name != null) append(" Mais assistido: ${top.name}.")
        }
        val n = NotificationCompat.Builder(ctx, App.CH_WEEK)
            .setSmallIcon(R.drawable.ic_notif).setContentTitle("Sua semana no YouTube Favoritos").setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(ctx, 3, Intent(ctx, MainActivity::class.java).putExtra("tab", "resumo").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true).build()
        NotificationManagerCompat.from(ctx).notify(2, n)
    }

    fun hm(ms: Long): String {
        val m = ms / 60_000
        return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
    }

    private fun notify(ctx: Context, list: List<Pair<Video, String>>) {
        if (!allowed(ctx)) return
        // Um vídeo: abre a tela dele. Vários: abre as Novidades.
        val open = if (list.size == 1) openVideo(ctx, list[0].first.id, 4)
            else PendingIntent.getActivity(ctx, 5, Intent(ctx, MainActivity::class.java).putExtra("tab", "novidades")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title = if (list.size == 1) "1 vídeo novo" else "${list.size} vídeos novos"
        val style = NotificationCompat.InboxStyle().setBigContentTitle(title)
        list.take(6).forEach { (v, ch) -> style.addLine("$ch: ${v.title}") }
        if (list.size > 6) style.setSummaryText("e mais ${list.size - 6}")
        val n = NotificationCompat.Builder(ctx, App.CH_NEW)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title)
            .setContentText(list.joinToString(" · ") { it.second }.take(120))
            .setStyle(style)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(ctx).notify(1, n)
    }
}
