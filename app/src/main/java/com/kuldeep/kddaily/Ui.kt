package com.kuldeep.kddaily

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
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
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.HapticFeedbackConstants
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
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * KD Daily design system — "Clean Light" (option A, chosen by Kuldeep 2026-12-18),
 * programmatic (zero dependencies).
 *
 * Light: pale grey-blue background, white cards with a hairline border, blue
 * primary, pastel icon circles, generous rounded corners (cards 20dp, inputs
 * 16dp, buttons/chips/search/bottom-nav full pill). Dark is the same clean
 * style in deep slate; AMOLED stays pure black.
 *
 * Colour roles come from one of:
 *  - a preset accent (Blue default, Indigo, Teal, Green, Orange, Rose, Purple, Red),
 *    tonal variants derived from the seed colour, or
 *  - Material You dynamic colour on Android 12+ (system tonal palettes, no library),
 *    when Settings > Colour source = Wallpaper.
 * Theme mode: System / Light / Dark, plus an AMOLED pure-black option for dark.
 * Category colours tint only the pastel icon circle, never the whole card.
 *
 * Preference keys (SharedPreferences "kd"):
 *  theme_mode ("system"|"light"|"dark"; legacy key "theme" read as fallback and
 *  kept in sync on write), amoled (Boolean), accent (preset id),
 *  colour_source ("wallpaper"|"preset"), category_colours (Boolean).
 */
object Theme {
    fun prefs(ctx: Context) = ctx.getSharedPreferences("kd", Context.MODE_PRIVATE)

    /** "system" | "light" | "dark". Reads theme_mode, falls back to legacy "theme". */
    fun themeMode(ctx: Context): String =
        prefs(ctx).getString("theme_mode", null) ?: prefs(ctx).getString("theme", "system") ?: "system"

    fun setThemeMode(ctx: Context, mode: String) {
        // Write both keys so older builds / other screens reading "theme" stay in sync.
        prefs(ctx).edit().putString("theme_mode", mode).putString("theme", mode).apply()
    }

    fun night(ctx: Context): Boolean {
        when (themeMode(ctx)) {
            "dark" -> return true
            "light" -> return false
        }
        return (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    fun amoled(ctx: Context): Boolean = night(ctx) && prefs(ctx).getBoolean("amoled", false)
    fun accentId(ctx: Context): String = prefs(ctx).getString("accent", "blue") ?: "blue"

    /**
     * One-time move to the Clean Light default (v2.1.0): blue preset accent.
     * Runs once; afterwards whatever the user picks in Settings stays.
     */
    fun migrateDesign(ctx: Context) {
        val p = prefs(ctx)
        if (p.getBoolean("design_clean_light_v1", false)) return
        p.edit()
            .putBoolean("design_clean_light_v1", true)
            .putString("accent", "blue")
            .putString("colour_source", "preset")
            .apply()
    }
    fun colourSource(ctx: Context): String =
        prefs(ctx).getString("colour_source", "preset") ?: "preset"
    fun dynamicColour(ctx: Context): Boolean =
        colourSource(ctx) == "wallpaper" && Build.VERSION.SDK_INT >= 31
    fun categoryColours(ctx: Context): Boolean =
        prefs(ctx).getBoolean("category_colours", true)

    private fun c(hex: String) = Color.parseColor(hex)

    // ---- Tonal derivation from a seed colour (HSL lightness steps, M3-like) ----
    internal fun tone(seed: Int, lightness: Float, satScale: Float = 1f): Int {
        val r = Color.red(seed) / 255f; val g = Color.green(seed) / 255f; val b = Color.blue(seed) / 255f
        val max = maxOf(r, g, b); val min = minOf(r, g, b)
        val l = (max + min) / 2f
        var h = 0f; var sat = 0f
        if (max != min) {
            val d = max - min
            sat = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
            h = when (max) {
                r -> ((g - b) / d + if (g < b) 6f else 0f) / 6f
                g -> ((b - r) / d + 2f) / 6f
                else -> ((r - g) / d + 4f) / 6f
            }
        }
        sat = (sat * satScale).coerceIn(0f, 1f)
        val nl = lightness.coerceIn(0f, 1f)
        fun hue2rgb(p: Float, q: Float, t0: Float): Float {
            var t = t0
            if (t < 0f) t += 1f; if (t > 1f) t -= 1f
            return when {
                t < 1f / 6f -> p + (q - p) * 6f * t
                t < 1f / 2f -> q
                t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
                else -> p
            }
        }
        val (nr, ng, nb) = if (sat == 0f) Triple(nl, nl, nl) else {
            val q = if (nl < 0.5f) nl * (1f + sat) else nl + sat - nl * sat
            val pp = 2f * nl - q
            Triple(hue2rgb(pp, q, h + 1f / 3f), hue2rgb(pp, q, h), hue2rgb(pp, q, h - 1f / 3f))
        }
        return Color.rgb((nr * 255).toInt(), (ng * 255).toInt(), (nb * 255).toInt())
    }

    internal fun shiftHue(seed: Int, degrees: Float): Int {
        val hsv = FloatArray(3); Color.colorToHSV(seed, hsv)
        hsv[0] = (hsv[0] + degrees + 360f) % 360f
        return Color.HSVToColor(hsv)
    }

    /** Preset accents: id -> (display name, seed colour). */
    val presets: List<Triple<String, String, Int>> = listOf(
        Triple("blue", "Blue", c("#2563EB")),
        Triple("indigo", "Indigo", c("#5546C8")),
        Triple("teal", "Teal", c("#0B7A66")),
        Triple("green", "Green", c("#2E7D32")),
        Triple("orange", "Orange", c("#D84315")),
        Triple("rose", "Rose", c("#C2185B")),
        Triple("purple", "Purple", c("#7B1FA2")),
        Triple("red", "Red", c("#C62828"))
    )
    fun presetSeed(ctx: Context): Int =
        presets.firstOrNull { it.first == accentId(ctx) }?.third ?: presets[0].third
    fun presetName(ctx: Context): String =
        presets.firstOrNull { it.first == accentId(ctx) }?.second ?: "Blue"

    // ---- Dynamic colour (Android 12+ system tonal palettes) ----
    private fun sys(ctx: Context, resId: Int): Int? = try {
        if (Build.VERSION.SDK_INT >= 31) ctx.resources.getColor(resId, ctx.theme) else null
    } catch (e: Exception) { null }

    private fun dyn(ctx: Context, lightRes: Int, darkRes: Int): Int? =
        if (!dynamicColour(ctx)) null else sys(ctx, if (night(ctx)) darkRes else lightRes)

    // ---- Surfaces ----
    fun bg(ctx: Context): Int {
        if (amoled(ctx)) return Color.BLACK
        dyn(ctx, android.R.color.system_neutral1_50, android.R.color.system_neutral1_900)
            ?.let { return it }
        return if (night(ctx)) c("#0F141D") else c("#EEF1F7")
    }
    fun card(ctx: Context): Int {
        if (amoled(ctx)) return c("#101318")
        dyn(ctx, android.R.color.system_neutral1_10, android.R.color.system_neutral1_800)
            ?.let { return it }
        return if (night(ctx)) c("#1A2230") else Color.WHITE
    }
    fun surfaceVariant(ctx: Context): Int {
        if (amoled(ctx)) return c("#1B2029")
        dyn(ctx, android.R.color.system_neutral2_100, android.R.color.system_neutral2_700)
            ?.let { return it }
        return if (night(ctx)) c("#232E40") else c("#E4EAF4")
    }
    fun text(ctx: Context): Int {
        dyn(ctx, android.R.color.system_neutral1_900, android.R.color.system_neutral1_100)
            ?.let { return it }
        return if (night(ctx)) c("#EDF2F9") else c("#141A26")
    }
    fun sub(ctx: Context): Int {
        dyn(ctx, android.R.color.system_neutral2_700, android.R.color.system_neutral2_200)
            ?.let { return it }
        return if (night(ctx)) c("#9AA8BC") else c("#667085")
    }
    fun outline(ctx: Context): Int {
        if (amoled(ctx)) return c("#262C38")
        dyn(ctx, android.R.color.system_neutral2_200, android.R.color.system_neutral2_600)
            ?.let { return it }
        return if (night(ctx)) c("#2A3648") else c("#DCE3EF")
    }

    // ---- Primary / secondary roles ----
    fun primary(ctx: Context): Int {
        dyn(ctx, android.R.color.system_accent1_600, android.R.color.system_accent1_200)
            ?.let { return it }
        if (accentId(ctx) == "blue") return if (night(ctx)) c("#7FB0FF") else c("#2563EB")
        if (accentId(ctx) == "indigo") return if (night(ctx)) c("#C6BEFF") else c("#5546C8")
        val seed = presetSeed(ctx)
        return if (night(ctx)) tone(seed, 0.80f, 0.85f) else tone(seed, 0.40f)
    }
    fun onPrimary(ctx: Context): Int {
        dyn(ctx, android.R.color.system_accent1_0, android.R.color.system_accent1_800)
            ?.let { return it }
        if (accentId(ctx) == "blue") return if (night(ctx)) c("#0B2A5B") else Color.WHITE
        if (accentId(ctx) == "indigo") return if (night(ctx)) c("#2A1E6E") else Color.WHITE
        return if (night(ctx)) tone(presetSeed(ctx), 0.20f) else Color.WHITE
    }
    fun primaryContainer(ctx: Context): Int {
        dyn(ctx, android.R.color.system_accent1_100, android.R.color.system_accent1_700)
            ?.let { return it }
        if (accentId(ctx) == "blue") return if (night(ctx)) c("#1D3A66") else c("#DBEAFE")
        if (accentId(ctx) == "indigo") return if (night(ctx)) c("#332A6B") else c("#E7E3FF")
        val seed = presetSeed(ctx)
        return if (night(ctx)) tone(seed, 0.30f, 0.8f) else tone(seed, 0.90f, 0.85f)
    }
    fun onPrimaryContainer(ctx: Context): Int {
        dyn(ctx, android.R.color.system_accent1_900, android.R.color.system_accent1_100)
            ?.let { return it }
        if (accentId(ctx) == "blue") return if (night(ctx)) c("#DBEAFE") else c("#1E3A8A")
        if (accentId(ctx) == "indigo") return if (night(ctx)) c("#E7E3FF") else c("#2A1E6E")
        val seed = presetSeed(ctx)
        return if (night(ctx)) tone(seed, 0.90f, 0.85f) else tone(seed, 0.22f)
    }
    fun secondary(ctx: Context): Int {
        dyn(ctx, android.R.color.system_accent2_600, android.R.color.system_accent2_200)
            ?.let { return it }
        if (accentId(ctx) == "blue") return if (night(ctx)) c("#6FD3C9") else c("#0E7C86")
        if (accentId(ctx) == "indigo") return if (night(ctx)) c("#7AD8C6") else c("#0B7A66")
        val seed = shiftHue(presetSeed(ctx), 55f)
        return if (night(ctx)) tone(seed, 0.78f, 0.7f) else tone(seed, 0.36f, 0.85f)
    }
    fun onSecondary(ctx: Context): Int {
        dyn(ctx, android.R.color.system_accent2_0, android.R.color.system_accent2_800)
            ?.let { return it }
        if (accentId(ctx) == "blue") return if (night(ctx)) c("#063A3F") else Color.WHITE
        if (accentId(ctx) == "indigo") return if (night(ctx)) c("#00382F") else Color.WHITE
        return if (night(ctx)) tone(shiftHue(presetSeed(ctx), 55f), 0.18f) else Color.WHITE
    }
    fun secondaryContainer(ctx: Context): Int {
        dyn(ctx, android.R.color.system_accent2_100, android.R.color.system_accent2_700)
            ?.let { return it }
        if (accentId(ctx) == "blue") return if (night(ctx)) c("#11444A") else c("#CCF2F0")
        if (accentId(ctx) == "indigo") return if (night(ctx)) c("#12473E") else c("#C9F2E8")
        val seed = shiftHue(presetSeed(ctx), 55f)
        return if (night(ctx)) tone(seed, 0.28f, 0.65f) else tone(seed, 0.90f, 0.7f)
    }
    fun onSecondaryContainer(ctx: Context): Int {
        dyn(ctx, android.R.color.system_accent2_900, android.R.color.system_accent2_100)
            ?.let { return it }
        if (accentId(ctx) == "blue") return if (night(ctx)) c("#CCF2F0") else c("#0B3B40")
        if (accentId(ctx) == "indigo") return if (night(ctx)) c("#C9F2E8") else c("#063A31")
        val seed = shiftHue(presetSeed(ctx), 55f)
        return if (night(ctx)) tone(seed, 0.90f, 0.7f) else tone(seed, 0.20f)
    }
    fun error(ctx: Context) = if (night(ctx)) c("#FFB4AB") else c("#B3261E")
    fun onError(ctx: Context) = if (night(ctx)) c("#690005") else Color.WHITE
    fun errorContainer(ctx: Context) = if (night(ctx)) c("#5C1A16") else c("#F9DEDC")
    fun onErrorContainer(ctx: Context) = if (night(ctx)) c("#F9DEDC") else c("#5C1A16")

    // ---- Category colours (icon-chip container only) ----
    private fun categorySeed(category: String): Int = when (category) {
        "Productivity" -> c("#1565C0")   // blue
        "Money" -> c("#2E7D32")          // green
        "Security" -> c("#6A3EC9")       // violet
        "Tools" -> c("#E65100")          // orange
        "Recording" -> c("#C62828")      // red
        else -> c("#2563EB")
    }
    /** Strong category colour (icons, chart series, dots). */
    fun categoryColor(ctx: Context, category: String): Int {
        if (!categoryColours(ctx)) return primary(ctx)
        val seed = categorySeed(category)
        return if (night(ctx)) tone(seed, 0.78f, 0.85f) else tone(seed, 0.40f)
    }
    fun categoryContainer(ctx: Context, category: String): Int {
        if (!categoryColours(ctx)) return primaryContainer(ctx)
        val seed = categorySeed(category)
        return if (night(ctx)) tone(seed, 0.24f, 0.7f) else tone(seed, 0.93f, 0.85f)
    }
    fun onCategoryContainer(ctx: Context, category: String): Int {
        if (!categoryColours(ctx)) return onPrimaryContainer(ctx)
        val seed = categorySeed(category)
        return if (night(ctx)) tone(seed, 0.87f, 0.85f) else tone(seed, 0.30f)
    }

    // Fixed brand colours (icon artwork, accents that must not flip with theme).
    val accent: Int = c("#2563EB")
    val accent2: Int = c("#0E7C86")
    val danger: Int = c("#B3261E")
    val amber: Int = c("#F2A93B")

    // Design tokens: shape + spacing (dp) and type scale (sp).
    const val radiusCard = 20
    const val radiusInput = 16
    const val radiusChip = 999
    const val spaceXs = 4
    const val spaceSm = 8
    const val spaceMd = 16
    const val spaceLg = 24
    const val typeDisplay = 28f
    const val typeHeadline = 22f
    const val typeTitle = 16f
    const val typeBody = 14f
    const val typeLabel = 12f
    const val minTouch = 48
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
    Theme.migrateDesign(this)
    applySystemBars()
    if (animationsEnabled(this)) {
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Theme.bg(this@screen))
    }
    val bar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(6))
    }
    if (showBack) {
        bar.addView(iconButton("back", "Back") { finish() },
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) })
    }
    val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    titles.addView(TextView(this).apply {
        text = title; textSize = 22f; setTextColor(Theme.text(this@screen)); typeface = bold()
        includeFontPadding = false
    })
    if (subtitle != null) titles.addView(TextView(this).apply {
        text = subtitle; textSize = 13f; setTextColor(Theme.sub(this@screen))
        setPadding(0, dp(3), 0, 0)
    })
    bar.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
    root.addView(bar)
    val scroll = ScrollView(this).apply { isFillViewport = true }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(28))
    }
    scroll.addView(body)
    root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    // On tool screens "Tools" is only highlighted, not the current screen, so
    // tapping it must still open the all-tools list (it used to do nothing).
    root.addView(bottomNavPill(
        if (this is SettingsActivity) "settings" else "tools",
        navigateSelected = this !is SettingsActivity))
    setContentView(root)
    body.animateIn()
    return body
}

/**
 * Floating pill bottom navigation (Clean Light): Home / Tools / Settings.
 * [selected] is "home", "tools" or "settings". Tapping the current tab does
 * nothing; Home/Tools go to MainActivity (Tools opens the all-tools tab).
 */
fun Activity.bottomNavPill(selected: String, navigateSelected: Boolean = false): FrameLayout {
    val wrap = FrameLayout(this).apply {
        setPadding(dp(20), dp(6), dp(20), dp(14))
        setBackgroundColor(Theme.bg(this@bottomNavPill))
    }
    val pill = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(Theme.card(this@bottomNavPill), dp(999).toFloat(),
            Theme.outline(this@bottomNavPill), dp(1))
        elevation = if (Theme.amoled(this@bottomNavPill)) 0f else dp(3).toFloat()
        setPadding(dp(6), dp(6), dp(6), dp(6))
    }
    fun item(id: String, icon: String, text: String) {
        val active = id == selected
        pill.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            isClickable = true; isFocusable = true
            contentDescription = text
            background = if (active)
                rounded(Theme.primaryContainer(this@bottomNavPill), dp(999).toFloat())
            else rounded(Color.TRANSPARENT, dp(999).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(IconView(this@bottomNavPill, icon,
                if (active) Theme.primary(this@bottomNavPill) else Theme.sub(this@bottomNavPill)).apply {
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(6) }
            })
            addView(TextView(this@bottomNavPill).apply {
                this.text = text; textSize = 14f
                typeface = if (active) bold() else medium()
                setTextColor(if (active) Theme.primary(this@bottomNavPill)
                    else Theme.sub(this@bottomNavPill))
            })
            setOnClickListener { v ->
                v.hapticTap()
                if (active && !navigateSelected) return@setOnClickListener
                when (id) {
                    "settings" -> startWithTransition(
                        Intent(this@bottomNavPill, SettingsActivity::class.java))
                    else -> {
                        val intent = Intent(this@bottomNavPill, MainActivity::class.java)
                            .putExtra("tab", id)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        startWithTransition(intent)
                    }
                }
            }
        })
    }
    item("home", "home", "Home")
    item("tools", "notes", "Tools")
    item("settings", "settings", "Settings")
    wrap.addView(pill, FrameLayout.LayoutParams(-1, -2))
    return wrap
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
    this.text = text; textSize = 17f; setTextColor(Theme.text(this@sectionTitle)); typeface = bold()
    setPadding(dp(2), dp(22), 0, dp(10))
}

/** Filled text field (Material 3 style). */
fun Context.input(hint: String, multi: Boolean = false, number: Boolean = false,
                  password: Boolean = false): EditText =
    EditText(this).apply {
        this.hint = hint
        textSize = 16f
        setTextColor(Theme.text(this@input))
        setHintTextColor(Theme.sub(this@input))
        background = rounded(Theme.card(this@input), dp(16).toFloat(),
            Theme.outline(this@input), dp(1))
        setPadding(dp(18), dp(15), dp(18), dp(15))
        minHeight = dp(58)
        inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                InputType.TYPE_NUMBER_FLAG_SIGNED
            multi -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        if (multi) { minLines = 4; gravity = Gravity.TOP } else isSingleLine = true
        // Balanced top/bottom margins: uneven vertical margins inside a
        // CENTER_VERTICAL horizontal row push the view past the row edge
        // and overlap the next view (see row()).
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(6); bottomMargin = dp(6)
        }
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
        background = ripple(rounded(bgColor, dp(999).toFloat()),
            if (Theme.night(this@btn)) Color.argb(60, 0, 0, 0) else Color.argb(50, 255, 255, 255))
        elevation = 0f; stateListAnimator = null
        minHeight = dp(52); minimumHeight = dp(52)
        setPadding(dp(20), dp(12), dp(20), dp(12))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8); bottomMargin = dp(8)
        }
        setOnClickListener { hapticTap(); onClick() }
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
        background = ripple(rounded(bgColor, dp(999).toFloat()), Color.argb(40, 128, 160, 220))
        elevation = 0f; stateListAnimator = null
        minHeight = dp(48); minimumHeight = dp(48)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
            rightMargin = dp(8); topMargin = dp(8); bottomMargin = dp(8)
        }
        setOnClickListener { hapticTap(); onClick() }
    }
}

/** Selectable chip (Material 3 filter chip). */
fun Context.chip(text: String, selected: Boolean, onClick: () -> Unit): Button = Button(this).apply {
    this.text = text; textSize = 14f; typeface = medium(); isAllCaps = false
    if (selected) {
        setTextColor(Theme.onPrimary(this@chip))
        background = ripple(rounded(Theme.primary(this@chip), dp(999).toFloat()),
            Color.argb(50, 255, 255, 255))
    } else {
        setTextColor(Theme.sub(this@chip))
        background = ripple(rounded(Theme.card(this@chip), dp(999).toFloat(),
            Theme.outline(this@chip), dp(1)), Color.argb(40, 128, 160, 220))
    }
    elevation = 0f; stateListAnimator = null
    minHeight = dp(48); minimumHeight = dp(48)
    setPadding(dp(16), dp(10), dp(16), dp(10))
    layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
        rightMargin = dp(8); topMargin = dp(8); bottomMargin = dp(8)
    }
    setOnClickListener { hapticTap(); onClick() }
}

/** Elevated card surface. */
fun Context.card(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Theme.card(this@card), dp(20).toFloat(), Theme.outline(this@card), dp(1))
    setPadding(dp(18), dp(16), dp(18), dp(18))
    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
    elevation = 0f
}

/** Tonal container card (highlight / summary). */
fun Context.tonalCard(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Theme.primaryContainer(this@tonalCard), dp(20).toFloat())
    setPadding(dp(18), dp(16), dp(18), dp(18))
    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) }
}

/**
 * Horizontal row with vertically centred children.
 *
 * Children must not carry top/bottom margins here: LinearLayout's
 * CENTER_VERTICAL gravity adds topMargin and subtracts bottomMargin on top
 * of centring, so a child with uneven vertical margins (smallBtn top 8,
 * chip bottom 8) is pushed past the row's bottom edge and overlaps the
 * next view — and the overlapped part stops receiving taps. So the
 * children's vertical margins are moved onto the row itself.
 */
fun Context.row(vararg views: View): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    var top = 0; var bottom = 0
    views.forEach { v ->
        (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            top = maxOf(top, lp.topMargin); bottom = maxOf(bottom, lp.bottomMargin)
            lp.topMargin = 0; lp.bottomMargin = 0
        }
        addView(v)
    }
    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = top; bottomMargin = bottom
    }
}

/**
 * Equal-width action buttons that never overflow on narrow screens.
 * Spacing lives on the row, never as child top/bottom margins (see [row]
 * for why child vertical margins overlap the view below).
 */
fun Context.actionRow(vararg views: View): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(8); bottomMargin = dp(8)
    }
    views.forEachIndexed { i, v ->
        v.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
            if (i < views.size - 1) rightMargin = dp(8)
        }
        // Equal-width buttons get narrow: trim side padding so labels
        // like "Add with details" / "Export (encrypted)" are not squeezed.
        if (v is Button) v.setPadding(dp(10), v.paddingTop, dp(10), v.paddingBottom)
        addView(v)
    }
}

/** Wrapping row for chips — wraps to the next line instead of clipping. */
class FlowLayout(ctx: Context) : ViewGroup(ctx) {
    override fun addView(child: View, index: Int, params: LayoutParams) {
        // Top-align every child on its line: move topMargin below the child
        // (keeping the larger of the two) so mixed chips/buttons line up
        // instead of staggering, without doubling the gap between lines.
        (params as? MarginLayoutParams)?.let { lp ->
            if (lp.topMargin != 0) {
                lp.bottomMargin = maxOf(lp.bottomMargin, lp.topMargin)
                lp.topMargin = 0
            }
        }
        super.addView(child, index, params)
    }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val maxW = MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
        var x = 0; var y = 0; var lineH = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            val lp = child.layoutParams as? MarginLayoutParams
            val childWidthSpec = getChildMeasureSpec(widthSpec,
                paddingLeft + paddingRight + (lp?.leftMargin ?: 0) + (lp?.rightMargin ?: 0),
                lp?.width ?: LayoutParams.WRAP_CONTENT)
            val childHeightSpec = getChildMeasureSpec(heightSpec,
                paddingTop + paddingBottom + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0),
                lp?.height ?: LayoutParams.WRAP_CONTENT)
            child.measure(childWidthSpec, childHeightSpec)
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

/**
 * Show a dialog whose positive button only dismisses when [onPositive]
 * returns true — validation errors keep the dialog (and typed input) open
 * instead of AlertDialog's default dismiss-on-tap losing the entry.
 */
/** Padded wrapper so a single dialog input does not touch the dialog edges. */
fun Context.dialogField(field: View): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(20), dp(8), dp(20), dp(4))
    addView(field)
}

fun AlertDialog.showValidated(onPositive: () -> Boolean) {
    setOnShowListener {
        getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
            if (onPositive()) dismiss()
        }
    }
    show()
}

/** Scroll the enclosing ScrollView back to the top (after a rebuild). */
fun View.scrollParentToTop() {
    post { (parent as? ScrollView)?.smoothScrollTo(0, 0) }
}

/** Friendly empty state: icon in a tonal circle, title, supporting text. */
fun Context.emptyState(icon: String, title: String, subtitle: String): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(24), dp(28), dp(24), dp(28))
        addView(FrameLayout(this@emptyState).apply {
            background = rounded(Theme.primaryContainer(this@emptyState), dp(999).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply { bottomMargin = dp(12) }
            addView(IconView(this@emptyState, icon, Theme.primary(this@emptyState)).apply {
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
        background = ripple(rounded(Theme.card(this@iconButton), dp(999).toFloat(),
            Theme.outline(this@iconButton), dp(1)),
            Color.argb(40, 128, 160, 220))
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        addView(IconView(this@iconButton, icon, Theme.text(this@iconButton)).apply {
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        })
        setOnClickListener { hapticTap(); onClick() }
    }

/**
 * Crisp line icons drawn on canvas (24-unit grid, 1.9 stroke, round caps) so the
 * app needs no icon font or image assets. Names: notes, todo, expense, calc,
 * timer, vault, habit, bill, voice, level, ruler, speed, secure, recorder,
 * screen, settings, search, back, star, check, mic, play, stop, bell, shield.
 */
class IconView(ctx: Context, private val name: String, color: Int) : View(ctx) {
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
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
            "plus" -> { line(12f, 5f, 12f, 19f); line(5f, 12f, 19f, 12f) }
            "close" -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
            "chevron" -> moveLine(listOf(9f to 5f, 16f to 12f, 9f to 19f))
            "download" -> { line(12f, 4f, 12f, 15f)
                moveLine(listOf(7f to 10.5f, 12f to 15.5f, 17f to 10.5f))
                line(5f, 20f, 19f, 20f) }
            "upload" -> { line(12f, 15f, 12f, 4f)
                moveLine(listOf(7f to 8.5f, 12f to 3.5f, 17f to 8.5f))
                line(5f, 20f, 19f, 20f) }
            "info" -> { circle(12f, 12f, 8.5f); circle(12f, 8.2f, 1.1f, filled = true)
                line(12f, 11.5f, 12f, 16.5f) }
            "palette" -> { circle(12f, 12f, 8.5f)
                circle(8.5f, 9.5f, 1.2f, filled = true); circle(15.5f, 9.5f, 1.2f, filled = true)
                circle(9f, 15.5f, 1.2f, filled = true)
                path { moveTo(x(15f), x(16.5f)); arcTo(RectF(x(13f), x(14.5f), x(17f), x(18.5f)), 0f, 180f) } }
            "home" -> { moveLine(listOf(4.5f to 11f, 12f to 4.5f, 19.5f to 11f))
                path { moveTo(x(6.5f), x(9.5f)); lineTo(x(6.5f), x(20f)); lineTo(x(17.5f), x(20f))
                    lineTo(x(17.5f), x(9.5f)) }
                rect(10f, 14.5f, 14f, 20f, 1f) }
            "trash" -> { line(4.5f, 6.5f, 19.5f, 6.5f)
                path { moveTo(x(6.5f), x(6.5f)); lineTo(x(7.5f), x(20f)); lineTo(x(16.5f), x(20f))
                    lineTo(x(17.5f), x(6.5f)) }
                line(9.5f, 6.5f, 9.5f, 4f); line(14.5f, 6.5f, 14.5f, 4f); line(9.5f, 4f, 14.5f, 4f)
                line(10f, 10f, 10.4f, 16.5f); line(14f, 10f, 13.6f, 16.5f) }
            "edit" -> { moveLine(listOf(4.5f to 19.5f, 5.5f to 15f, 16f to 4.5f, 19.5f to 8f, 9f to 18.5f, 4.5f to 19.5f))
                line(13.5f, 7f, 17f, 10.5f) }
            "calendar" -> { rect(4f, 6f, 20f, 20f, 2f); line(4f, 10.5f, 20f, 10.5f)
                line(8.5f, 3.5f, 8.5f, 8f); line(15.5f, 3.5f, 15.5f, 8f)
                circle(12f, 15.5f, 1.2f, filled = true) }
            "clock" -> { circle(12f, 12f, 8.5f); line(12f, 7.5f, 12f, 12f); line(12f, 12f, 15.5f, 14f) }
            "person" -> { circle(12f, 8f, 3.8f)
                path { moveTo(x(5f), x(20.5f))
                    arcTo(RectF(x(5f), x(13.5f), x(19f), x(27.5f)), 180f, 180f) } }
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

/**
 * The user's own name, shown in the Home greeting and Settings preview.
 * Stored in the same "kd" SharedPreferences as everything else
 * ("user_name"); "name_prompt_done" remembers that the one-time
 * first-open question was answered or skipped, so it never nags again.
 * No name is ever assumed: unset means the greeting has no name.
 */
object UserProfile {
    fun name(ctx: Context): String =
        Theme.prefs(ctx).getString("user_name", "")?.trim().orEmpty()

    fun setName(ctx: Context, name: String) {
        Theme.prefs(ctx).edit()
            .putString("user_name", name.trim())
            .putBoolean("name_prompt_done", true)
            .apply()
    }

    /** Skip / dismiss the one-time question without setting a name. */
    fun skipNamePrompt(ctx: Context) {
        Theme.prefs(ctx).edit().putBoolean("name_prompt_done", true).apply()
    }

    fun shouldAskName(ctx: Context): Boolean =
        name(ctx).isEmpty() && !Theme.prefs(ctx).getBoolean("name_prompt_done", false)
}

/**
 * Ask for the user's name. [firstTime] shows a Skip button and an empty
 * entry is rejected (Skip is the way out); from Settings an empty entry
 * clears the name instead. [onDone] runs after save/skip/cancel.
 */
fun Activity.askNameDialog(firstTime: Boolean, onDone: () -> Unit) {
    val field = input("Your name").apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        setText(UserProfile.name(this@askNameDialog))
        setSelection(text.length)
        contentDescription = "Your name"
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle(if (firstTime) "Welcome to KD Daily" else "Your name")
        .setMessage(
            if (firstTime) "What is your name? It will be shown in the greeting on Home. " +
                "You can change it anytime in Settings."
            else "Shown in the greeting on Home. Leave it empty to remove your name."
        )
        .setView(dialogField(field))
        .setPositiveButton("Save", null)
        .setNegativeButton(if (firstTime) "Skip" else "Cancel") { _, _ ->
            if (firstTime) UserProfile.skipNamePrompt(this)
            onDone()
        }
        .setOnCancelListener {
            if (firstTime) UserProfile.skipNamePrompt(this)
            onDone()
        }
        .create()
    dialog.showValidated {
        val entered = field.text.toString().trim()
        if (firstTime && entered.isEmpty()) {
            toast("Please enter your name, or tap Skip")
            false
        } else {
            UserProfile.setName(this, entered)
            hapticConfirm()
            onDone()
            true
        }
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

// ---------------------------------------------------------------------------
// Polish helpers: haptics, transitions, Canvas charts (no library needed).
// Preference keys: "haptics" ("off"|"light"|"normal", default "light"),
// "animations" (Boolean, default true; false = reduced motion).
// ---------------------------------------------------------------------------

fun animationsEnabled(ctx: Context): Boolean {
    if (!Theme.prefs(ctx).getBoolean("animations", true)) return false
    return try {
        android.provider.Settings.Global.getFloat(
            ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) != 0f
    } catch (e: Exception) { true }
}

/** Gentle fade + slide-in (220ms). No-op when animations are reduced/off. */
fun View.animateIn() {
    if (!animationsEnabled(context)) return
    alpha = 0f
    translationY = context.dp(12).toFloat()
    animate().alpha(1f).translationY(0f).setDuration(220)
        .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
}

/** Start an activity with the standard fade transition (respects reduced motion). */
fun Activity.startWithTransition(intent: Intent) {
    startActivity(intent)
    if (animationsEnabled(this)) {
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }
}

/** Light tap feedback for buttons/chips/toggles. Respects the "haptics" setting. */
fun View.hapticTap() {
    when (Theme.prefs(context).getString("haptics", "light")) {
        "off" -> return
        "normal" -> performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        else -> performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }
}

/** Stronger confirm feedback (tick done, delete confirmed). Respects "haptics". */
fun Context.hapticConfirm() {
    val mode = Theme.prefs(this).getString("haptics", "light")
    if (mode == "off") return
    try {
        val vibrator = getSystemService(Vibrator::class.java) ?: return
        if (mode == "normal") {
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 30, 60, 30), -1))
        } else {
            vibrator.vibrate(VibrationEffect.createOneShot(18, 90))
        }
    } catch (e: Exception) { /* haptics are optional */ }
}

/** Indian digit grouping: ₹1,00,000. Whole rupees when there are no paise. */
fun fmtMoney(v: Double): String {
    val neg = v < 0
    val abs = kotlin.math.abs(v)
    val whole = abs.toLong()
    val paise = Math.round((abs - whole) * 100).toInt()
    val digits = whole.toString()
    val grouped = if (digits.length <= 3) digits else {
        val head = digits.dropLast(3); val tail = digits.takeLast(3)
        val parts = mutableListOf<String>()
        var rest = head
        while (rest.length > 2) { parts.add(0, rest.takeLast(2)); rest = rest.dropLast(2) }
        if (rest.isNotEmpty()) parts.add(0, rest)
        (parts + tail).joinToString(",")
    }
    val base = "₹$grouped" + if (paise > 0) ".%02d".format(paise) else ""
    return if (neg) "-$base" else base
}

/** One chart series entry. Colour defaults are filled in by the chart views. */
data class ChartSlice(val label: String, val value: Float, val color: Int = 0)

/** Default chart palette (category-style hues, readable in light and dark). */
fun chartPalette(ctx: Context): List<Int> = listOf(
    Theme.primary(ctx),
    Theme.categoryColor(ctx, "Money"),
    Theme.categoryColor(ctx, "Tools"),
    Theme.categoryColor(ctx, "Recording"),
    Theme.categoryColor(ctx, "Security"),
    Theme.secondary(ctx),
    Theme.amber,
    Theme.sub(ctx)
)

private fun sliceColor(ctx: Context, slice: ChartSlice, index: Int): Int =
    if (slice.color != 0) slice.color else chartPalette(ctx)[index % 8]

/** Vertical bar chart drawn on Canvas. Labels under bars, value on top. */
class BarChartView(ctx: Context, private val slices: List<ChartSlice>) : View(ctx) {
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; typeface = medium()
    }
    init {
        contentDescription = slices.joinToString(", ") { "${it.label} ${it.value.toInt()}" }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (slices.isEmpty()) return
        val max = slices.maxOf { it.value }.coerceAtLeast(1f)
        val labelH = context.dp(20).toFloat()
        val valueH = context.dp(18).toFloat()
        val chartH = height - labelH - valueH
        val slot = width.toFloat() / slices.size
        val barW = minOf(slot * 0.55f, context.dp(44).toFloat())
        textPaint.textSize = context.dp(11).toFloat()
        slices.forEachIndexed { i, slice ->
            val cx = slot * i + slot / 2f
            val barH = (slice.value / max) * chartH
            val top = valueH + (chartH - barH)
            barPaint.color = sliceColor(context, slice, i)
            canvas.drawRoundRect(
                RectF(cx - barW / 2, top, cx + barW / 2, valueH + chartH),
                context.dp(6).toFloat(), context.dp(6).toFloat(), barPaint
            )
            textPaint.color = Theme.text(context)
            if (slice.value > 0) canvas.drawText(
                if (slice.value % 1f == 0f) slice.value.toInt().toString()
                else "%.1f".format(slice.value),
                cx, top - context.dp(5), textPaint
            )
            textPaint.color = Theme.sub(context)
            var label = slice.label
            while (label.length > 1 && textPaint.measureText(label) > slot - context.dp(6)) {
                label = label.dropLast(1)
            }
            if (label.length < slice.label.length) label = label.dropLast(1) + "…"
            canvas.drawText(label, cx, height - context.dp(5).toFloat(), textPaint)
        }
    }
}

fun Context.barChart(slices: List<ChartSlice>, heightDp: Int = 180): BarChartView =
    BarChartView(this, slices).apply {
        layoutParams = LinearLayout.LayoutParams(-1, dp(heightDp)).apply {
            topMargin = dp(8); bottomMargin = dp(8)
        }
    }

/** Donut (pie) chart with centre text. Pair with a legend of labels + values. */
class DonutChartView(
    ctx: Context, private val slices: List<ChartSlice>, private val centerText: String = ""
) : View(ctx) {
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; typeface = bold()
    }
    init {
        val total = slices.sumOf { it.value.toDouble() }
        contentDescription = if (total <= 0) "No data" else slices.joinToString(", ") {
            "${it.label} ${Math.round(it.value / total * 100)} percent"
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val total = slices.sumOf { it.value.toDouble() }.toFloat()
        val size = minOf(width, height).toFloat()
        val stroke = size * 0.16f
        arcPaint.strokeWidth = stroke
        val inset = stroke / 2 + context.dp(4)
        val rect = RectF(
            width / 2f - size / 2 + inset, height / 2f - size / 2 + inset,
            width / 2f + size / 2 - inset, height / 2f + size / 2 - inset
        )
        if (total <= 0f) {
            arcPaint.color = Theme.surfaceVariant(context)
            canvas.drawArc(rect, 0f, 360f, false, arcPaint)
        } else {
            var start = -90f
            slices.forEachIndexed { i, slice ->
                if (slice.value <= 0f) return@forEachIndexed
                val sweep = slice.value / total * 360f
                arcPaint.color = sliceColor(context, slice, i)
                // 2-degree gap between slices when there is more than one.
                val gap = if (slices.count { it.value > 0 } > 1) 2f else 0f
                canvas.drawArc(rect, start + gap / 2, (sweep - gap).coerceAtLeast(1f), false, arcPaint)
                start += sweep
            }
        }
        if (centerText.isNotEmpty()) {
            textPaint.color = Theme.text(context)
            textPaint.textSize = size * 0.13f
            val fm = textPaint.fontMetrics
            canvas.drawText(centerText, width / 2f,
                height / 2f - (fm.ascent + fm.descent) / 2, textPaint)
        }
    }
}

fun Context.donutChart(slices: List<ChartSlice>, centerText: String = "",
                       sizeDp: Int = 190): DonutChartView =
    DonutChartView(this, slices, centerText).apply {
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8); bottomMargin = dp(8)
        }
    }

/**
 * Habit-style heatmap: one cell per day, 7 rows (weekdays), oldest first.
 * [intensity] values 0 (none) .. 3 (strong). Colour defaults to primary.
 */
class HeatmapView(
    ctx: Context, private val intensity: List<Int>, private val color: Int = 0
) : View(ctx) {
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    init {
        val done = intensity.count { it > 0 }
        contentDescription = "$done of ${intensity.size} days done"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val cols = (intensity.size + 6) / 7
        val cell = context.dp(15)
        val gap = context.dp(4)
        val w = if (cols == 0) 0 else cols * cell + (cols - 1) * gap
        val h = 7 * cell + 6 * gap
        setMeasuredDimension(
            resolveSize(w, widthSpec), resolveSize(h, heightSpec)
        )
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val base = if (color != 0) color else Theme.primary(context)
        val cell = context.dp(15).toFloat()
        val gap = context.dp(4).toFloat()
        val alphas = intArrayOf(0, 90, 170, 255)
        intensity.forEachIndexed { i, level ->
            val col = i / 7; val row = i % 7
            val left = col * (cell + gap); val top = row * (cell + gap)
            cellPaint.color = if (level <= 0) Theme.surfaceVariant(context)
                else Color.argb(alphas[level.coerceIn(0, 3)],
                    Color.red(base), Color.green(base), Color.blue(base))
            canvas.drawRoundRect(
                RectF(left, top, left + cell, top + cell),
                context.dp(4).toFloat(), context.dp(4).toFloat(), cellPaint
            )
        }
    }
}

fun Context.heatmap(intensity: List<Int>, color: Int = 0): HeatmapView =
    HeatmapView(this, intensity, color).apply {
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
            topMargin = dp(8); bottomMargin = dp(8)
        }
    }

/** Circular progress ring with centre text (e.g. habit x/y, budget %). */
class ProgressRingView(
    ctx: Context, private val progress: Float, private val centerText: String = "",
    private val color: Int = 0
) : View(ctx) {
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; typeface = bold()
    }
    init {
        contentDescription = centerText.ifEmpty { "${Math.round(progress * 100)} percent" }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        val stroke = size * 0.11f
        ringPaint.strokeWidth = stroke
        val inset = stroke / 2 + context.dp(2)
        val rect = RectF(
            width / 2f - size / 2 + inset, height / 2f - size / 2 + inset,
            width / 2f + size / 2 - inset, height / 2f + size / 2 - inset
        )
        ringPaint.color = Theme.surfaceVariant(context)
        canvas.drawArc(rect, 0f, 360f, false, ringPaint)
        if (progress > 0f) {
            ringPaint.color = if (color != 0) color else Theme.primary(context)
            canvas.drawArc(rect, -90f, progress.coerceIn(0f, 1f) * 360f, false, ringPaint)
        }
        if (centerText.isNotEmpty()) {
            textPaint.color = Theme.text(context)
            textPaint.textSize = size * 0.26f
            val fm = textPaint.fontMetrics
            canvas.drawText(centerText, width / 2f,
                height / 2f - (fm.ascent + fm.descent) / 2, textPaint)
        }
    }
}

fun Context.progressRing(progress: Float, centerText: String = "",
                         sizeDp: Int = 72, color: Int = 0): ProgressRingView =
    ProgressRingView(this, progress, centerText, color).apply {
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

// ---------------------------------------------------------------------------
// Today summary data — shared by Home and the home-screen widgets.
// Reads existing Store data only (todos / habits / bills / expenses);
// never touches Password Wallet or Secure Notes.
// ---------------------------------------------------------------------------
object TodaySummary {
    data class Summary(
        val dueToday: Int,
        val overdue: Int,
        val openTasks: Int,
        val habitsDone: Int,
        val habitsTotal: Int,
        val nextName: String?,
        val nextAt: Long,
        val nextIsBill: Boolean,
        val spentToday: Double,
        val incomeToday: Double
    )

    fun todayKey(cal: Calendar = Calendar.getInstance()): String =
        "%04d-%02d-%02d".format(
            cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))

    fun startOfToday(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun dueOf(t: org.json.JSONObject): Long =
        t.optLong("dueAt", 0).takeIf { it > 0 } ?: t.optLong("remindAt", 0)

    fun compute(ctx: Context): Summary {
        val start = startOfToday()
        val end = start + 24L * 60 * 60 * 1000
        val now = System.currentTimeMillis()

        val todos = Store.list(ctx, "todos")
        val open = todos.filter { !it.optBoolean("done") }
        val dueToday = open.count { dueOf(it) in start until end }
        val overdue = open.count { val at = dueOf(it); at in 1 until start }

        val today = todayKey()
        val habits = Store.list(ctx, "habits")
        val habitsDone = habits.count { h ->
            val days = h.optJSONArray("days")
            val ticked = days != null && (0 until days.length()).any { days.optString(it) == today }
            val target = h.optDouble("target", 0.0)
            val value = h.optJSONObject("values")?.optDouble(today, 0.0) ?: 0.0
            ticked || (target > 0 && value >= target)
        }

        // Next bill/birthday, else next task reminder.
        var nextName: String? = null
        var nextAt = Long.MAX_VALUE
        var nextIsBill = true
        Store.list(ctx, "bills").forEach { b ->
            if (b.optBoolean("finished")) return@forEach
            val next = b.optLong("date")
            if (next > now && next < nextAt) {
                nextAt = next; nextName = b.optString("name"); nextIsBill = true
            }
        }
        if (nextName == null) {
            open.forEach { t ->
                val at = dueOf(t)
                if (at > now && at < nextAt) {
                    nextAt = at; nextName = t.optString("title"); nextIsBill = false
                }
            }
        }

        var spent = 0.0; var income = 0.0
        Store.list(ctx, "expenses").forEach { e ->
            if (e.optLong("at") in start until end && e.optString("type") != "transfer") {
                if (e.optBoolean("income") || e.optString("type") == "income") income += e.optDouble("amount")
                else spent += e.optDouble("amount")
            }
        }

        return Summary(
            dueToday = dueToday, overdue = overdue, openTasks = open.size,
            habitsDone = habitsDone, habitsTotal = habits.size,
            nextName = nextName, nextAt = if (nextName == null) 0 else nextAt,
            nextIsBill = nextIsBill, spentToday = spent, incomeToday = income
        )
    }

    /** "Today 9:00 AM" / "Tomorrow" / "5 Jan" style label for the next reminder. */
    fun whenLabel(at: Long): String {
        if (at <= 0) return ""
        val start = startOfToday()
        val day = 24L * 60 * 60 * 1000
        val time = java.text.SimpleDateFormat("h:mm a", Locale.ENGLISH).format(Date(at))
        return when {
            at < start + day -> "Today $time"
            at < start + 2 * day -> "Tomorrow $time"
            else -> java.text.SimpleDateFormat("d MMM, h:mm a", Locale.ENGLISH).format(Date(at))
        }
    }
}
