package com.aaproxy.ev

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import com.aaproxy.ev.core.NavMonitor
import com.aaproxy.ev.video.VideoOverlay
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Coordonne les alertes de sortie d'autoroute vers une borne :
 * 1. Bandeau clignotant incrusté sur l'écran voiture via [VideoOverlay]
 * 2. Annonce vocale TTS en français (paliers 2,5 km et 500 m)
 * 3. Notification prioritaire (heads-up)
 */
class ExitAlertManager(
    context: Context,
    private val visualEnabled: Boolean,
    private val voiceEnabled: Boolean
) : NavMonitor.Listener {

    companion object {
        private const val NOTIF_CHANNEL = "exit_alert"
        private const val NOTIF_ID = 2
    }

    private val appCtx = context.applicationContext
    val videoOverlay: VideoOverlay? = if (visualEnabled) VideoOverlay() else null

    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    private var lastSpokenUrgency: NavMonitor.Urgency = NavMonitor.Urgency.NONE
    private var lastSpokenStation: String = ""
    private var lastSpokenAtMs: Long = 0L

    private val demoExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "exit-demo").apply { isDaemon = true }
    }
    private var demoTask: ScheduledFuture<*>? = null

    init {
        ensureNotificationChannel()
        if (voiceEnabled) {
            runCatching {
                tts = TextToSpeech(appCtx) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.language = Locale.FRANCE
                        tts?.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        ttsReady = true
                    }
                }
            }
        }
    }

    override fun onExitAlert(alert: NavMonitor.ExitAlert) {
        videoOverlay?.setAlert(alert)
        if (!alert.isActive()) {
            lastSpokenUrgency = NavMonitor.Urgency.NONE
            lastSpokenStation = ""
            cancelNotification()
            return
        }

        val label = if (alert.urgency == NavMonitor.Urgency.EXIT_NOW) "SORTIE IMMÉDIATE" else "Sortie recharge"
        Journal.log("⚡ $label (${alert.distanceLabel}) : ${alert.stationName}"
                + if (alert.maxPowerKw > 0) " (${alert.maxPowerKw} kW)" else "")
        showNotification(alert)
        maybeSpeak(alert)
    }

    /** Déclenche une démonstration de 10 s (5 s pré-alerte orange + 5 s sortie urgente rouge/jaune). */
    fun triggerDemoAlert() {
        demoTask?.cancel(false)
        val pre = NavMonitor.ExitAlert(
            NavMonitor.Urgency.PRE_EXIT,
            NavMonitor.Side.RIGHT,
            1200,
            "1,2 km",
            "Ionity Aire d'autoroute",
            "Prendre la sortie à droite",
            150,
            3,
            4
        )
        val now = NavMonitor.ExitAlert(
            NavMonitor.Urgency.EXIT_NOW,
            NavMonitor.Side.RIGHT,
            350,
            "350 m",
            "Ionity Aire d'autoroute",
            "Sortir maintenant à droite",
            150,
            3,
            4
        )
        onExitAlert(pre)
        demoTask = demoExecutor.schedule({
            onExitAlert(now)
            demoTask = demoExecutor.schedule({
                onExitAlert(NavMonitor.INACTIVE)
            }, 5, TimeUnit.SECONDS)
        }, 5, TimeUnit.SECONDS)
    }

    private fun maybeSpeak(alert: NavMonitor.ExitAlert) {
        if (!voiceEnabled || !ttsReady) return
        val now = System.currentTimeMillis()
        val sameMilestone = alert.urgency == lastSpokenUrgency && alert.stationName == lastSpokenStation
        if (sameMilestone && now - lastSpokenAtMs < 30_000L) return
        lastSpokenUrgency = alert.urgency
        lastSpokenStation = alert.stationName
        lastSpokenAtMs = now

        val sideText = when (alert.side) {
            NavMonitor.Side.LEFT -> "à gauche"
            NavMonitor.Side.STRAIGHT -> "tout droit"
            NavMonitor.Side.RIGHT -> "à droite"
        }
        val powerText = if (alert.maxPowerKw > 0) ", ${alert.maxPowerKw} kilowatts" else ""
        val phrase = if (alert.urgency == NavMonitor.Urgency.EXIT_NOW) {
            "Attention, sortez maintenant $sideText pour la borne de recharge à ${alert.distanceLabel}$powerText."
        } else {
            "Borne de recharge à la prochaine sortie dans ${alert.distanceLabel}$powerText. Préparez-vous à sortir $sideText."
        }
        runCatching {
            tts?.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "ev-exit-${alert.urgency}")
        }
    }

    private fun ensureNotificationChannel() {
        runCatching {
            val nm = appCtx.getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(
                    NOTIF_CHANNEL,
                    "Alertes sortie recharge",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
    }

    private fun showNotification(alert: NavMonitor.ExitAlert) {
        runCatching {
            val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
            val title = if (alert.urgency == NavMonitor.Urgency.EXIT_NOW) {
                "⚡ SORTIR MAINTENANT (${alert.distanceLabel})"
            } else {
                "⚡ Sortie recharge dans ${alert.distanceLabel}"
            }
            val text = buildString {
                append(alert.stationName.ifBlank { "Borne de recharge" })
                if (alert.maxPowerKw > 0) append(" • ${alert.maxPowerKw} kW")
                if (alert.connectorCount > 0) append(" (${alert.availableCount}/${alert.connectorCount} libres)")
            }
            val n = Notification.Builder(appCtx, NOTIF_CHANNEL)
                .setSmallIcon(R.drawable.ic_bolt)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(Notification.CATEGORY_NAVIGATION)
                .setOnlyAlertOnce(false)
                .build()
            nm.notify(NOTIF_ID, n)
        }
    }

    private fun cancelNotification() {
        runCatching {
            appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        }
    }

    fun close() {
        demoTask?.cancel(false)
        demoExecutor.shutdownNow()
        videoOverlay?.close()
        cancelNotification()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        ttsReady = false
    }
}
