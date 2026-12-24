package io.github.doc_clemens.ambihue

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlin.math.cos
import kotlin.math.sin

/**
 * TV screen: display only. A QR code leads to the phone web app, where setup and all settings happen.
 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var pill: TextView
    private lateinit var url: TextView
    private lateinit var qr: ImageView
    private var shownUrl: String? = null
    private val ui = Handler(Looper.getMainLooper())
    private val t = Net::t

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        SyncService.start(this)

        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        title = text(54f, Color.WHITE, bold = true)
        subtitle = text(24f, Color.argb(225, 255, 255, 255)).apply { setPadding(0, dp(12), 0, 0); setLineSpacing(0f, 1.15f) }
        pill = text(17f, Color.WHITE).apply {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(Color.argb(60, 255, 255, 255)) }
        }
        url = text(15f, Color.argb(170, 255, 255, 255)).apply { setPadding(0, dp(28), 0, 0) }

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(18f, Color.argb(190, 255, 255, 255)).apply { text = getString(R.string.app_name); letterSpacing = 0.08f; setPadding(0, 0, 0, dp(10)) })
            addView(title); addView(subtitle)
            addView(FrameLayout(this@MainActivity).apply { setPadding(0, dp(28), 0, 0); addView(pill, FrameLayout.LayoutParams(-2, -2)) })
            addView(url)
        }

        qr = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val card = FrameLayout(this).apply {
            setPadding(dp(22), dp(22), dp(22), dp(22))
            background = GradientDrawable().apply { cornerRadius = dp(32).toFloat(); setColor(Color.WHITE) }
            addView(qr, FrameLayout.LayoutParams(dp(260), dp(260)))
        }
        // soft shadow drawn around the card (elevation shadows looked clipped on the TV)
        val shadowed = SoftShadowFrame(this, dp(32).toFloat(), dp(28).toFloat(), dp(10).toFloat()).apply {
            setPadding(dp(48), dp(48), dp(48), dp(48))
            addView(card, FrameLayout.LayoutParams(-2, -2))
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(96), 0, dp(48), 0)
            addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            addView(shadowed, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(16) })
        }

        setContentView(FrameLayout(this).apply {
            addView(GradientView(this@MainActivity), FrameLayout.LayoutParams(-1, -1))
            addView(row, FrameLayout.LayoutParams(-1, -1))
        })
        ui.post(object : Runnable { override fun run() { refresh(); ui.postDelayed(this, 1000) } })
    }

    private fun text(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(color)
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    override fun onResume() { super.onResume(); visible = true }
    override fun onPause() { visible = false; super.onPause() }

    private fun refresh() {
        val u = WebConfig.setupUrl(this, prefs)
        if (u != shownUrl) {
            shownUrl = u
            if (u != null) qr.setImageBitmap(qrBitmap(u, 520)) else qr.setImageDrawable(null)
            url.text = u?.substringBefore("/?") ?: ""
        }
        if (u == null) {
            title.text = t("Pas de réseau", "No network")
            subtitle.text = t("Connectez le téléviseur au Wi-Fi ou par câble Ethernet.", "Connect the TV to your Wi-Fi or LAN.")
            pill.visibility = View.GONE
            return
        }
        if (!prefs.ready) {
            title.text = t("Bienvenue", "Welcome")
            subtitle.text = t("Scannez le QR code avec votre téléphone\npour démarrer la configuration.", "Scan the QR code with your phone\nto start the setup.")
            pill.visibility = View.GONE
            return
        }
        title.text = t("Tout est prêt", "All set")
        subtitle.text = t("Scannez le QR code pour\nmodifier les réglages.", "Scan the QR code to\nchange the settings.")
        pill.visibility = View.VISIBLE
        pill.text = when {
            prefs.mode == "off" -> "○  " + t("Désactivé", "Turned off")
            SyncService.status.get() == SyncService.Status.SYNCING -> "●  " + t("Actif – Hue suit l'Ambilight", "Active – Hue follows Ambilight")
            SyncService.status.get() == SyncService.Status.ERROR -> "!  " + SyncService.lastError.get().take(60)
            else -> "○  " + t("Prêt – en attente d'Ambilight", "Ready – waiting for Ambilight")
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        @Volatile var visible = false

        /** QR code with round dots and rounded finder patterns. */
        fun qrBitmap(text: String, size: Int): Bitmap {
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0,
                mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
            val n = m.width
            val cell = size.toFloat() / n
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(24, 24, 32) }
            fun finder(x: Int, y: Int) = (x < 7 && y < 7) || (x >= n - 7 && y < 7) || (x < 7 && y >= n - 7)
            for (y in 0 until n) for (x in 0 until n) {
                if (!m[x, y] || finder(x, y)) continue
                c.drawCircle((x + .5f) * cell, (y + .5f) * cell, cell * 0.46f, p)
            }
            for ((fx, fy) in listOf(0 to 0, n - 7 to 0, 0 to n - 7)) {
                val o = RectF(fx * cell, fy * cell, (fx + 7) * cell, (fy + 7) * cell)
                c.drawRoundRect(o, cell * 2.2f, cell * 2.2f, p)
                val w = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
                c.drawRoundRect(RectF(o.left + cell, o.top + cell, o.right - cell, o.bottom - cell), cell * 1.6f, cell * 1.6f, w)
                c.drawRoundRect(RectF(o.left + 2 * cell, o.top + 2 * cell, o.right - 2 * cell, o.bottom - 2 * cell), cell * 1.1f, cell * 1.1f, p)
            }
            return bmp
        }
    }
}

/** Soft, slowly drifting gradient background. */
class GradientView(ctx: Context) : View(ctx) {
    private var phase = 0f
    private val base = Paint()
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val anim = ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
        duration = 40_000; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        base.shader = LinearGradient(0f, 0f, w, h, intArrayOf(Color.rgb(32, 33, 84), Color.rgb(74, 42, 120), Color.rgb(18, 70, 110)), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, base)
        blob(c, w * (0.25f + 0.08f * cos(phase)), h * (0.30f + 0.10f * sin(phase)), w * 0.55f, Color.argb(150, 255, 110, 90))
        blob(c, w * (0.80f + 0.06f * sin(phase * 2)), h * (0.75f + 0.08f * cos(phase)), w * 0.50f, Color.argb(140, 60, 160, 255))
        blob(c, w * (0.60f + 0.10f * cos(phase + 2)), h * (0.15f + 0.06f * sin(phase + 1)), w * 0.40f, Color.argb(110, 170, 90, 255))
    }

    private fun blob(c: Canvas, x: Float, y: Float, r: Float, color: Int) {
        glow.shader = RadialGradient(x, y, r, color, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        c.drawCircle(x, y, r, glow)
    }
}

/** Frame that paints a soft, blurred shadow under its first child (a rounded card). */
class SoftShadowFrame(ctx: Context, private val radius: Float, private val blur: Float, private val dy: Float) : FrameLayout(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 0, 0, 30)
        maskFilter = android.graphics.BlurMaskFilter(blur, android.graphics.BlurMaskFilter.Blur.NORMAL)
    }
    init { setWillNotDraw(false); setLayerType(LAYER_TYPE_SOFTWARE, null); clipChildren = false; clipToPadding = false }

    override fun onDraw(c: Canvas) {
        val ch = getChildAt(0) ?: return
        c.drawRoundRect(RectF(ch.left.toFloat(), ch.top + dy, ch.right.toFloat(), ch.bottom + dy), radius, radius, p)
    }
}
