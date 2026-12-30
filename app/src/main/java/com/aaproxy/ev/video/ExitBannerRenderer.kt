package com.aaproxy.ev.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.aaproxy.ev.core.NavMonitor

/**
 * Dessine les deux états visuels (phase A / phase B) d'un bandeau clignotant haute visibilité
 * pour les sorties d'autoroute vers une borne de recharge, incrusté en haut de l'écran voiture.
 */
object ExitBannerRenderer {

    fun renderPair(alert: NavMonitor.ExitAlert, viewWidth: Int, viewHeight: Int): Pair<Bitmap, Bitmap> {
        val w = (viewWidth * 0.84f).toInt().coerceIn(480, viewWidth.coerceAtLeast(480))
        val h = (viewHeight * 0.19f).toInt().coerceIn(92, 170)
        return render(alert, w, h, flashOn = true) to render(alert, w, h, flashOn = false)
    }

    private fun render(alert: NavMonitor.ExitAlert, w: Int, h: Int, flashOn: Boolean): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val urgent = alert.urgency == NavMonitor.Urgency.EXIT_NOW
        val bgColor: Int
        val borderColor: Int
        val primaryText: Int
        val secondaryText: Int
        val badgeBg: Int
        val badgeText: Int

        if (urgent) {
            if (flashOn) {
                bgColor = Color.argb(245, 213, 0, 0)       // Rouge vif
                borderColor = Color.argb(255, 255, 234, 0) // Bordure jaune électrique
                primaryText = Color.WHITE
                secondaryText = Color.argb(255, 255, 245, 157)
                badgeBg = Color.argb(255, 255, 234, 0)
                badgeText = Color.BLACK
            } else {
                bgColor = Color.argb(245, 255, 214, 0)     // Jaune vif clignotant
                borderColor = Color.argb(255, 213, 0, 0)   // Bordure rouge
                primaryText = Color.BLACK
                secondaryText = Color.argb(255, 183, 28, 28)
                badgeBg = Color.argb(255, 213, 0, 0)
                badgeText = Color.WHITE
            }
        } else {
            if (flashOn) {
                bgColor = Color.argb(242, 245, 124, 0)     // Orange autoroute vif
                borderColor = Color.argb(255, 255, 241, 118)
                primaryText = Color.BLACK
                secondaryText = Color.argb(255, 33, 33, 33)
                badgeBg = Color.argb(255, 26, 26, 26)
                badgeText = Color.argb(255, 255, 214, 0)
            } else {
                bgColor = Color.argb(238, 24, 28, 36)      // Sombre contrasté
                borderColor = Color.argb(255, 255, 152, 0) // Bordure orange clignotante
                primaryText = Color.argb(255, 255, 214, 0)
                secondaryText = Color.WHITE
                badgeBg = Color.argb(255, 245, 124, 0)
                badgeText = Color.BLACK
            }
        }

        val stroke = (h * 0.065f).coerceIn(5f, 10f)
        val radius = h * 0.22f
        val rect = RectF(stroke / 2f, stroke / 2f, w - stroke / 2f, h - stroke / 2f)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = borderColor
            style = Paint.Style.STROKE
            strokeWidth = stroke
        }
        c.drawRoundRect(rect, radius, radius, bgPaint)
        c.drawRoundRect(rect, radius, radius, borderPaint)

        // Badge gauche : flèche de sortie + éclair
        val badgePad = h * 0.14f
        val badgeW = h * 1.15f
        val badgeRect = RectF(badgePad + stroke, badgePad, badgePad + stroke + badgeW, h - badgePad)
        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = badgeBg }
        c.drawRoundRect(badgeRect, radius * 0.7f, radius * 0.7f, badgePaint)

        val arrow = when (alert.side) {
            NavMonitor.Side.LEFT -> "↖"
            NavMonitor.Side.STRAIGHT -> "↑"
            NavMonitor.Side.RIGHT -> "↗"
        }
        val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = badgeText
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = h * 0.44f
            textAlign = Paint.Align.CENTER
        }
        val badgeFm = badgeTextPaint.fontMetrics
        val badgeCenterY = badgeRect.centerY() - (badgeFm.ascent + badgeFm.descent) / 2f
        c.drawText("⚡$arrow", badgeRect.centerX(), badgeCenterY, badgeTextPaint)

        // Textes principaux
        val textLeft = badgeRect.right + h * 0.18f
        val maxTextW = (w - textLeft - stroke - h * 0.16f).coerceAtLeast(100f)

        val sideHint = when (alert.side) {
            NavMonitor.Side.LEFT -> "À GAUCHE"
            NavMonitor.Side.STRAIGHT -> "TOUT DROIT"
            NavMonitor.Side.RIGHT -> "À DROITE"
        }
        val distPart = if (alert.distanceLabel.isNotEmpty()) " DANS ${alert.distanceLabel.uppercase()}" else ""
        val headline = if (urgent) {
            "SORTIR $sideHint MAINTENANT ($distPart)".replace("( ", "(")
        } else {
            "SORTIE BORNE$distPart • $sideHint"
        }

        val detailParts = mutableListOf<String>()
        if (alert.stationName.isNotEmpty()) detailParts += alert.stationName
        if (alert.maxPowerKw > 0) detailParts += "${alert.maxPowerKw} kW"
        if (alert.connectorCount > 0) detailParts += "${alert.availableCount}/${alert.connectorCount} libres"
        if (detailParts.isEmpty() && alert.instruction.isNotEmpty()) detailParts += alert.instruction
        val subtitle = detailParts.joinToString("  •  ").ifEmpty { "Aire / Station de recharge" }

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryText
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = fitTextSize(headline, maxTextW, h * 0.34f, h * 0.20f)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryText
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = fitTextSize(subtitle, maxTextW, h * 0.25f, h * 0.16f)
        }

        val titleY = h * 0.44f
        val subY = h * 0.80f
        c.drawText(ellipsize(headline, titlePaint, maxTextW), textLeft, titleY, titlePaint)
        c.drawText(ellipsize(subtitle, subPaint, maxTextW), textLeft, subY, subPaint)

        return bmp
    }

    private fun fitTextSize(text: String, maxW: Float, startPx: Float, minPx: Float): Float {
        val p = Paint().apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
        var sz = startPx
        while (sz > minPx) {
            p.textSize = sz
            if (p.measureText(text) <= maxW) return sz
            sz -= 2f
        }
        return minPx
    }

    private fun ellipsize(text: String, paint: Paint, maxW: Float): String {
        if (paint.measureText(text) <= maxW) return text
        var end = text.length
        while (end > 4 && paint.measureText(text, 0, end) + paint.measureText("…") > maxW) {
            end--
        }
        return text.substring(0, end.coerceAtLeast(1)) + "…"
    }
}
