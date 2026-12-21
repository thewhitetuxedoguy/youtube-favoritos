package com.fotos.ytfav

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/**
 * Gestos no player: dois toques na esquerda voltam 10 s, na direita avançam 10 s;
 * deslizar para cima ou para baixo na direita muda o volume, na esquerda o brilho.
 * Um toque continua mostrando e escondendo os controles.
 */
@OptIn(UnstableApi::class)
@SuppressLint("ClickableViewAccessibility")
fun attachGestures(pv: PlayerView, act: Activity, enabled: () -> Boolean, hint: (String?) -> Unit) {
    val am = act.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    var mode = 0 // 0 nada, 1 volume, 2 brilho
    var startVal = 0f
    var startY = 0f
    val hide = Runnable { hint(null) }
    fun flash(t: String) { pv.removeCallbacks(hide); hint(t); pv.postDelayed(hide, 900) }

    val gd = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { mode = 0; return true }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (pv.isControllerFullyVisible) pv.hideController() else pv.showController(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val p = pv.player ?: return true
            val w = pv.width.toFloat()
            when {
                e.x < w * 0.4f -> { p.seekTo((p.currentPosition - 10_000).coerceAtLeast(0)); flash("« 10 s") }
                e.x > w * 0.6f -> { val d = p.duration; p.seekTo(if (d > 0) minOf(d - 500, p.currentPosition + 10_000) else p.currentPosition + 10_000); flash("10 s »") }
                else -> { if (p.isPlaying) p.pause() else p.play() }
            }
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            val s = e1 ?: return false
            if (mode == 0) {
                if (abs(e2.y - s.y) < 24 || abs(e2.y - s.y) < abs(e2.x - s.x)) return false
                // Perto das bordas de cima e de baixo ficam a barra do sistema e a barra de tempo.
                if (s.y < pv.height * 0.12f || s.y > pv.height * 0.82f) return false
                startY = e2.y
                if (s.x > pv.width / 2f) { mode = 1; startVal = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVol }
                else {
                    mode = 2
                    val b = act.window.attributes.screenBrightness
                    startVal = if (b >= 0) b else runCatching { android.provider.Settings.System.getInt(act.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(0.5f)
                }
            }
            val frac = (startY - e2.y) / (pv.height * 0.7f)
            val v = (startVal + frac).coerceIn(0f, 1f)
            if (mode == 1) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(v * maxVol), 0)
                flash("Volume ${Math.round(v * 100)}%")
            } else if (mode == 2) {
                val lp = act.window.attributes; lp.screenBrightness = v.coerceAtLeast(0.02f); act.window.attributes = lp
                flash("Brilho ${Math.round(v * 100)}%")
            }
            return true
        }
    })
    gd.setIsLongpressEnabled(false)
    pv.setOnTouchListener { _, ev -> if (!enabled()) false else gd.onTouchEvent(ev) || ev.actionMasked == MotionEvent.ACTION_UP }
}

/** Ao sair do player, o brilho volta a seguir o do celular. */
fun resetBrightness(act: Activity) {
    val lp = act.window.attributes
    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    act.window.attributes = lp
}
