package com.kuldeep.kddaily

import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * KD Daily design system — Material 3 inspired, programmatic (zero dependencies).
 *
 * Palette: indigo primary + teal secondary on neutral surfaces, light and dark.
 * Type scale: display 32 / headline 24 / title 20-17 / body 15 / label 13-12.
 * Spacing: 8dp grid (4/8/12/16/24). Shape: cards 16dp, buttons full-round,
 * inputs 12dp, chips full-round.
 */
object Theme {
    fun night(ctx: Context): Boolean {
        when (ctx.getSharedPreferences("kd", Context.MODE_PRIVATE).getString("theme", "system")) {
            "dark" -> return true
            "light" -> return false
        }
        return (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun c(hex: String) = Color.parseColor(hex)

    fun bg(ctx: Context) = if (night(ctx)) c("#111118") else c("#F6F6FA")
    fun card(ctx: Context) = if (night(ctx)) c("#1D1D27") else Color.WHITE
    fun surfaceVariant(ctx: Context) = if (night(ctx)) c("#282836") else c("#ECEAF6")
    fun text(ctx: Context) = if (night(ctx)) c("#F2F0FA") else c("#1B1B22")
    fun sub(ctx: Context) = if (night(ctx)) c("#B3B1C6") else c("#5E5C70")
    fun outline(ctx: Context) = if (night(ctx)) c("#38384A") else c("#DDDAEC")
    fun primary(ctx: Context) = if (night(ctx)) c("#C6BEFF") else c("#5546C8")
    fun onPrimary(ctx: Context) = if (night(ctx)) c("#2A1E6E") else Color.WHITE
    fun primaryContainer(ctx: Context) = if (night(ctx)) c("#332A6B") else c("#E7E3FF")
    fun onPrimaryContainer(ctx: Context) = if (night(ctx)) c("#E7E3FF") else c("#2A1E6E")
    fun secondary(ctx: Context) = if (night(ctx)) c("#7AD8C6") else c("#0B7A66")
    fun onSecondary(ctx: Context) = if (night(ctx)) c("#00382F") else Color.WHITE
    fun secondaryContainer(ctx: Context) = if (night(ctx)) c("#12473E") else c("#C9F2E8")
    fun onSecondaryContainer(ctx: Context) = if (night(ctx)) c("#C9F2E8") else c("#063A31")
    fun error(ctx: Context) = if (night(ctx)) c("#FFB4AB") else c("#B3261E")
    fun onError(ctx: Context) = if (night(ctx)) c("#690005") else Color.WHITE
    fun errorContainer(ctx: Context) = if (night(ctx)) c("#5C1A16") else c("#F9DEDC")
    fun onErrorContainer(ctx: Context) = if (night(ctx)) c("#F9DEDC") else c("#5C1A16")

    // Fixed brand colours (icon artwork, accents that must not flip with theme).
    val accent: Int = c("#5546C8")
    val accent2: Int = c("#0B7A66")
    val danger: Int = c("#B3261E")
    val amber: Int = c("#F2A93B")
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
fun Context.toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

fun rounded(color: Int, radius: Float, strokeColor: Int? = null, strokeWidth: Int = 1): GradientDrawable =
    GradientDrawable().apply {
        setColor(color); cornerRadius = radius
        if (strokeColor != null) setStroke(strokeWidth, strokeColor)
    }

private fun Context.ripple(base: GradientDrawable, rippleColor: Int): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(rippleColor), base, null)

fun medium(): Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
fun bold(): Typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)

/** Applies status/navigation bar colours that match the current theme. */
fun Activity.applySystemBars() {
    window.statusBarColor = Theme.bg(this)
    window.navigationBarColor = Theme.bg(this)
    @Suppress("DEPRECATION")
    window.decorView.systemUiVisibility = if (Theme.night(this)) 0
        else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
}

/**
 * Standard feature screen: top app bar (back, title, subtitle) + scrolling body.
 * Pass showBack = false only for the home dashboard, which builds its own header.
 */
fun Activity.screen(title: String, subtitle: String? = null, showBack: Boolean = true): LinearLayout {
    applySystemBars()
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Theme.bg(this@screen))
    }
    val bar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(10), dp(16), dp(10))
    }
    if (showBack) {
        bar.addView(iconButton("back", "Back") { finish() })
    } else {
        bar.addView(View(this), LinearLayout.LayoutParams(dp(8), dp(1)))
    }
    val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    titles.addView(TextView(this).apply {
        text = title; textSize = 21f; setTextColor(Theme.text(this@screen)); typeface = bold()
        includeFontPadding = false
    })
    if (subtitle != null) titles.addView(TextView(this).apply {
        text = subtitle; textSize = 13f; setTextColor(Theme.sub(this@screen))
        setPadding(0, dp(3), 0, 0)
    })
    bar.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
    root.addView(bar)
    root.addView(View(this).apply { setBackgroundColor(Theme.outline(this@screen)) },
        LinearLayout.LayoutParams(-1, dp(1)))
    val scroll = ScrollView(this).apply { isFillViewport = true }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(32))
    }
    scroll.addView(body)
    root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    setContentView(root)
    return body
}

fun Context.label(text: String, size: Float = 15f, bold: Boolean = false,
                  color: Int = Theme.text(this)): TextView =
    TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
        typeface = if (bold) bold() else Typeface.DEFAULT
        setLineSpacing(0f, 1.25f)
        setPadding(0, dp(4), 0, dp(4))
    }

/** Section heading used to group content on a screen. */
fun Context.sectionTitle(text: String): TextView = TextView(this).apply {
    this.text = text; textSize = 16f; setTextColor(Theme.text(this@sectionTitle)); typeface = bold()
    setPadding(0, dp(20), 0, dp(8))
}

/** Filled text field (Material 3 style). */
fun Context.input(hint: String, multi: Boolean = false, number: Boolean = false,
                  password: Boolean = false): EditText =
    EditText(this).apply {
        this.hint = hint
        textSize = 16f
        setTextColor(Theme.text(this@input))
        setHintTextColor(Theme.sub(this@input))
        background = rounded(Theme.surfaceVariant(this@input), dp(12).toFloat(),
            Theme.outline(this@input), dp(1))
        setPadding(dp(16), dp(14), dp(16), dp(14))
        minHeight = dp(56)
        inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                InputType.TYPE_NUMBER_FLAG_SIGNED
            multi -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        if (multi) { minLines = 4; gravity = Gravity.TOP } else isSingleLine = true
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
    }

/** Filled primary button. Pass Theme.accent2 / Theme.danger for secondary/danger fills. */
fun Context.btn(text: String, color: Int = Theme.accent, onClick: () -> Unit): Button {
    val (bgColor, fgColor) = when (color) {
        Theme.accent2 -> Theme.secondary(this) to Theme.onSecondary(this)
        Theme.danger -> Theme.error(this) to Theme.onError(this)
        else -> Theme.primary(this) to Theme.onPrimary(this)
    }
    return Button(this).apply {
        this.text = text; textSize = 15f; setTextColor(fgColor); typeface = medium()
        isAllCaps = false
        background = ripple(rounded(bgColor, dp(24).toFloat()),
            if (Theme.night(this@btn)) Color.argb(60, 0, 0, 0) else Color.argb(50, 255, 255, 255))
        elevation = 0f; stateListAnimator = null
        minHeight = dp(50); minimumHeight = dp(50)
        setPadding(dp(20), dp(12), dp(20), dp(12))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4); bottomMargin = dp(12)
        }
        setOnClickListener { onClick() }
    }
}

/** Tonal / text-style small button used for card actions. */
fun Context.smallBtn(text: String, color: Int = Theme.accent, onClick: () -> Unit): Button {
    val (bgColor, fgColor) = when (color) {
        Theme.accent2 -> Theme.secondaryContainer(this) to Theme.onSecondaryContainer(this)
        Theme.danger -> Theme.errorContainer(this) to Theme.onErrorContainer(this)
        else -> Theme.primaryContainer(this) to Theme.onPrimaryContainer(this)
    }
    return Button(this).apply {
        this.text = text; textSize = 14f; setTextColor(fgColor); typeface = medium()
        isAllCaps = false
        background = ripple(rounded(bgColor, dp(20).toFloat()), Color.argb(40, 128, 128, 160))
        elevation = 0f; stateListAnimator = null
        minHeight = dp(44); minimumHeight = dp(44)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
            rightMargin = dp(8); topMargin = dp(8)
        }
        setOnClickListener { onClick() }
    }
}

/** Selectable chip (Material 3 filter chip). */
fun Context.chip(text: String, selected: Boolean, onClick: () -> Unit): Button = Button(this).apply {
    this.text = text; textSize = 14f; typeface = medium(); isAllCaps = false
    if (selected) {
        setTextColor(Theme.onSecondaryContainer(this@chip))
        background = ripple(rounded(Theme.secondaryContainer(this@chip), dp(16).toFloat(),
            Theme.secondary(this@chip), dp(1)), Color.argb(40, 128, 128, 160))
    } else {
        setTextColor(Theme.sub(this@chip))
        background = ripple(rounded(Theme.card(this@chip), dp(16).toFloat(),
            Theme.outline(this@chip), dp(1)), Color.argb(40, 128, 128, 160))
    }
    elevation = 0f; stateListAnimator = null
    minHeight = dp(38); minimumHeight = dp(38)
    setPadding(dp(14), dp(7), dp(14), dp(7))
    layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
        rightMargin = dp(8); bottomMargin = dp(8)
    }
    setOnClickListener { onClick() }
}

/** Elevated card surface. */
fun Context.card(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Theme.card(this@card), dp(16).toFloat(), Theme.outline(this@card), dp(1))
    setPadding(dp(16), dp(14), dp(16), dp(16))
    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
    elevation = dp(1).toFloat()
}

/** Tonal container card (highlight / summary). */
fun Context.tonalCard(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Theme.primaryContainer(this@tonalCard), dp(16).toFloat())
    setPadding(dp(16), dp(14), dp(16), dp(16))
    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
}

fun Context.row(vararg views: View): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    views.forEach { addView(it) }
}

/** Equal-width action buttons that never overflow on narrow screens. */
fun Context.actionRow(vararg views: View): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    views.forEachIndexed { i, v ->
        v.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
            topMargin = dp(8)
            if (i < views.size - 1) rightMargin = dp(8)
        }
        addView(v)
    }
}

/** Wrapping row for chips — wraps to the next line instead of clipping. */
class FlowLayout(ctx: Context) : ViewGroup(ctx) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val maxW = MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
        var x = 0; var y = 0; var lineH = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            measureChild(child, widthSpec, heightSpec)
            val lp = child.layoutParams as? MarginLayoutParams
            val cw = child.measuredWidth + (lp?.leftMargin ?: 0) + (lp?.rightMargin ?: 0)
            val ch = child.measuredHeight + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
            if (x > 0 && x + cw > maxW) { x = 0; y += lineH; lineH = 0 }
            x += cw; lineH = maxOf(lineH, ch)
        }
        setMeasuredDimension(MeasureSpec.getSize(widthSpec),
            resolveSize(y + lineH + paddingTop + paddingBottom, heightSpec))
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        var x = paddingLeft; var y = paddingTop; var lineH = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            val lp = child.layoutParams as? MarginLayoutParams
            val lm = lp?.leftMargin ?: 0; val tm = lp?.topMargin ?: 0
            val rm = lp?.rightMargin ?: 0; val bm = lp?.bottomMargin ?: 0
            val cw = child.measuredWidth + lm + rm
            val ch = child.measuredHeight + tm + bm
            if (x > paddingLeft && x - paddingLeft + cw > maxW) { x = paddingLeft; y += lineH; lineH = 0 }
            child.layout(x + lm, y + tm, x + lm + child.measuredWidth, y + tm + child.measuredHeight)
            x += cw; lineH = maxOf(lineH, ch)
        }
    }
    override fun generateLayoutParams(attrs: android.util.AttributeSet?) =
        MarginLayoutParams(context, attrs)
    override fun generateDefaultLayoutParams() =
        MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
    override fun generateLayoutParams(p: LayoutParams?) = MarginLayoutParams(p)
    override fun checkLayoutParams(p: LayoutParams?) = p is MarginLayoutParams
}

fun Context.flowRow(): FlowLayout = FlowLayout(this)

/** Friendly empty state: icon in a tonal circle, title, supporting text. */
fun Context.emptyState(icon: String, title: String, subtitle: String): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(24), dp(28), dp(24), dp(28))
        addView(FrameLayout(this@emptyState).apply {
            background = rounded(Theme.surfaceVariant(this@emptyState), dp(32).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { bottomMargin = dp(12) }
            addView(IconView(this@emptyState, icon, Theme.sub(this@emptyState)).apply {
                layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
            })
        })
        addView(label(title, 16f, bold = true).apply { gravity = Gravity.CENTER })
        if (subtitle.isNotEmpty()) addView(label(subtitle, 14f, color = Theme.sub(this@emptyState)).apply {
            gravity = Gravity.CENTER
        })
    }

fun Context.iconButton(icon: String, description: String, onClick: () -> Unit): FrameLayout =
    FrameLayout(this).apply {
        contentDescription = description
        isClickable = true; isFocusable = true
        background = ripple(rounded(Color.TRANSPARENT, dp(24).toFloat()),
            Color.argb(40, 128, 128, 160))
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        addView(IconView(this@iconButton, icon, Theme.text(this@iconButton)).apply {
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        })
        setOnClickListener { onClick() }
    }

/**
 * Crisp line icons drawn on canvas (24-unit grid, 1.9 stroke, round caps) so the
 * app needs no icon font or image assets. Names: notes, todo, expense, calc,
 * timer, vault, habit, bill, voice, level, ruler, speed, secure, recorder,
 * screen, settings, search, back, star, check, mic, play, stop, bell, shield.
 */
class IconView(ctx: Context, private val name: String, color: Int) : View(ctx) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        this.color = color
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; this.color = color
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = minOf(width, height) / 24f
        stroke.strokeWidth = 1.9f * s
        fun x(v: Float) = v * s
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            canvas.drawLine(x(x1), x(y1), x(x2), x(y2), stroke)
        fun circle(cx: Float, cy: Float, r: Float, filled: Boolean = false) =
            canvas.drawCircle(x(cx), x(cy), x(r), if (filled) fill else stroke)
        fun rect(l: Float, t: Float, r: Float, b: Float, rad: Float = 2f) =
            canvas.drawRoundRect(RectF(x(l), x(t), x(r), x(b)), x(rad), x(rad), stroke)
        fun path(block: Path.() -> Unit) = canvas.drawPath(Path().apply(block), stroke)
        fun moveLine(points: List<Pair<Float, Float>>) = path {
            moveTo(x(points[0].first), x(points[0].second))
            points.drop(1).forEach { lineTo(x(it.first), x(it.second)) }
        }

        when (name) {
            "notes" -> { rect(5f, 3.5f, 19f, 20.5f, 2.5f)
                line(8.5f, 8f, 15.5f, 8f); line(8.5f, 12f, 15.5f, 12f); line(8.5f, 16f, 12.5f, 16f) }
            "todo" -> { circle(12f, 12f, 8.5f); moveLine(listOf(8.2f to 12.4f, 10.8f to 15f, 16f to 9.4f)) }
            "expense" -> { rect(3.5f, 6f, 20.5f, 18f, 2.5f)
                path { moveTo(x(3.5f), x(10f)); lineTo(x(20.5f), x(10f)) }
                circle(16.8f, 14.2f, 1.1f, filled = true) }
            "calc" -> { rect(6f, 3.5f, 18f, 20.5f, 2.5f); line(9f, 7.5f, 15f, 7.5f)
                listOf(9.5f, 12f, 14.5f).forEach { cx ->
                    listOf(11.5f, 15f, 18f).forEach { cy -> circle(cx, cy, 0.9f, filled = true) } } }
            "timer" -> { circle(12f, 13.5f, 7.5f); line(12f, 13.5f, 12f, 9.5f)
                line(12f, 13.5f, 15f, 15f); line(9.5f, 3.5f, 14.5f, 3.5f); line(12f, 3.5f, 12f, 6f) }
            "vault" -> { rect(5.5f, 10.5f, 18.5f, 20.5f, 2.5f)
                path { moveTo(x(8.5f), x(10.5f)); lineTo(x(8.5f), x(8f))
                    arcTo(RectF(x(8.5f), x(4.5f), x(15.5f), x(11.5f)), 180f, 180f)
                    lineTo(x(15.5f), x(10.5f)) }
                circle(12f, 15.2f, 1.6f, filled = true) }
            "habit" -> { circle(12f, 12f, 8.5f); circle(12f, 12f, 4.8f); circle(12f, 12f, 1.2f, filled = true) }
            "bill" -> { path { moveTo(x(6f), x(16.5f)); lineTo(x(6f), x(11f))
                    arcTo(RectF(x(6f), x(4f), x(18f), x(16f)), 180f, 180f)
                    lineTo(x(18f), x(16.5f)) }
                line(4.5f, 16.5f, 19.5f, 16.5f)
                path { moveTo(x(10f), x(19.5f)); arcTo(RectF(x(10f), x(17.5f), x(14f), x(21.5f)), 0f, 180f) } }
            "voice", "mic" -> { rect(9.5f, 3.5f, 14.5f, 13.5f, 2.5f)
                path { moveTo(x(6f), x(11f)); arcTo(RectF(x(6f), x(6f), x(18f), x(18f)), 180f, -180f) }
                line(12f, 17.5f, 12f, 20.5f); line(8.5f, 20.5f, 15.5f, 20.5f) }
            "level" -> { rect(3f, 9.5f, 21f, 14.5f, 2.5f); circle(12f, 12f, 1.7f)
                line(6.5f, 9.5f, 6.5f, 14.5f); line(17.5f, 9.5f, 17.5f, 14.5f) }
            "ruler" -> { rect(3f, 9f, 21f, 15f, 1.5f)
                listOf(7f, 11f, 15f).forEach { line(it, 9f, it, 12f) }
                line(19f, 9f, 19f, 13f) }
            "speed" -> { path { moveTo(x(4f), x(17f))
                    arcTo(RectF(x(4f), x(5f), x(20f), x(21f)), 180f, 180f) }
                line(12f, 17f, 16f, 10.5f); circle(12f, 17f, 1.3f, filled = true)
                line(4f, 20.5f, 20f, 20.5f) }
            "secure", "shield" -> { path { moveTo(x(12f), x(3.5f)); lineTo(x(19f), x(6f))
                    lineTo(x(19f), x(11.5f))
                    quadTo(x(19f), x(17f), x(12f), x(20.5f))
                    quadTo(x(5f), x(17f), x(5f), x(11.5f))
                    lineTo(x(5f), x(6f)); close() }
                moveLine(listOf(9f to 11.8f, 11.2f to 14f, 15.2f to 9.8f)) }
            "recorder" -> { listOf(5f to 4f, 9f to 9f, 13f to 13f, 17f to 7f).forEach { (cx, h) ->
                    line(cx, 12f - h / 2, cx, 12f + h / 2) }
                circle(20.5f, 12f, 1f, filled = true) }
            "screen" -> { rect(3.5f, 5f, 20.5f, 16.5f, 2f)
                path { moveTo(x(10.5f), x(8.5f)); lineTo(x(15f), x(10.8f)); lineTo(x(10.5f), x(13f)); close() }
                line(9f, 20f, 15f, 20f); line(12f, 16.5f, 12f, 20f) }
            "settings" -> { circle(12f, 12f, 3.2f)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0)
                    line(12f + 5.6f * kotlin.math.cos(a).toFloat(),
                        12f + 5.6f * kotlin.math.sin(a).toFloat(),
                        12f + 8.2f * kotlin.math.cos(a).toFloat(),
                        12f + 8.2f * kotlin.math.sin(a).toFloat())
                } }
            "search" -> { circle(11f, 11f, 6.5f); line(16f, 16f, 20.5f, 20.5f) }
            "back" -> moveLine(listOf(15f to 5f, 8f to 12f, 15f to 19f))
            "star" -> path {
                moveTo(x(12f), x(4f)); lineTo(x(14.6f), x(9.6f)); lineTo(x(20.5f), x(10.3f))
                lineTo(x(16.2f), x(14.3f)); lineTo(x(17.4f), x(20f)); lineTo(x(12f), x(17f))
                lineTo(x(6.6f), x(20f)); lineTo(x(7.8f), x(14.3f)); lineTo(x(3.5f), x(10.3f))
                lineTo(x(9.4f), x(9.6f)); close() }
            "check" -> moveLine(listOf(5f to 12.5f, 10f to 17.5f, 19f to 7f))
            "play" -> path { moveTo(x(8f), x(5.5f)); lineTo(x(18.5f), x(12f)); lineTo(x(8f), x(18.5f)); close() }
            "stop" -> rect(7f, 7f, 17f, 17f, 2f)
            "bell" -> { /* same as bill */ path { moveTo(x(6f), x(16.5f)); lineTo(x(6f), x(11f))
                    arcTo(RectF(x(6f), x(4f), x(18f), x(16f)), 180f, 180f); lineTo(x(18f), x(16.5f)) }
                line(4.5f, 16.5f, 19.5f, 16.5f) }
            else -> circle(12f, 12f, 7f)
        }
    }
}

fun fmtDate(ts: Long): String =
    SimpleDateFormat("d MMM yyyy, h:mm a", Locale.ENGLISH).format(Date(ts))
fun fmtDay(ts: Long): String =
    SimpleDateFormat("d MMM yyyy", Locale.ENGLISH).format(Date(ts))

/** Simple JSON-array storage in SharedPreferences (app-private). */
object Store {
    fun load(ctx: Context, key: String): JSONArray {
        val s = ctx.getSharedPreferences("kd", Context.MODE_PRIVATE).getString(key, "[]") ?: "[]"
        return try { JSONArray(s) } catch (e: Exception) { JSONArray() }
    }
    fun save(ctx: Context, key: String, arr: JSONArray) {
        ctx.getSharedPreferences("kd", Context.MODE_PRIVATE).edit().putString(key, arr.toString()).apply()
    }
    fun list(ctx: Context, key: String): MutableList<JSONObject> {
        val arr = load(ctx, key); val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) out.add(arr.optJSONObject(i) ?: JSONObject())
        return out
    }
    fun saveList(ctx: Context, key: String, items: List<JSONObject>) {
        val arr = JSONArray(); items.forEach { arr.put(it) }; save(ctx, key, arr)
    }
}

/** AES-256-GCM encryption with a key that never leaves the Android KeyStore. */
object Crypto {
    private const val ALIAS = "kd_daily_vault_key"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }
    fun decrypt(data: String): String {
        val parts = data.split(":", limit = 2)
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ct = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }
}

/** Reminder alarms + notifications. */
object Remind {
    const val CHANNEL = "kd_reminders"
    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }
    fun schedule(ctx: Context, id: Int, atMillis: Long, title: String, text: String) {
        if (atMillis <= System.currentTimeMillis()) return
        ensureChannel(ctx)
        val intent = Intent(ctx, AlarmReceiver::class.java).apply {
            putExtra("id", id); putExtra("title", title); putExtra("text", text)
        }
        val pi = PendingIntent.getBroadcast(
            ctx, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val am = ctx.getSystemService(AlarmManager::class.java)
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi)
        }
    }
    fun cancel(ctx: Context, id: Int) {
        val intent = Intent(ctx, AlarmReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            ctx, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        ctx.getSystemService(AlarmManager::class.java).cancel(pi)
    }
}
