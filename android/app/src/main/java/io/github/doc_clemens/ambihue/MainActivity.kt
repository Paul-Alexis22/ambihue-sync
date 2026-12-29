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
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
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
 * TV screen: QR code setup + status display, with optional D-pad quick actions
 * (Pause/Resume, cycle preset, regenerate QR code) once pairing is ready.
 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var pill: TextView
    private lateinit var actionsRow: LinearLayout
    private lateinit var btnToggle: TextView
    private lateinit var btnPreset: TextView
    private lateinit var btnRotate: TextView
    private lateinit var url: TextView
    private lateinit var qr: ImageView
    private lateinit var gradientView: GradientView
    private var shownUrl: String? = null
    @Volatile private var cachedIp: String? = null
    @Volatile private var cachedIpAtMs: Long = 0L
    @Volatile private var ipRefreshing = false
    private var rotateConfirmUntilMs: Long = 0L
    private var actionsFocusedOnce = false
    private val ui = Handler(Looper.getMainLooper())
    private val bg = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ambihue-ui-bg").apply { isDaemon = true }
    }
    private val t = Net::t

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1000)
        }
    }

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
        btnToggle = actionButton(::dp).apply {
            setOnClickListener {
                prefs.toggleMode()
                SyncService.poke()
                refresh()
            }
        }
        btnPreset = actionButton(::dp).apply {
            setOnClickListener {
                Presets.cyclePreset(prefs)
                refresh()
            }
        }
        btnRotate = actionButton(::dp).apply {
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (now < rotateConfirmUntilMs) {
                    rotateConfirmUntilMs = 0L
                    prefs.rotateWebToken()
                } else {
                    rotateConfirmUntilMs = now + ROTATE_CONFIRM_MS
                }
                refresh()
            }
        }
        actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, dp(18), 0, 0)
            addView(btnToggle, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(12) })
            addView(btnPreset, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(12) })
            addView(btnRotate, LinearLayout.LayoutParams(-2, -2))
        }
        url = text(15f, Color.argb(170, 255, 255, 255)).apply { setPadding(0, dp(24), 0, 0) }

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(18f, Color.argb(190, 255, 255, 255)).apply { text = getString(R.string.app_name); letterSpacing = 0.08f; setPadding(0, 0, 0, dp(10)) })
            addView(title); addView(subtitle)
            addView(FrameLayout(this@MainActivity).apply { setPadding(0, dp(28), 0, 0); addView(pill, FrameLayout.LayoutParams(-2, -2)) })
            addView(actionsRow)
            addView(url)
        }

        qr = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val card = FrameLayout(this).apply {
            setPadding(dp(22), dp(22), dp(22), dp(22))
            background = GradientDrawable().apply { cornerRadius = dp(32).toFloat(); setColor(Color.WHITE) }
            addView(qr, FrameLayout.LayoutParams(dp(260), dp(260)))
        }
        // soft shadow drawn around the card (elevation shadows looked clipped on the TV)
        val shadowed = SoftShadowFrame(this, radius = dp(32).toFloat(), blur = dp(28).toFloat(), dy = dp(10).toFloat()).apply {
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

        gradientView = GradientView(this)
        setContentView(FrameLayout(this).apply {
            addView(gradientView, FrameLayout.LayoutParams(-1, -1))
            addView(row, FrameLayout.LayoutParams(-1, -1))
        })
    }

    private fun actionButton(dp: (Int) -> Int): TextView {
        val focused = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.argb(115, 255, 255, 255))
            setStroke(dp(2), Color.WHITE)
        }
        val normal = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.argb(42, 255, 255, 255))
            setStroke(dp(1), Color.argb(70, 255, 255, 255))
        }
        val bg = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
        return TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = bg
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setOnFocusChangeListener { v, hasFocus ->
                val s = if (hasFocus) 1.05f else 1.0f
                v.animate().scaleX(s).scaleY(s).setDuration(120L).start()
            }
        }
    }

    private fun text(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(color)
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        gradientView.resumeAnim()
        ui.removeCallbacks(refreshRunnable)
        ui.post(refreshRunnable)
    }

    override fun onPause() {
        visible = false
        rotateConfirmUntilMs = 0L
        ui.removeCallbacks(refreshRunnable)
        gradientView.pauseAnim()
        super.onPause()
    }

    private fun refreshIpAsyncIfNeeded() {
        val now = SystemClock.elapsedRealtime()
        if (ipRefreshing || (cachedIp != null && now - cachedIpAtMs < 5000L)) return
        ipRefreshing = true
        runCatching {
            bg.execute {
                val ip = WebConfig.localIp()
                cachedIp = ip
                cachedIpAtMs = SystemClock.elapsedRealtime()
                ipRefreshing = false
                if (visible) ui.post { if (!isDestroyed) refresh() }
            }
        }.onFailure { ipRefreshing = false }
    }

    private fun setupUrlCached(): String? {
        refreshIpAsyncIfNeeded()
        return cachedIp?.let { "http://$it:${WebConfig.PORT}/#t=${prefs.webToken}" }
    }

    private fun renderQrAsync(targetUrl: String) {
        runCatching {
            bg.execute {
                val bmp = qrBitmap(targetUrl, 520)
                ui.post {
                    if (!isDestroyed && shownUrl == targetUrl) {
                        qr.setImageBitmap(bmp)
                    } else {
                        bmp.recycle()
                    }
                }
            }
        }
    }

    private fun refresh() {
        val u = setupUrlCached()
        if (u != shownUrl) {
            shownUrl = u
            if (u != null) renderQrAsync(u) else qr.setImageDrawable(null)
            url.text = u?.substringBefore("/#") ?: ""
        }
        if (u == null) {
            title.text = t("Pas de réseau", "No network")
            subtitle.text = t("Connectez le téléviseur au Wi-Fi ou par câble Ethernet.", "Connect the TV to your Wi-Fi or LAN.")
            pill.visibility = View.GONE
            actionsRow.visibility = View.GONE
            actionsFocusedOnce = false
            rotateConfirmUntilMs = 0L
            return
        }
        if (!prefs.ready) {
            title.text = t("Bienvenue", "Welcome")
            subtitle.text = t("Scannez le QR code avec votre téléphone\npour démarrer la configuration.", "Scan the QR code with your phone\nto start the setup.")
            pill.visibility = View.GONE
            actionsRow.visibility = View.GONE
            actionsFocusedOnce = false
            rotateConfirmUntilMs = 0L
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
        val wasHidden = actionsRow.visibility != View.VISIBLE
        actionsRow.visibility = View.VISIBLE
        btnToggle.text = if (prefs.mode == "off") {
            "▶  " + t("Reprendre", "Resume")
        } else {
            "⏸  " + t("Pause", "Pause")
        }
        val customPresets = prefs.customPresets
        val activePresetId = prefs.activePreset?.let { id ->
            val p = Presets.find(id, customPresets)
            if (p != null && Presets.matchesPrefs(p, prefs)) p else null
        }
        val presetText = if (activePresetId != null) {
            t("✦  ${activePresetId.nameFr}", "✦  ${activePresetId.nameEn}")
        } else {
            t("✦  Personnalisé", "✦  Custom")
        }
        btnPreset.text = presetText
        val now = SystemClock.elapsedRealtime()
        if (now >= rotateConfirmUntilMs) rotateConfirmUntilMs = 0L
        btnRotate.text = if (rotateConfirmUntilMs > 0L) {
            "!  " + t("Confirmer ?", "Confirm?")
        } else {
            "↻  " + t("Nouveau QR", "New QR")
        }
        if (wasHidden && !actionsFocusedOnce) {
            actionsFocusedOnce = true
            btnToggle.requestFocus()
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        bg.shutdownNow()
        if (::qr.isInitialized) qr.setImageDrawable(null)
        super.onDestroy()
    }

    companion object {
        private const val ROTATE_CONFIRM_MS = 5000L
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
            val w = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            val rect = RectF()
            fun finder(x: Int, y: Int) = (x < 7 && y < 7) || (x >= n - 7 && y < 7) || (x < 7 && y >= n - 7)
            for (y in 0 until n) for (x in 0 until n) {
                if (!m[x, y] || finder(x, y)) continue
                c.drawCircle((x + .5f) * cell, (y + .5f) * cell, cell * 0.46f, p)
            }
            for ((fx, fy) in listOf(0 to 0, n - 7 to 0, 0 to n - 7)) {
                val left = fx * cell; val top = fy * cell; val right = (fx + 7) * cell; val bottom = (fy + 7) * cell
                rect.set(left, top, right, bottom)
                c.drawRoundRect(rect, cell * 2.2f, cell * 2.2f, p)
                rect.set(left + cell, top + cell, right - cell, bottom - cell)
                c.drawRoundRect(rect, cell * 1.6f, cell * 1.6f, w)
                rect.set(left + 2 * cell, top + 2 * cell, right - 2 * cell, bottom - 2 * cell)
                c.drawRoundRect(rect, cell * 1.1f, cell * 1.1f, p)
            }
            return bmp
        }
    }
}

/** Soft, slowly drifting gradient background with zero per-frame allocations. */
class GradientView @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(ctx, attrs, defStyleAttr) {
    private var phase = 0f
    private val baseColors = intArrayOf(Color.rgb(32, 33, 84), Color.rgb(74, 42, 120), Color.rgb(18, 70, 110))
    private val blobColors = intArrayOf(
        Color.argb(150, 255, 110, 90),
        Color.argb(140, 60, 160, 255),
        Color.argb(110, 170, 90, 255),
    )
    private val blobRadii = FloatArray(3)
    private val base = Paint()
    private val blobPaints = Array(3) { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val anim = ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
        duration = 40_000; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    fun resumeAnim() {
        if (!anim.isStarted) anim.start() else if (anim.isPaused) anim.resume()
    }

    fun pauseAnim() {
        if (anim.isStarted && !anim.isPaused) anim.pause()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); resumeAnim() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        base.shader = LinearGradient(0f, 0f, wf, hf, baseColors, null, Shader.TileMode.CLAMP)
        blobRadii[0] = wf * 0.55f
        blobRadii[1] = wf * 0.50f
        blobRadii[2] = wf * 0.40f
        for (i in 0..2) {
            blobPaints[i].shader = RadialGradient(0f, 0f, blobRadii[i], blobColors[i], Color.TRANSPARENT, Shader.TileMode.CLAMP)
        }
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        c.drawRect(0f, 0f, w, h, base)
        drawBlob(c, w * (0.25f + 0.08f * cos(phase)), h * (0.30f + 0.10f * sin(phase)), 0)
        drawBlob(c, w * (0.80f + 0.06f * sin(phase * 2)), h * (0.75f + 0.08f * cos(phase)), 1)
        drawBlob(c, w * (0.60f + 0.10f * cos(phase + 2)), h * (0.15f + 0.06f * sin(phase + 1)), 2)
    }

    private fun drawBlob(c: Canvas, x: Float, y: Float, idx: Int) {
        val save = c.save()
        c.translate(x, y)
        c.drawCircle(0f, 0f, blobRadii[idx], blobPaints[idx])
        c.restoreToCount(save)
    }
}

/** Frame that paints a soft, blurred shadow under its first child (a rounded card). */
class SoftShadowFrame @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    private val radius: Float = 0f,
    private val blur: Float = 0f,
    private val dy: Float = 0f,
) : FrameLayout(ctx, attrs, defStyleAttr) {
    private val shadowRect = RectF()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 0, 0, 30)
        if (blur > 0f) {
            maskFilter = android.graphics.BlurMaskFilter(blur, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
    }
    init { setWillNotDraw(false); setLayerType(LAYER_TYPE_SOFTWARE, null); clipChildren = false; clipToPadding = false }

    override fun onDraw(c: Canvas) {
        val ch = getChildAt(0) ?: return
        shadowRect.set(ch.left.toFloat(), ch.top + dy, ch.right.toFloat(), ch.bottom + dy)
        c.drawRoundRect(shadowRect, radius, radius, p)
    }
}
