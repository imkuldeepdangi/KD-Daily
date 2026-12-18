package com.kuldeep.kddaily

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** Indian digit grouping: 100000 -> 1,00,000 */
fun indianFormat(v: Double, decimals: Int = 2): String {
    val neg = v < 0
    val a = abs(v)
    val whole = a.toLong()
    val frac = a - whole
    var s = whole.toString()
    if (s.length > 3) {
        val last3 = s.takeLast(3)
        var rest = s.dropLast(3)
        val parts = mutableListOf<String>()
        while (rest.length > 2) { parts.add(0, rest.takeLast(2)); rest = rest.dropLast(2) }
        if (rest.isNotEmpty()) parts.add(0, rest)
        s = parts.joinToString(",") + "," + last3
    }
    val out = if (decimals > 0) {
        val f = String.format(Locale.ENGLISH, "%." + decimals + "f", frac)
            .substringAfter(".")
        "$s.$f"
    } else s
    return if (neg) "-$out" else out
}

fun money(v: Double): String = "\u20B9" + indianFormat(v, 2)
fun money0(v: Double): String = "\u20B9" + indianFormat(v, 0)

/** Old versions stored Hindi category names; show them in English. */
fun categoryLabel(raw: String): String = when (raw) {
    "Khana" -> "Food"
    else -> raw
}

/** Small canvas bar chart (no library). Values >= 0. */
class ExpenseBarChartView(ctx: Context, private val data: List<Pair<String, Double>>,
                   private val barColor: Int) : View(ctx) {
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = barColor }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.sub(ctx); textSize = 11f * resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
    }
    private val valTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Theme.text(ctx); textSize = 11f * resources.displayMetrics.density
        textAlign = Paint.Align.CENTER; typeface = bold()
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (data.isEmpty()) return
        val maxV = max(1.0, data.maxOf { it.second })
        val slot = width.toFloat() / data.size
        val topPad = 22f * resources.displayMetrics.density
        val bottomPad = 20f * resources.displayMetrics.density
        val chartH = height - topPad - bottomPad
        data.forEachIndexed { i, (label, v) ->
            val h = (v / maxV).toFloat() * chartH
            val cx = slot * i + slot / 2f
            val bw = minOf(slot * 0.55f, 44f * resources.displayMetrics.density)
            val top = topPad + (chartH - h)
            canvas.drawRoundRect(RectF(cx - bw / 2, top, cx + bw / 2, topPad + chartH),
                6f, 6f, bar)
            canvas.drawText(shortMoney(v), cx, top - 6f, valTxt)
            var lbl = label
            while (lbl.length > 1 && txt.measureText(lbl) > slot - 6f) {
                lbl = lbl.dropLast(1)
            }
            if (lbl.length < label.length) lbl = lbl.dropLast(1) + "\u2026"
            canvas.drawText(lbl, cx, height - 4f, txt)
        }
    }
    private fun shortMoney(v: Double): String = when {
        v >= 100000 -> "\u20B9" + indianFormat(v / 100000, 1) + "L"
        v >= 1000 -> "\u20B9" + indianFormat(v / 1000, 1) + "k"
        else -> money0(v)
    }
}

/** Horizontal budget progress bar; colour turns amber at 80%, red at 100%. */
class ProgressBarView(ctx: Context, private val fraction: Float) : View(ctx) {
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.surfaceVariant(ctx) }
    private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = when {
            fraction >= 1f -> Theme.error(ctx)
            fraction >= 0.8f -> Theme.amber
            else -> Theme.secondary(ctx)
        }
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = height / 2f
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, bg)
        val w = width * fraction.coerceIn(0f, 1f)
        if (w > 0) canvas.drawRoundRect(RectF(0f, 0f, w, height.toFloat()), r, r, fg)
    }
}

/**
 * Expense Tracker (deep).
 *
 * Data compatibility: entries stay in Store key "expenses" with the old fields
 * (id, amount, income, category, note, at). New optional fields: account
 * (missing = "Cash", so old entries count under Cash), type
 * (expense/income/transfer; missing = derived from income), toAccount
 * (transfers), tags. Nothing is rewritten on upgrade, so no data loss.
 * Accounts: Store "expense_accounts"; categories: "expense_categories";
 * per-category budgets: "expense_budgets"; recurring: "expense_recurring".
 */
class ExpenseActivity : Activity() {
    private lateinit var body: LinearLayout
    private var tab = "Overview"          // Overview | Add | Reports
    private var settingsSection: String? = null // budget|recurring|categories|accounts|csv (from Settings)
    private var entryType = "expense"     // expense | income | transfer
    private var category = "Food"
    private var account = "Cash"
    private var toAccount = "Bank"
    private var searchQuery = ""
    private var filterType = "All"
    private var filterAccount = "All"
    private var filterRange = "All time"
    private var pendingImport: List<JSONObject>? = null
    private var quickAdd = false

    private fun prefs() = getSharedPreferences("kd", Context.MODE_PRIVATE)
    private fun monthStart(): Int = prefs().getInt("exp_month_start", 1).coerceIn(1, 28)
    private fun defaultAccount(): String =
        prefs().getString("exp_default_account", "Cash") ?: "Cash"

    // ---------- data helpers ----------
    private fun entries(): MutableList<JSONObject> = Store.list(this, "expenses")
    private fun typeOf(e: JSONObject): String {
        val t = e.optString("type", "")
        if (t.isNotEmpty()) return t
        return if (e.optBoolean("income")) "income" else "expense"
    }
    private fun accountOf(e: JSONObject): String =
        e.optString("account", "").ifEmpty { "Cash" }

    private fun accounts(): MutableList<JSONObject> {
        val list = Store.list(this, "expense_accounts")
        if (list.isEmpty()) {
            listOf("Cash", "Bank", "UPI-Wallet", "Credit Card").forEach { name ->
                list.add(JSONObject().apply {
                    put("name", name); put("opening", 0.0)
                    put("archived", false); put("hidden", false)
                })
            }
            Store.saveList(this, "expense_accounts", list)
        }
        return list
    }
    private fun saveAccounts(list: List<JSONObject>) =
        Store.saveList(this, "expense_accounts", list)
    private fun visibleAccounts(): List<JSONObject> =
        accounts().filter { !it.optBoolean("archived") && !it.optBoolean("hidden") }

    private fun balanceOf(name: String, all: List<JSONObject>): Double {
        var bal = accounts().firstOrNull { it.optString("name") == name }
            ?.optDouble("opening", 0.0) ?: 0.0
        all.forEach { e ->
            val amt = e.optDouble("amount")
            when (typeOf(e)) {
                "income" -> if (accountOf(e) == name) bal += amt
                "expense" -> if (accountOf(e) == name) bal -= amt
                "transfer" -> {
                    if (accountOf(e) == name) bal -= amt
                    if (e.optString("toAccount") == name) bal += amt
                }
            }
        }
        return bal
    }

    private fun categories(): MutableList<JSONObject> {
        val list = Store.list(this, "expense_categories")
        if (list.isEmpty()) {
            val defaults = listOf(
                "Food" to "#F2A93B", "Travel" to "#0B7A66", "Shopping" to "#5546C8",
                "Bills" to "#B3261E", "Health" to "#1E88E5", "Salary" to "#2E7D32",
                "Other" to "#757575"
            )
            defaults.forEach { (n, c) ->
                list.add(JSONObject().apply { put("name", n); put("color", c) })
            }
            Store.saveList(this, "expense_categories", list)
        }
        return list
    }
    private fun categoryColor(name: String): Int {
        val hex = categories().firstOrNull { it.optString("name") == name }
            ?.optString("color", "#757575") ?: "#757575"
        return try { Color.parseColor(hex) } catch (e: Exception) { Color.GRAY }
    }

    /** Current budget period [start, end) based on the month-start setting. */
    private fun period(offsetMonths: Int = 0): Pair<Long, Long> {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (get(Calendar.DAY_OF_MONTH) < monthStart()) add(Calendar.MONTH, -1)
            set(Calendar.DAY_OF_MONTH, monthStart())
            add(Calendar.MONTH, offsetMonths)
        }
        val start = cal.timeInMillis
        cal.add(Calendar.MONTH, 1)
        return start to cal.timeInMillis
    }
    private fun inPeriod(e: JSONObject, p: Pair<Long, Long>): Boolean =
        e.optLong("at") in p.first until p.second

    private fun periodTotals(all: List<JSONObject>, p: Pair<Long, Long>): Pair<Double, Double> {
        var inc = 0.0; var exp = 0.0
        all.filter { inPeriod(it, p) }.forEach { e ->
            when (typeOf(e)) {
                "income" -> inc += e.optDouble("amount")
                "expense" -> exp += e.optDouble("amount")
                // transfers are neither income nor expense (no double count)
            }
        }
        return inc to exp
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Expense Tracker")
        settingsSection = intent?.getStringExtra("settings_section")
        account = defaultAccount()
        // Quick-add (home FAB / shortcut): extra "quick_add" opens the Add tab;
        // optional prefills: quick_amount, quick_note, quick_category, quick_income.
        if (intent?.getStringExtra("quick_add") != null) {
            quickAdd = true
            tab = "Add"
            if (intent.getBooleanExtra("quick_income", false)) entryType = "income"
            intent.getStringExtra("quick_category")?.let { category = it }
        }
        processRecurring(autoOnly = true)
        show()
        checkBudgetAlerts(notify = true)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        settingsSection = intent?.getStringExtra("settings_section")
        if (settingsSection != null) show()
        else if (intent?.getStringExtra("quick_add") != null) {
            quickAdd = true; tab = "Add"; show()
        }
    }

    // ---------- recurring ----------
    private fun recurring(): MutableList<JSONObject> = Store.list(this, "expense_recurring")

    private fun advance(cal: Calendar, freq: String) {
        when (freq) {
            "daily" -> cal.add(Calendar.DAY_OF_YEAR, 1)
            "weekly" -> cal.add(Calendar.WEEK_OF_YEAR, 1)
            "yearly" -> cal.add(Calendar.YEAR, 1)
            else -> cal.add(Calendar.MONTH, 1)
        }
    }

    /** Auto-add due recurring entries; confirm-first ones stay for the UI card. */
    private fun processRecurring(autoOnly: Boolean) {
        val now = System.currentTimeMillis()
        val list = recurring()
        var changed = false
        val all = entries()
        var added = 0
        list.forEach { r ->
            if (!r.optBoolean("active", true)) return@forEach
            var guard = 0
            while (r.optLong("nextAt") in 1..now && guard < 60) {
                guard++
                if (r.optBoolean("autoAdd") || !autoOnly) {
                    if (r.optBoolean("autoAdd")) {
                        all.add(0, JSONObject().apply {
                            put("id", System.currentTimeMillis() + added)
                            put("amount", r.optDouble("amount"))
                            put("income", r.optBoolean("income"))
                            put("type", if (r.optBoolean("income")) "income" else "expense")
                            put("category", r.optString("category", "Other"))
                            put("note", r.optString("note"))
                            put("account", r.optString("account", "Cash"))
                            put("tags", r.optString("tags"))
                            put("at", r.optLong("nextAt"))
                        })
                        added++
                    }
                    val cal = Calendar.getInstance().apply { timeInMillis = r.optLong("nextAt") }
                    advance(cal, r.optString("freq", "monthly"))
                    r.put("nextAt", cal.timeInMillis)
                    changed = true
                } else break
            }
            scheduleRecurringReminder(r)
        }
        if (added > 0) Store.saveList(this, "expenses", all)
        if (changed) Store.saveList(this, "expense_recurring", list)
        if (added > 0) toast("$added recurring ${if (added == 1) "entry" else "entries"} added")
    }

    private fun scheduleRecurringReminder(r: JSONObject) {
        val next = r.optLong("nextAt")
        val id = 400000 + (r.optLong("id") % 80000).toInt()
        if (next > System.currentTimeMillis() && r.optBoolean("active", true)) {
            Remind.schedule(this, id, next, "Planned entry due",
                "${r.optString("note").ifEmpty { r.optString("category") }} \u00B7 ${money(r.optDouble("amount"))}")
        } else Remind.cancel(this, id)
    }

    private fun dueConfirm(): List<JSONObject> {
        val now = System.currentTimeMillis()
        return recurring().filter {
            it.optBoolean("active", true) && !it.optBoolean("autoAdd") &&
                it.optLong("nextAt") in 1..now
        }
    }

    private fun confirmRecurring(r: JSONObject, add: Boolean) {
        val list = recurring()
        val item = list.firstOrNull { it.optLong("id") == r.optLong("id") } ?: return
        if (add) {
            val all = entries()
            all.add(0, JSONObject().apply {
                put("id", System.currentTimeMillis())
                put("amount", item.optDouble("amount"))
                put("income", item.optBoolean("income"))
                put("type", if (item.optBoolean("income")) "income" else "expense")
                put("category", item.optString("category", "Other"))
                put("note", item.optString("note"))
                put("account", item.optString("account", "Cash"))
                put("tags", item.optString("tags"))
                put("at", System.currentTimeMillis())
            })
            Store.saveList(this, "expenses", all)
        }
        val cal = Calendar.getInstance().apply { timeInMillis = item.optLong("nextAt") }
        advance(cal, item.optString("freq", "monthly"))
        if (cal.timeInMillis <= System.currentTimeMillis()) {
            // Skipped/confirmed late: jump to the next future occurrence.
            var guard = 0
            while (cal.timeInMillis <= System.currentTimeMillis() && guard < 60) {
                advance(cal, item.optString("freq", "monthly")); guard++
            }
        }
        item.put("nextAt", cal.timeInMillis)
        Store.saveList(this, "expense_recurring", list)
        scheduleRecurringReminder(item)
        show()
    }

    // ---------- budget alerts ----------
    private fun budgetTotal(): Double =
        prefs().getString("exp_budget_total", "0")?.toDoubleOrNull() ?: 0.0
    private fun categoryBudgets(): MutableList<JSONObject> =
        Store.list(this, "expense_budgets")

    /** Returns alert lines for the current period (80% / 100% crossed). */
    private fun budgetAlerts(): List<String> {
        val all = entries()
        val p = period()
        val (_, exp) = periodTotals(all, p)
        val out = mutableListOf<String>()
        val total = budgetTotal()
        if (total > 0) {
            val pct = (exp / total * 100).toInt()
            if (pct >= 100) out.add("Monthly budget exceeded: ${money0(exp)} of ${money0(total)} ($pct%)")
            else if (pct >= 80) out.add("Monthly budget $pct% used: ${money0(exp)} of ${money0(total)}")
        }
        categoryBudgets().forEach { b ->
            val limit = b.optDouble("limit")
            if (limit <= 0) return@forEach
            val cat = b.optString("category")
            val spent = all.filter {
                inPeriod(it, p) && typeOf(it) == "expense" &&
                    categoryLabel(it.optString("category")) == cat
            }.sumOf { it.optDouble("amount") }
            val pct = (spent / limit * 100).toInt()
            if (pct >= 100) out.add("$cat budget exceeded: ${money0(spent)} of ${money0(limit)} ($pct%)")
            else if (pct >= 80) out.add("$cat budget $pct% used: ${money0(spent)} of ${money0(limit)}")
        }
        return out
    }

    private fun checkBudgetAlerts(notify: Boolean) {
        if (!notify || !prefs().getBoolean("exp_budget_alerts", true)) return
        val alerts = budgetAlerts()
        if (alerts.isEmpty()) return
        val key = "exp_budget_notified_" + period().first
        val level = if (alerts.any { it.contains("exceeded") }) 100 else 80
        if (prefs().getInt(key, 0) >= level) return
        prefs().edit().putInt(key, level).apply()
        Remind.ensureChannel(this)
        val open = PendingIntent.getActivity(this, 410001,
            Intent(this, ExpenseActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, Remind.CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Budget alert")
            .setContentText(alerts.first())
            .setStyle(Notification.BigTextStyle().bigText(alerts.joinToString("\n")))
            .setContentIntent(open).setAutoCancel(true).build()
        try {
            getSystemService(android.app.NotificationManager::class.java).notify(410001, n)
        } catch (e: SecurityException) { /* notifications off */ }
    }

    // ---------- UI ----------
    private fun show() {
        body.removeAllViews()
        if (settingsSection != null) { showManage(settingsSection); return }
        val tabs = flowRow()
        listOf("Overview", "Add", "Reports").forEach { t ->
            tabs.addView(chip(t, tab == t) { tab = t; show() })
        }
        body.addView(tabs)
        when (tab) {
            "Add" -> showAdd()
            "Reports" -> showReports()
            else -> showOverview()
        }
    }

    private fun statCols(pairs: List<Pair<String, String>>, onTonal: Boolean): LinearLayout {
        val cols = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0)
        }
        pairs.forEach { (title, value) ->
            cols.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                addView(TextView(this@ExpenseActivity).apply {
                    text = title; textSize = 12f
                    setTextColor(if (onTonal) Theme.onPrimaryContainer(this@ExpenseActivity)
                        else Theme.sub(this@ExpenseActivity))
                })
                addView(TextView(this@ExpenseActivity).apply {
                    text = value; textSize = 16f; typeface = bold()
                    setTextColor(if (onTonal) Theme.onPrimaryContainer(this@ExpenseActivity)
                        else Theme.text(this@ExpenseActivity))
                    setPadding(0, dp(2), 0, 0)
                })
            })
        }
        return cols
    }

    private fun showOverview() {
        val all = entries()
        val p = period()
        val (income, expense) = periodTotals(all, p)
        val fmt = SimpleDateFormat("d MMM", Locale.ENGLISH)
        val summary = tonalCard()
        summary.addView(label(
            "This period (${fmt.format(Date(p.first))} \u2013 ${fmt.format(Date(p.second - 86400000))})",
            13f, bold = true, color = Theme.onPrimaryContainer(this)))
        summary.addView(statCols(listOf(
            "Income" to money0(income), "Spent" to money0(expense),
            "Saved" to money0(income - expense)), onTonal = true))
        body.addView(summary)

        budgetAlerts().forEach { line ->
            val c = card()
            c.addView(label(line, 14f, bold = true, color = Theme.error(this)))
            body.addView(c)
        }

        dueConfirm().forEach { r ->
            val c = card()
            c.addView(label("Planned entry due", 13f, bold = true, color = Theme.sub(this)))
            c.addView(label(
                "${r.optString("note").ifEmpty { r.optString("category") }} \u00B7 " +
                    "${if (r.optBoolean("income")) "+" else "-"} ${money(r.optDouble("amount"))} \u00B7 " +
                    accountOf(r), 16f, bold = true))
            c.addView(actionRow(
                smallBtn("Add entry") { confirmRecurring(r, true) },
                smallBtn("Skip", Theme.danger) { confirmRecurring(r, false) }
            ))
            body.addView(c)
        }

        // Budget progress
        val total = budgetTotal()
        if (total > 0 || categoryBudgets().isNotEmpty()) {
            body.addView(sectionTitle("Budget"))
            if (total > 0) {
                val c = card()
                c.addView(label("Monthly total \u00B7 ${money0(expense)} of ${money0(total)} " +
                    "(${(expense / total * 100).toInt()}%)", 15f, bold = true))
                c.addView(ProgressBarView(this, (expense / total).toFloat()).apply {
                    layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply {
                        topMargin = dp(8)
                    }
                })
                body.addView(c)
            }
            categoryBudgets().forEach { b ->
                val limit = b.optDouble("limit"); if (limit <= 0) return@forEach
                val cat = b.optString("category")
                val spent = all.filter {
                    inPeriod(it, p) && typeOf(it) == "expense" &&
                        categoryLabel(it.optString("category")) == cat
                }.sumOf { it.optDouble("amount") }
                val c = card()
                c.addView(label("$cat \u00B7 ${money0(spent)} of ${money0(limit)} " +
                    "(${(spent / limit * 100).toInt()}%)", 15f, bold = true))
                c.addView(ProgressBarView(this, (spent / limit).toFloat()).apply {
                    layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply {
                        topMargin = dp(8)
                    }
                })
                body.addView(c)
            }
        }

        // Accounts
        body.addView(sectionTitle("Accounts"))
        val accts = accounts().filter { !it.optBoolean("archived") }
        if (accts.isEmpty()) body.addView(emptyState("expense", "No accounts", ""))
        accts.forEach { a ->
            val name = a.optString("name")
            val bal = balanceOf(name, all)
            val c = card()
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(label(name +
                (if (name == defaultAccount()) "  \u2605" else "") +
                (if (a.optBoolean("hidden")) "  (hidden)" else ""),
                16f, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            top.addView(label(money(bal), 16f, bold = true,
                color = if (bal < 0) Theme.error(this) else Theme.text(this)))
            c.addView(top)
            if (name == "Credit Card" && bal < 0)
                c.addView(label("Amount due on card", 12f, color = Theme.sub(this)))
            body.addView(c)
        }

        // Search + filters + entries
        body.addView(sectionTitle("Entries"))
        val searchIn = input("Search note, category, tag, account")
        searchIn.setText(searchQuery)
        searchIn.setSelection(searchIn.text.length)
        body.addView(searchIn)
        val filterWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(filterWrap)
        val listWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listWrap)

        fun renderFilters() {
            filterWrap.removeAllViews()
            val typeRow = flowRow()
            listOf("All", "Expense", "Income", "Transfer").forEach { t ->
                typeRow.addView(chip(t, filterType == t) {
                    filterType = t; renderFilters(); renderList(listWrap)
                })
            }
            filterWrap.addView(typeRow)
            val acctRow = flowRow()
            acctRow.addView(chip("All accounts", filterAccount == "All") {
                filterAccount = "All"; renderFilters(); renderList(listWrap)
            })
            accounts().forEach { a ->
                val n = a.optString("name")
                acctRow.addView(chip(n, filterAccount == n) {
                    filterAccount = n; renderFilters(); renderList(listWrap)
                })
            }
            filterWrap.addView(acctRow)
            val rangeRow = flowRow()
            listOf("All time", "This period", "Last 30 days").forEach { r ->
                rangeRow.addView(chip(r, filterRange == r) {
                    filterRange = r; renderFilters(); renderList(listWrap)
                })
            }
            filterWrap.addView(rangeRow)
        }
        renderFilters()
        renderList(listWrap)
        searchIn.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim()?.lowercase().orEmpty()
                renderList(listWrap)
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
    }

    private fun renderList(wrap: LinearLayout) {
        wrap.removeAllViews()
        val p = period()
        val cutoff = System.currentTimeMillis() - 30L * 86400000
        val items = entries().filter { e ->
            val t = typeOf(e)
            val typeOk = filterType == "All" || t == filterType.lowercase()
            val acctOk = filterAccount == "All" || accountOf(e) == filterAccount ||
                e.optString("toAccount") == filterAccount
            val rangeOk = when (filterRange) {
                "This period" -> inPeriod(e, p)
                "Last 30 days" -> e.optLong("at") >= cutoff
                else -> true
            }
            val q = searchQuery
            val searchOk = q.isEmpty() ||
                e.optString("note").lowercase().contains(q) ||
                categoryLabel(e.optString("category")).lowercase().contains(q) ||
                e.optString("tags").lowercase().contains(q) ||
                accountOf(e).lowercase().contains(q) ||
                e.optDouble("amount").toString().contains(q)
            typeOk && acctOk && rangeOk && searchOk
        }.sortedByDescending { it.optLong("at") }

        if (items.isEmpty()) {
            wrap.addView(emptyState("expense", "No entries", ""))
            return
        }
        items.take(200).forEach { e ->
            val t = typeOf(e)
            val c = card()
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            val title = when (t) {
                "transfer" -> "Transfer \u00B7 ${accountOf(e)} \u2192 ${e.optString("toAccount")}"
                else -> categoryLabel(e.optString("category")) +
                    if (e.optString("note").isNotEmpty()) " \u00B7 ${e.optString("note")}" else ""
            }
            top.addView(label(title, 15f, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            val sign = when (t) { "income" -> "+"; "expense" -> "-"; else -> "" }
            top.addView(label("$sign ${money(e.optDouble("amount"))}", 16f, bold = true,
                color = when (t) {
                    "income" -> Theme.secondary(this)
                    "expense" -> Theme.error(this)
                    else -> Theme.text(this)
                }))
            c.addView(top)
            val tags = e.optString("tags")
            c.addView(label(
                "${fmtDay(e.optLong("at"))} \u00B7 ${accountOf(e)}" +
                    if (tags.isNotEmpty()) " \u00B7 #$tags" else "",
                12f, color = Theme.sub(this)))
            c.addView(actionRow(
                smallBtn("Duplicate") {
                    val all = entries()
                    val copy = JSONObject(e.toString())
                    copy.put("id", System.currentTimeMillis())
                    copy.put("at", System.currentTimeMillis())
                    all.add(0, copy)
                    Store.saveList(this, "expenses", all)
                    toast("Entry duplicated"); show()
                },
                smallBtn("Delete", Theme.danger) {
                    Store.saveList(this, "expenses",
                        entries().filter { it.optLong("id") != e.optLong("id") })
                    show()
                }
            ))
            wrap.addView(c)
        }
        if (items.size > 200)
            wrap.addView(label("Showing first 200 of ${items.size}. Use search to narrow down.",
                13f, color = Theme.sub(this)))
    }

    private fun editOpeningBalance(a: JSONObject) {
        val name = a.optString("name")
        val field = input("Opening balance (\u20B9)", number = true)
        field.setText(a.optDouble("opening", 0.0).let {
            if (it == 0.0) "" else it.toString()
        })
        AlertDialog.Builder(this)
            .setTitle("$name \u2014 opening balance")
            .setView(field)
            .setPositiveButton("Save") { _, _ ->
                val v = field.text.toString().toDoubleOrNull() ?: 0.0
                val list = accounts()
                list.firstOrNull { it.optString("name") == name }?.put("opening", v)
                saveAccounts(list); show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAdd() {
        body.addView(sectionTitle("Add entry"))
        val amountIn = input("Amount (\u20B9)", number = true)
        val noteIn = input("Note, e.g. Groceries, Salary, Fuel")
        val tagsIn = input("Tags (comma separated, optional)")
        if (quickAdd) {
            intent?.getStringExtra("quick_amount")?.let { amountIn.setText(it) }
            intent?.getStringExtra("quick_note")?.let { noteIn.setText(it) }
            amountIn.requestFocus()
        }
        body.addView(amountIn); body.addView(noteIn); body.addView(tagsIn)

        val selectorWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(selectorWrap)
        fun renderSelectors() {
            selectorWrap.removeAllViews()
            val typeRow = flowRow()
            listOf("expense" to "Expense", "income" to "Income", "transfer" to "Transfer")
                .forEach { (value, labelText) ->
                    typeRow.addView(chip(labelText, entryType == value) {
                        entryType = value; renderSelectors()
                    })
                }
            selectorWrap.addView(typeRow)

            if (entryType != "transfer") {
                selectorWrap.addView(label("Category", 13f, bold = true, color = Theme.sub(this)))
                val catRow = flowRow()
                categories().forEach { cat ->
                    val n = cat.optString("name")
                    catRow.addView(chip(n, category == n) {
                        category = n; renderSelectors()
                    })
                }
                selectorWrap.addView(catRow)
            }
            selectorWrap.addView(label(
                if (entryType == "transfer") "From account" else "Account",
                13f, bold = true, color = Theme.sub(this)))
            val acctRow = flowRow()
            visibleAccounts().forEach { a ->
                val n = a.optString("name")
                acctRow.addView(chip(n, account == n) { account = n; renderSelectors() })
            }
            selectorWrap.addView(acctRow)
            if (entryType == "transfer") {
                selectorWrap.addView(label("To account", 13f, bold = true, color = Theme.sub(this)))
                val toRow = flowRow()
                visibleAccounts().forEach { a ->
                    val n = a.optString("name")
                    toRow.addView(chip(n, toAccount == n) {
                        toAccount = n; renderSelectors()
                    })
                }
                selectorWrap.addView(toRow)
            }
        }
        renderSelectors()

        body.addView(btn("Add entry") {
            val amt = amountIn.text.toString().toDoubleOrNull()
            if (amt == null || amt <= 0) { toast("Enter a valid amount"); return@btn }
            if (entryType == "transfer" && account == toAccount) {
                toast("Choose two different accounts"); return@btn
            }
            val all = entries()
            all.add(0, JSONObject().apply {
                put("id", System.currentTimeMillis()); put("amount", amt)
                put("income", entryType == "income"); put("type", entryType)
                put("category", if (entryType == "transfer") "Transfer" else category)
                put("note", noteIn.text.toString().trim())
                put("tags", tagsIn.text.toString().trim())
                put("account", account)
                if (entryType == "transfer") put("toAccount", toAccount)
                put("at", System.currentTimeMillis())
            })
            Store.saveList(this, "expenses", all)
            toast("Entry added")
            quickAdd = false
            checkBudgetAlerts(notify = true)
            tab = "Overview"; show()
        })
    }

    private fun showReports() {
        val all = entries()
        val p = period()
        val (income, expense) = periodTotals(all, p)
        val daysElapsed = max(1L, (System.currentTimeMillis() - p.first) / 86400000 + 1)
        val dailyAvg = expense / daysElapsed

        val summary = tonalCard()
        summary.addView(label("This period", 13f, bold = true,
            color = Theme.onPrimaryContainer(this)))
        summary.addView(statCols(listOf(
            "Income" to money0(income), "Spent" to money0(expense),
            "Daily average" to money0(dailyAvg)), onTonal = true))
        body.addView(summary)

        // Category chart (this period, expenses)
        body.addView(sectionTitle("Spending by category"))
        val byCat = all.filter { inPeriod(it, p) && typeOf(it) == "expense" }
            .groupBy { categoryLabel(it.optString("category")) }
            .map { (k, v) -> k to v.sumOf { it.optDouble("amount") } }
            .sortedByDescending { it.second }
        if (byCat.isEmpty()) {
            body.addView(emptyState("expense", "No spending this period", ""))
        } else {
            val c = card()
            c.addView(ExpenseBarChartView(this, byCat.take(8), Theme.primary(this)).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(190))
            })
            byCat.forEach { (cat, amt) ->
                val pct = if (expense > 0) (amt / expense * 100).toInt() else 0
                c.addView(label("$cat \u00B7 ${money(amt)} ($pct%)", 14f,
                    color = categoryColor(cat)))
            }
            body.addView(c)
        }

        // Income vs expense + 6-period trend
        body.addView(sectionTitle("Last 6 periods"))
        val fmt = SimpleDateFormat("MMM", Locale.ENGLISH)
        val trend = (-5..0).map { off ->
            val pp = period(off)
            val (_, exp) = periodTotals(all, pp)
            fmt.format(Date(pp.first)) to exp
        }
        val trendCard = card()
        trendCard.addView(label("Spending trend", 14f, bold = true))
        trendCard.addView(ExpenseBarChartView(this, trend, Theme.secondary(this)).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(170))
        })
        body.addView(trendCard)

        val ivCard = card()
        ivCard.addView(label("Income vs expense (this period)", 14f, bold = true))
        ivCard.addView(ExpenseBarChartView(this,
            listOf("Income" to income, "Expense" to expense), Theme.primary(this)).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(170))
        })
        val net = income - expense
        ivCard.addView(label(
            if (net >= 0) "You saved ${money(net)} this period."
            else "You spent ${money(-net)} more than your income this period.",
            14f, color = Theme.sub(this)))
        body.addView(ivCard)

        // Top expenses
        body.addView(sectionTitle("Top expenses this period"))
        val top = all.filter { inPeriod(it, p) && typeOf(it) == "expense" }
            .sortedByDescending { it.optDouble("amount") }.take(5)
        if (top.isEmpty()) body.addView(emptyState("expense", "No expenses yet", ""))
        top.forEach { e ->
            val c = card()
            c.addView(label(
                "${categoryLabel(e.optString("category"))}" +
                    if (e.optString("note").isNotEmpty()) " \u00B7 ${e.optString("note")}" else "",
                15f, bold = true))
            c.addView(label("${money(e.optDouble("amount"))} \u00B7 ${fmtDay(e.optLong("at"))} \u00B7 ${accountOf(e)}",
                13f, color = Theme.sub(this)))
            body.addView(c)
        }
    }

    private fun showManage(section: String?) {
        // Opened from main Settings > Expense Tracker; only the chosen
        // management section is shown, so the tool screen stays light.
        if (section == "budget" || section == null) {
        // Budget settings
        body.addView(sectionTitle("Budget"))
        val budgetCard = card()
        val totalIn = input("Monthly budget total (\u20B9), 0 = off", number = true)
        budgetTotal().let { if (it > 0) totalIn.setText(it.toString()) }
        budgetCard.addView(totalIn)
        budgetCard.addView(btn("Save monthly budget") {
            prefs().edit()
                .putString("exp_budget_total",
                    (totalIn.text.toString().toDoubleOrNull() ?: 0.0).toString())
                .apply()
            toast("Monthly budget saved"); show()
        })
        body.addView(budgetCard)

        // Per-category limits
        body.addView(sectionTitle("Category limits"))
        val limits = categoryBudgets()
        categories().forEach { cat ->
            val name = cat.optString("name")
            val existing = limits.firstOrNull { it.optString("category") == name }
            val c = card()
            c.addView(label(name, 15f, bold = true, color = categoryColor(name)))
            val limitIn = input("Monthly limit (\u20B9), blank = no limit", number = true)
            existing?.let { if (it.optDouble("limit") > 0) limitIn.setText(it.optDouble("limit").toString()) }
            c.addView(limitIn)
            c.addView(actionRow(smallBtn("Save limit") {
                val v = limitIn.text.toString().toDoubleOrNull() ?: 0.0
                val list = categoryBudgets()
                    .filter { it.optString("category") != name }.toMutableList()
                if (v > 0) list.add(JSONObject().apply {
                    put("category", name); put("limit", v)
                })
                Store.saveList(this, "expense_budgets", list)
                toast(if (v > 0) "$name limit saved" else "$name limit removed")
                show()
            }))
            body.addView(c)
        }

        }
        if (section == "recurring" || section == null) {
        // Recurring / planned
        body.addView(sectionTitle("Recurring / planned entries"))
        val recList = recurring()
        if (recList.isEmpty())
            body.addView(emptyState("bill", "No recurring entries", ""))
        recList.forEach { r ->
            val c = card()
            c.addView(label(
                "${r.optString("note").ifEmpty { r.optString("category") }} \u00B7 " +
                    "${if (r.optBoolean("income")) "+" else "-"} ${money(r.optDouble("amount"))}",
                15f, bold = true))
            c.addView(label(
                "${r.optString("freq", "monthly").replaceFirstChar { it.uppercase() }} \u00B7 " +
                    "${accountOf(r)} \u00B7 next ${fmtDay(r.optLong("nextAt"))} \u00B7 " +
                    if (r.optBoolean("autoAdd")) "auto-add" else "confirm first",
                13f, color = Theme.sub(this)))
            c.addView(actionRow(
                smallBtn(if (r.optBoolean("active", true)) "Pause" else "Resume") {
                    val list = recurring()
                    list.firstOrNull { it.optLong("id") == r.optLong("id") }?.let {
                        it.put("active", !r.optBoolean("active", true))
                        scheduleRecurringReminder(it)
                    }
                    Store.saveList(this, "expense_recurring", list); show()
                },
                smallBtn("Delete", Theme.danger) {
                    Remind.cancel(this, 400000 + (r.optLong("id") % 80000).toInt())
                    Store.saveList(this, "expense_recurring",
                        recurring().filter { it.optLong("id") != r.optLong("id") })
                    show()
                }
            ))
            body.addView(c)
        }
        body.addView(btn("Add recurring entry", Theme.accent2) { addRecurringDialog() })

        }
        if (section == "categories" || section == null) {
        // Categories
        body.addView(sectionTitle("Categories"))
        categories().forEach { cat ->
            val name = cat.optString("name")
            val c = card()
            val nameLabel = label(name, 15f, bold = true, color = categoryColor(name))
            c.addView(nameLabel)
            val colourRow = flowRow()
            fun renderColourRow() {
                colourRow.removeAllViews()
                val current = categories().firstOrNull { it.optString("name") == name }
                    ?.optString("color") ?: ""
                listOf("#F2A93B", "#0B7A66", "#5546C8", "#B3261E", "#1E88E5",
                    "#2E7D32", "#8E24AA", "#757575").forEach { hex ->
                    colourRow.addView(View(this).apply {
                        background = rounded(Color.parseColor(hex), dp(999).toFloat(),
                            if (current == hex) Theme.text(this@ExpenseActivity)
                            else Theme.outline(this@ExpenseActivity),
                            if (current == hex) dp(3) else dp(1))
                        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                            rightMargin = dp(8); bottomMargin = dp(8)
                        }
                        contentDescription = "Category colour $hex"
                        isClickable = true; isFocusable = true
                        setOnClickListener { v ->
                            v.hapticTap()
                            val list = categories()
                            list.firstOrNull { it.optString("name") == name }
                                ?.put("color", hex)
                            Store.saveList(this@ExpenseActivity,
                                "expense_categories", list)
                            nameLabel.setTextColor(categoryColor(name))
                            renderColourRow()
                        }
                    })
                }
            }
            renderColourRow()
            c.addView(colourRow)
            c.addView(actionRow(
                smallBtn("Rename") { renameCategory(name) },
                smallBtn("Delete", Theme.danger) {
                    if (name == "Other") {
                        toast("Other cannot be deleted"); return@smallBtn
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Delete $name?")
                        .setMessage("Existing $name entries will move to Other.")
                        .setPositiveButton("Delete") { _, _ ->
                            val all = entries()
                            all.forEach { e ->
                                if (categoryLabel(e.optString("category")) == name)
                                    e.put("category", "Other")
                            }
                            Store.saveList(this, "expenses", all)
                            Store.saveList(this, "expense_categories",
                                categories().filter { it.optString("name") != name })
                            Store.saveList(this, "expense_budgets",
                                categoryBudgets().filter { it.optString("category") != name })
                            show()
                        }
                        .setNegativeButton("Cancel", null).show()
                }
            ))
            body.addView(c)
        }
        body.addView(btn("Add category", Theme.accent2) {
            val field = input("Category name")
            AlertDialog.Builder(this).setTitle("Add category").setView(dialogField(field))
                .setPositiveButton("Add", null)
                .setNegativeButton("Cancel", null).create().showValidated {
                    val name = field.text.toString().trim()
                    if (name.isEmpty()) { toast("Enter a name"); return@showValidated false }
                    if (categories().any { it.optString("name").equals(name, true) }) {
                        toast("Category already exists"); return@showValidated false
                    }
                    val list = categories()
                    list.add(JSONObject().apply {
                        put("name", name); put("color", "#5546C8")
                    })
                    Store.saveList(this, "expense_categories", list); show()
                    true
                }
        })

        }
        if (section == "accounts" || section == null) {
        // Accounts: opening balance, default, hide/archive, add
        showAccountSettings()
        body.addView(sectionTitle("Add account"))
        body.addView(btn("Add account", Theme.accent2) {
            val field = input("Account name")
            AlertDialog.Builder(this).setTitle("Add account").setView(dialogField(field))
                .setPositiveButton("Add", null)
                .setNegativeButton("Cancel", null).create().showValidated {
                    val name = field.text.toString().trim()
                    if (name.isEmpty()) { toast("Enter a name"); return@showValidated false }
                    if (accounts().any { it.optString("name").equals(name, true) }) {
                        toast("Account already exists"); return@showValidated false
                    }
                    val list = accounts()
                    list.add(JSONObject().apply {
                        put("name", name); put("opening", 0.0)
                        put("archived", false); put("hidden", false)
                    })
                    saveAccounts(list); show()
                    true
                }
        })

        }
        if (section == "csv" || section == null) {
        // CSV
        body.addView(sectionTitle("Export / Import (CSV)"))
        body.addView(btn("Export CSV") {
            AlertDialog.Builder(this)
                .setTitle("Export as CSV?")
                .setMessage("CSV is a plain, unencrypted file. Anyone who gets the file " +
                    "can read all your entries. Keep it somewhere safe.")
                .setPositiveButton("Export") { _, _ ->
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "text/csv"
                        putExtra(Intent.EXTRA_TITLE,
                            "kd-daily-expenses-" +
                                SimpleDateFormat("yyyyMMdd", Locale.ENGLISH).format(Date()) + ".csv")
                    }
                    try { startActivityForResult(intent, 501) }
                    catch (e: Exception) { toast("No file app found: ${e.message}") }
                }
                .setNegativeButton("Cancel", null).show()
        })
        body.addView(btn("Import CSV", Theme.accent2) {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/csv", "text/plain"))
            }
            try { startActivityForResult(intent, 502) }
            catch (e: Exception) { toast("No file app found: ${e.message}") }
        })
        }
    }

    /** Account management, opened from Settings > Expense Tracker > Accounts. */
    private fun showAccountSettings() {
        val all = entries()
        body.addView(sectionTitle("Accounts"))
        accounts().filter { !it.optBoolean("archived") }.forEach { a ->
            val name = a.optString("name")
            val bal = balanceOf(name, all)
            val c = card()
            c.addView(label(name +
                (if (name == defaultAccount()) "  \u2605" else "") +
                (if (a.optBoolean("hidden")) "  (hidden)" else "") +
                " \u00B7 ${money(bal)}", 16f, bold = true))
            c.addView(actionRow(
                smallBtn("Opening balance") { editOpeningBalance(a) },
                smallBtn(if (name == defaultAccount()) "Default \u2605" else "Set default") {
                    prefs().edit().putString("exp_default_account", name).apply()
                    account = name; show()
                }.apply {
                    if (name == defaultAccount()) { isEnabled = false; alpha = 0.55f }
                }
            ))
            c.addView(actionRow(
                smallBtn(if (a.optBoolean("hidden")) "Unhide" else "Hide") {
                    val list = accounts()
                    list.firstOrNull { it.optString("name") == name }
                        ?.put("hidden", !a.optBoolean("hidden"))
                    saveAccounts(list); show()
                },
                smallBtn("Archive", Theme.danger) {
                    val list = accounts()
                    list.firstOrNull { it.optString("name") == name }?.put("archived", true)
                    saveAccounts(list); show()
                }
            ))
            body.addView(c)
        }
        val archived = accounts().filter { it.optBoolean("archived") }
        if (archived.isNotEmpty()) {
            body.addView(sectionTitle("Archived accounts"))
            archived.forEach { a ->
                val name = a.optString("name")
                val c = card()
                c.addView(label("$name \u00B7 ${money(balanceOf(name, all))}", 15f, bold = true))
                c.addView(actionRow(smallBtn("Unarchive") {
                    val list = accounts()
                    list.firstOrNull { it.optString("name") == name }?.put("archived", false)
                    saveAccounts(list); show()
                }))
                body.addView(c)
            }
        }
    }

    private fun renameCategory(old: String) {
        val field = input("New name"); field.setText(old)
        AlertDialog.Builder(this).setTitle("Rename $old").setView(dialogField(field))
            .setPositiveButton("Rename", null)
            .setNegativeButton("Cancel", null).create().showValidated {
                val name = field.text.toString().trim()
                if (name.isEmpty()) { toast("Enter a name"); return@showValidated false }
                if (name == old) return@showValidated true
                if (categories().any { it.optString("name").equals(name, true) }) {
                    toast("Category already exists"); return@showValidated false
                }
                val list = categories()
                list.firstOrNull { it.optString("name") == old }?.put("name", name)
                Store.saveList(this, "expense_categories", list)
                val all = entries()
                all.forEach { e ->
                    if (categoryLabel(e.optString("category")) == old)
                        e.put("category", name)
                }
                Store.saveList(this, "expenses", all)
                val budgets = categoryBudgets()
                budgets.forEach { if (it.optString("category") == old) it.put("category", name) }
                Store.saveList(this, "expense_budgets", budgets)
                if (category == old) category = name
                show()
                true
            }
    }

    private fun addRecurringDialog() {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0)
        }
        val amountIn = input("Amount (\u20B9)", number = true)
        val noteIn = input("Note, e.g. Rent, Recharge, Salary")
        wrap.addView(amountIn); wrap.addView(noteIn)
        var income = false
        var freq = "monthly"
        var autoAdd = false
        var cat = "Bills"
        var acct = defaultAccount()
        val opts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(opts)
        fun renderOpts() {
            opts.removeAllViews()
            val typeRow = flowRow()
            typeRow.addView(chip("Expense", !income) { income = false; renderOpts() })
            typeRow.addView(chip("Income", income) { income = true; renderOpts() })
            opts.addView(typeRow)
            val freqRow = flowRow()
            listOf("daily", "weekly", "monthly", "yearly").forEach { f ->
                freqRow.addView(chip(f.replaceFirstChar { it.uppercase() }, freq == f) {
                    freq = f; renderOpts()
                })
            }
            opts.addView(freqRow)
            val catRow = flowRow()
            categories().forEach { c ->
                val n = c.optString("name")
                catRow.addView(chip(n, cat == n) { cat = n; renderOpts() })
            }
            opts.addView(catRow)
            val acctRow = flowRow()
            visibleAccounts().forEach { a ->
                val n = a.optString("name")
                acctRow.addView(chip(n, acct == n) { acct = n; renderOpts() })
            }
            opts.addView(acctRow)
            val autoRow = flowRow()
            autoRow.addView(chip("Confirm first", !autoAdd) { autoAdd = false; renderOpts() })
            autoRow.addView(chip("Auto-add", autoAdd) { autoAdd = true; renderOpts() })
            opts.addView(autoRow)
        }
        renderOpts()
        AlertDialog.Builder(this)
            .setTitle("Recurring / planned entry")
            .setMessage("First due date is the next occurrence from today. " +
                "You will get a reminder on the due date.")
            .setView(dialogScroll(wrap))
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null).create().showValidated {
                val amt = amountIn.text.toString().toDoubleOrNull()
                if (amt == null || amt <= 0) { toast("Enter a valid amount"); return@showValidated false }
                val cal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, 9); set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                }
                advance(cal, freq)
                val item = JSONObject().apply {
                    put("id", System.currentTimeMillis())
                    put("amount", amt); put("income", income)
                    put("category", cat); put("note", noteIn.text.toString().trim())
                    put("account", acct); put("tags", ""); put("freq", freq)
                    put("autoAdd", autoAdd); put("active", true)
                    put("nextAt", cal.timeInMillis)
                }
                val list = recurring(); list.add(item)
                Store.saveList(this, "expense_recurring", list)
                scheduleRecurringReminder(item)
                toast("Recurring entry saved"); show()
                true
            }
    }

    // ---------- CSV ----------
    private fun csvEscape(s: String): String =
        if (s.contains(",") || s.contains("\"") || s.contains("\n"))
            "\"" + s.replace("\"", "\"\"") + "\"" else s

    private fun buildCsv(): String {
        val sb = StringBuilder("date,amount,type,category,account,to_account,note,tags\n")
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH)
        entries().sortedBy { it.optLong("at") }.forEach { e ->
            sb.append(csvEscape(fmt.format(Date(e.optLong("at"))))).append(",")
                .append(e.optDouble("amount")).append(",")
                .append(typeOf(e)).append(",")
                .append(csvEscape(categoryLabel(e.optString("category")))).append(",")
                .append(csvEscape(accountOf(e))).append(",")
                .append(csvEscape(e.optString("toAccount"))).append(",")
                .append(csvEscape(e.optString("note"))).append(",")
                .append(csvEscape(e.optString("tags"))).append("\n")
        }
        return sb.toString()
    }

    private fun parseCsvLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                inQuotes && ch == '"' && i + 1 < line.length && line[i + 1] == '"' -> {
                    cur.append('"'); i++
                }
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> { out.add(cur.toString()); cur.clear() }
                else -> cur.append(ch)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }

    private fun importPreview(uri: Uri) {
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
        } catch (e: Exception) { null }
        if (text.isNullOrBlank()) { toast("Could not read that file"); return }
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) { toast("File is empty"); return }
        val header = parseCsvLine(lines.first()).map { it.trim().lowercase() }
        val hasHeader = header.contains("amount")
        val idx = { name: String, fallback: Int ->
            val i = header.indexOf(name); if (hasHeader && i >= 0) i else fallback
        }
        val iDate = idx("date", 0); val iAmt = idx("amount", 1); val iType = idx("type", 2)
        val iCat = idx("category", 3); val iAcct = idx("account", 4)
        val iTo = idx("to_account", 5); val iNote = idx("note", 6); val iTags = idx("tags", 7)
        val dateFmts = listOf("yyyy-MM-dd HH:mm", "yyyy-MM-dd", "dd-MM-yyyy", "dd/MM/yyyy")
            .map { SimpleDateFormat(it, Locale.ENGLISH) }
        val parsed = mutableListOf<JSONObject>()
        var skipped = 0
        lines.drop(if (hasHeader) 1 else 0).forEach { line ->
            val cols = parseCsvLine(line)
            fun col(i: Int) = cols.getOrNull(i)?.trim().orEmpty()
            val amt = col(iAmt).replace(",", "").replace("\u20B9", "")
                .toDoubleOrNull()
            if (amt == null || amt <= 0) { skipped++; return@forEach }
            var at = System.currentTimeMillis()
            for (f in dateFmts) {
                try { at = f.parse(col(iDate))?.time ?: continue; break }
                catch (e: Exception) { /* try next format */ }
            }
            val type = col(iType).lowercase().let {
                if (it in listOf("income", "expense", "transfer")) it else "expense"
            }
            parsed.add(JSONObject().apply {
                put("id", System.currentTimeMillis() + parsed.size)
                put("amount", amt); put("income", type == "income"); put("type", type)
                put("category", col(iCat).ifEmpty { "Other" })
                put("account", col(iAcct).ifEmpty { "Cash" })
                if (type == "transfer") put("toAccount", col(iTo).ifEmpty { "Bank" })
                put("note", col(iNote)); put("tags", col(iTags)); put("at", at)
            })
        }
        if (parsed.isEmpty()) {
            toast("No valid entries found in that file"); return
        }
        val existing = entries()
        fun isDup(e: JSONObject) = existing.any { x ->
            x.optDouble("amount") == e.optDouble("amount") &&
                x.optString("note") == e.optString("note") &&
                categoryLabel(x.optString("category")) == e.optString("category") &&
                abs(x.optLong("at") - e.optLong("at")) < 86400000
        }
        val dupCount = parsed.count { isDup(it) }
        val total = parsed.sumOf { it.optDouble("amount") }
        val preview = parsed.take(5).joinToString("\n") { e ->
            "${fmtDay(e.optLong("at"))} \u00B7 ${e.optString("category")} \u00B7 ${money(e.optDouble("amount"))}"
        }
        pendingImport = parsed
        AlertDialog.Builder(this)
            .setTitle("Import ${parsed.size} entries?")
            .setMessage("Total amount: ${money(total)}\n" +
                (if (skipped > 0) "$skipped rows skipped (invalid amount).\n" else "") +
                (if (dupCount > 0) "Warning: $dupCount look like duplicates of existing entries.\n" else "") +
                "\n$preview" + (if (parsed.size > 5) "\n\u2026" else ""))
            .setPositiveButton("Import all") { _, _ -> doImport(skipDuplicates = false) }
            .setNeutralButton("Skip duplicates") { _, _ -> doImport(skipDuplicates = true) }
            .setNegativeButton("Cancel") { _, _ -> pendingImport = null }
            .show()
    }

    private fun doImport(skipDuplicates: Boolean) {
        val parsed = pendingImport ?: return
        pendingImport = null
        val all = entries()
        var added = 0
        parsed.forEach { e ->
            val dup = all.any { x ->
                x.optDouble("amount") == e.optDouble("amount") &&
                    x.optString("note") == e.optString("note") &&
                    categoryLabel(x.optString("category")) == e.optString("category") &&
                    abs(x.optLong("at") - e.optLong("at")) < 86400000
            }
            if (!skipDuplicates || !dup) { all.add(0, e); added++ }
        }
        // Make sure imported accounts/categories exist so selectors show them.
        val accts = accounts()
        parsed.map { it.optString("account") }.distinct().forEach { name ->
            if (name.isNotEmpty() && accts.none { it.optString("name") == name }) {
                accts.add(JSONObject().apply {
                    put("name", name); put("opening", 0.0)
                    put("archived", false); put("hidden", false)
                })
            }
        }
        saveAccounts(accts)
        val cats = categories()
        parsed.map { it.optString("category") }.distinct().forEach { name ->
            if (name.isNotEmpty() && name != "Transfer" &&
                cats.none { it.optString("name") == name }) {
                cats.add(JSONObject().apply { put("name", name); put("color", "#757575") })
            }
        }
        Store.saveList(this, "expense_categories", cats)
        Store.saveList(this, "expenses", all)
        toast("$added entries imported")
        tab = "Overview"; show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            501 -> try {
                contentResolver.openOutputStream(uri)?.use {
                    it.write(buildCsv().toByteArray(Charsets.UTF_8))
                }
                toast("CSV exported")
            } catch (e: Exception) {
                toast("Export failed: ${e.message ?: "unknown error"}")
            }
            502 -> importPreview(uri)
        }
    }
}
