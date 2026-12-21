package com.fotos.ytfav

import android.os.Bundle
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import java.util.concurrent.CopyOnWriteArraySet

/** Botões da notificação de mídia (também na tela bloqueada) e ações do painel do modo sono. */
@UnstableApi
object SleepNotif {
    const val PLUS = "sono_mais10"
    const val MINUS = "sono_menos10"
    const val OFF = "sono_desligar"
    const val ON = "sono_30"
    const val NEXT = "fila_proximo"
    const val PLUS5 = "sono_mais5"
    const val MINUS5 = "sono_menos5"
    const val PLUS30 = "sono_mais30"
    const val END = "sono_fim"
    const val PREV = "fila_anterior"
    const val BACK10 = "voltar_10"
    const val FWD10 = "avancar_10"
    private val all = listOf(PLUS, MINUS, OFF, ON, NEXT, PLUS5, MINUS5, PLUS30, END, PREV, BACK10, FWD10)

    fun withCommands(base: SessionCommands): SessionCommands =
        base.buildUpon().apply { all.forEach { add(SessionCommand(it, Bundle.EMPTY)) } }.build()

    /** Muda quando a notificação precisa ser redesenhada (a cada minuto com o timer ligado). */
    fun key(): String = "${SleepTimer.minutesLeft()}|${SleepTimer.atEnd}|${PlayerHolder.hasNext()}"

    /** Texto que vai no lugar do canal enquanto o timer está ligado. */
    fun line(): String? {
        val m = SleepTimer.minutesLeft() ?: return null
        val at = SleepTimer.endAt?.let { java.time.Instant.ofEpochMilli(it).atZone(ZONE).toLocalTime() } ?: return null
        return if (SleepTimer.atEnd) "☾ Modo sono · pausa no fim do vídeo ($m min)"
        else "☾ Modo sono · pausa em $m min (%02d:%02d)".format(at.hour, at.minute)
    }

    private fun custom(icon: Int, res: Int, name: String, action: String, slot: Int) =
        CommandButton.Builder(icon).setCustomIconResId(res).setDisplayName(name)
            .setSessionCommand(SessionCommand(action, Bundle.EMPTY)).setSlots(slot).build()

    private fun button(icon: Int, name: String, action: String, slot: Int) =
        CommandButton.Builder(icon).setDisplayName(name).setSessionCommand(SessionCommand(action, Bundle.EMPTY)).setSlots(slot).build()

    /**
     * Botões da notificação do vídeo: só controles de vídeo, com ou sem modo sono (os do sono ficam no painel
     * do timer). Anterior e próximo nas pontas, voltar e avançar 10 s ao lado, e o pausar/tocar no meio.
     */
    fun buttons(): List<CommandButton> = listOf(
        button(CommandButton.ICON_PREVIOUS, "Vídeo anterior", PREV, CommandButton.SLOT_BACK),
        button(CommandButton.ICON_NEXT, "Próximo vídeo", NEXT, CommandButton.SLOT_FORWARD),
        button(CommandButton.ICON_SKIP_BACK_10, "Voltar 10 s", BACK10, CommandButton.SLOT_OVERFLOW),
        button(CommandButton.ICON_SKIP_FORWARD_10, "Avançar 10 s", FWD10, CommandButton.SLOT_OVERFLOW),
    )

    fun handle(action: String) {
        when (action) {
            PLUS -> SleepTimer.add(10)
            MINUS -> SleepTimer.add(-10)
            PLUS5 -> SleepTimer.add(5)
            MINUS5 -> SleepTimer.add(-5)
            PLUS30 -> SleepTimer.add(30)
            END -> SleepTimer.untilEnd()
            OFF -> SleepTimer.cancel()
            ON -> SleepTimer.set(30)
            NEXT -> PlayerHolder.next()
            // Sem vídeo anterior na fila: volta ao começo deste.
            PREV -> if (PlayerHolder.hasPrevious()) PlayerHolder.previous() else PlayerHolder.servicePlayer?.seekTo(0)
            BACK10 -> PlayerHolder.servicePlayer?.seekBack()
            FWD10 -> PlayerHolder.servicePlayer?.seekForward()
        }
    }
}

/** Mostra o tempo do modo sono no lugar do nome do canal, na notificação e na tela bloqueada. */
@UnstableApi
class SleepAwarePlayer(p: Player) : ForwardingPlayer(p) {
    private val listeners = CopyOnWriteArraySet<Player.Listener>()
    override fun addListener(listener: Player.Listener) { listeners.add(listener); super.addListener(listener) }
    override fun removeListener(listener: Player.Listener) { listeners.remove(listener); super.removeListener(listener) }
    override fun getMediaMetadata(): MediaMetadata {
        val m = super.getMediaMetadata()
        val line = SleepNotif.line() ?: return m
        return m.buildUpon().setArtist(line).setSubtitle(line).build()
    }
    /** Avisa a sessão de que o texto mudou. */
    fun refresh() {
        val m = mediaMetadata
        val ev = Player.Events(FlagSet.Builder().add(Player.EVENT_MEDIA_METADATA_CHANGED).build())
        listeners.forEach { it.onMediaMetadataChanged(m); it.onEvents(this, ev) }
    }
}

/**
 * Painel do modo sono: uma segunda notificação, maior que a de mídia, só enquanto o timer está ligado.
 * A notificação de mídia do Android tem altura fixa; esta tem botões grandes (✕, −10, +10) e o tempo em destaque.
 */
@UnstableApi
object SleepPanel {
    private const val ID = 7701
    /** Canal com importância normal e sem som: os silenciosos o Android esconde da tela de bloqueio. */
    const val CH = "sono_bloqueio"
    const val OLD_CH = "sono"

    private fun pi(ctx: android.content.Context, action: String, code: Int) = android.app.PendingIntent.getBroadcast(ctx, code,
        android.content.Intent(ctx, SleepReceiver::class.java).setAction(action),
        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)

    private fun views(ctx: android.content.Context, layout: Int, m: Int, at: String): android.widget.RemoteViews =
        android.widget.RemoteViews(ctx.packageName, layout).apply {
            setTextViewText(R.id.left, "$m min")
            setOnClickPendingIntent(R.id.b_off, pi(ctx, SleepNotif.OFF, 1))
            setOnClickPendingIntent(R.id.b_minus, pi(ctx, SleepNotif.MINUS, 2))
            setOnClickPendingIntent(R.id.b_plus, pi(ctx, SleepNotif.PLUS, 3))
            if (layout == R.layout.notif_sleep) {
                setTextViewText(R.id.at, if (SleepTimer.atEnd) "pausa no fim do vídeo" else "pausa às $at")
                setOnClickPendingIntent(R.id.b_minus5, pi(ctx, SleepNotif.MINUS5, 4))
                setOnClickPendingIntent(R.id.b_plus5, pi(ctx, SleepNotif.PLUS5, 5))
                setOnClickPendingIntent(R.id.b_plus30, pi(ctx, SleepNotif.PLUS30, 6))
                setOnClickPendingIntent(R.id.b_end, pi(ctx, SleepNotif.END, 7))
                setTextViewText(R.id.b_end, if (SleepTimer.atEnd) "✓ Fim do vídeo" else "Fim do vídeo")
                setContentDescription(R.id.b_plus30, "Mais 30 minutos")
            }
            setContentDescription(R.id.b_off, "Desligar modo sono")
            setContentDescription(R.id.b_minus, "Menos 10 minutos")
            setContentDescription(R.id.b_plus, "Mais 10 minutos")
        }

    fun update(ctx: android.content.Context) {
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java) ?: return
        val m = SleepTimer.minutesLeft()
        val end = SleepTimer.endAt
        if (m == null || end == null) { nm.cancel(ID); return }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val t = java.time.Instant.ofEpochMilli(end).atZone(ZONE).toLocalTime()
        val at = "%02d:%02d".format(t.hour, t.minute)
        val open = android.app.PendingIntent.getActivity(ctx, 0, android.content.Intent(ctx, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP), android.app.PendingIntent.FLAG_IMMUTABLE)
        val n = androidx.core.app.NotificationCompat.Builder(ctx, CH)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Modo sono: $m min")
            .setContentText(if (SleepTimer.atEnd) "Pausa no fim do vídeo" else "Pausa às $at")
            .setStyle(androidx.core.app.NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(views(ctx, R.layout.notif_sleep_small, m, at))
            .setCustomBigContentView(views(ctx, R.layout.notif_sleep, m, at))
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_STATUS)
            .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .build()
        nm.notify(ID, n)
    }

    fun hide(ctx: android.content.Context) { ctx.getSystemService(android.app.NotificationManager::class.java)?.cancel(ID) }
}

/** Recebe os toques nos botões do painel do modo sono. */
@UnstableApi
class SleepReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: android.content.Context, intent: android.content.Intent) {
        SleepNotif.handle(intent.action ?: return)
        // O serviço de mídia percebe a mudança em até 1 s; o painel muda na hora.
        SleepPanel.update(ctx)
    }
}
