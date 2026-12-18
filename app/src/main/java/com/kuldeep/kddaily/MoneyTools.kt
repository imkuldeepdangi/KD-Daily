package com.kuldeep.kddaily

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/** Principal (teal) vs interest (amber) proportion bar. */
class SplitBarView(ctx: Context, private val principal: Double,
                   private val interest: Double) : View(ctx) {
    private val pPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.secondary(ctx) }
    private val iPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.amber }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val total = principal + interest
        if (total <= 0) return
        val r = height / 2f
        val pw = (width * (principal / total)).toFloat()
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, iPaint)
        if (pw > 0) canvas.drawRoundRect(RectF(0f, 0f, pw, height.toFloat()), r, r, pPaint)
    }
}

data class ScheduleRow(val month: Int, val emi: Double, val principal: Double,
                       val interest: Double, val balance: Double)

/**
 * EMI / GST / Discount / Percentage calculator (deep).
 * Last-used values persist in prefs (calc_*), history in Store "calc_history"
 * (last 20, optionally named). All maths is local; results are estimates.
 */
class CalcActivity : Activity() {
    private lateinit var body: LinearLayout
    private var mode = "EMI"
    private var lastResult = ""
    private var lastTitle = ""
    private var lastSchedule: List<ScheduleRow> = emptyList()
    private val expandedYears = mutableSetOf<Int>()

    private fun prefs() = getSharedPreferences("kd", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("EMI / GST Calculator")
        show()
    }

    // ---------- shared helpers ----------
    private fun EditText.num(): Double? =
        text.toString().replace(",", "").trim().toDoubleOrNull()

    /** Restore + persist a field's last value. */
    private fun persist(field: EditText, key: String, default: String = "") {
        val saved = prefs().getString(key, default) ?: default
        if (saved.isNotEmpty()) field.setText(saved)
        field.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                prefs().edit().putString(key, s?.toString().orEmpty()).apply()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
    }

    private fun onChange(vararg fields: EditText, action: () -> Unit) {
        fields.forEach { f ->
            f.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { action() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
    }

    private fun resultCard(): Pair<LinearLayout, TextView> {
        val card = tonalCard()
        val tv = label("", 16f, bold = true, color = Theme.onPrimaryContainer(this))
        card.addView(tv)
        return card to tv
    }

    private fun actionButtons(): LinearLayout {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(actionRow(
            smallBtn("Copy") {
                if (lastResult.isEmpty()) { toast("Calculate something first"); return@smallBtn }
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("KD Daily", lastResult))
                toast("Copied")
            },
            smallBtn("Share") {
                if (lastResult.isEmpty()) { toast("Calculate something first"); return@smallBtn }
                shareText(lastResult)
            },
            smallBtn("Save") { saveToHistory() }
        ))
        return wrap
    }

    private fun shareText(text: String) {
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }, "Share result"))
        } catch (e: Exception) { toast("No app found to share with") }
    }

    private fun saveToHistory() {
        if (lastResult.isEmpty()) { toast("Calculate something first"); return }
        val field = input("Name (optional), e.g. Home Loan")
        AlertDialog.Builder(this)
            .setTitle("Save calculation")
            .setView(field)
            .setPositiveButton("Save") { _, _ ->
                val list = Store.list(this, "calc_history")
                list.add(0, JSONObject().apply {
                    put("id", System.currentTimeMillis())
                    put("at", System.currentTimeMillis())
                    put("name", field.text.toString().trim())
                    put("title", lastTitle)
                    put("summary", lastResult)
                })
                Store.saveList(this, "calc_history", list.take(20))
                toast("Saved to history")
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun disclaimer() = label(
        "Estimate only \u2014 your bank's actual EMI/charges may differ.",
        12f, color = Theme.sub(this))

    // ---------- EMI maths ----------
    private fun emiOf(principal: Double, annualRate: Double, months: Int): Double {
        if (months <= 0) return 0.0
        val r = annualRate / 12 / 100
        if (r == 0.0) return principal / months
        val f = (1 + r).pow(months)
        return principal * r * f / (f - 1)
    }

    private fun schedule(principal: Double, annualRate: Double, months: Int): List<ScheduleRow> {
        val r = annualRate / 12 / 100
        val emi = emiOf(principal, annualRate, months)
        var balance = principal
        val rows = mutableListOf<ScheduleRow>()
        for (m in 1..months) {
            val interest = balance * r
            var princ = emi - interest
            if (m == months || princ > balance) princ = balance
            balance -= princ
            if (balance < 0.01) balance = 0.0
            rows.add(ScheduleRow(m, princ + interest, princ, interest, balance))
            if (balance <= 0.0) break
        }
        return rows
    }

    /**
     * Simulate prepayment. extraMonthly every month + oneTime at oneTimeMonth.
     * reduceTenure=true: EMI stays, loan ends early.
     * reduceTenure=false: tenure stays, EMI is recalculated after each
     * prepayment over the remaining months (so EMI keeps dropping).
     * Returns (monthsTaken, totalInterest, lastEmi).
     */
    private fun simulate(principal: Double, annualRate: Double, months: Int,
                         extraMonthly: Double, oneTime: Double, oneTimeMonth: Int,
                         reduceTenure: Boolean): Triple<Int, Double, Double> {
        val r = annualRate / 12 / 100
        var emi = emiOf(principal, annualRate, months)
        var balance = principal
        var totalInterest = 0.0
        var m = 0
        while (balance > 0.01 && m < months + 600) {
            m++
            val interest = balance * r
            totalInterest += interest
            var pay = emi - interest + extraMonthly
            if (m == oneTimeMonth) pay += oneTime
            if (pay > balance) pay = balance
            balance -= pay
            if (!reduceTenure && balance > 0.01 && m < months) {
                emi = emiOf(balance, annualRate, months - m)
            }
            if (!reduceTenure && m >= months) break
        }
        return Triple(m, totalInterest, emi)
    }

    private fun show() {
        body.removeAllViews()
        val modeRow = flowRow()
        listOf("EMI", "GST", "Discount", "Percentage", "Compare", "Solve", "History")
            .forEach { m -> modeRow.addView(chip(m, mode == m) { mode = m; show() }) }
        body.addView(modeRow)
        when (mode) {
            "GST" -> showGst()
            "Discount" -> showDiscount()
            "Percentage" -> showPercentage()
            "Compare" -> showCompare()
            "Solve" -> showSolve()
            "History" -> showHistory()
            else -> showEmi()
        }
    }

    // ---------- EMI ----------
    private fun showEmi() {
        val loanIn = input("Loan amount (\u20B9)", number = true)
        val rateIn = input("Interest rate (% per year)", number = true)
        val tenureIn = input("Tenure", number = true)
        val feeIn = input("Processing fee (\u20B9, optional)", number = true)
        persist(loanIn, "calc_emi_loan", "500000")
        persist(rateIn, "calc_emi_rate", "9")
        persist(tenureIn, "calc_emi_tenure", "60")
        persist(feeIn, "calc_emi_fee")
        var tenureInYears = prefs().getBoolean("calc_emi_years", false)

        body.addView(label("Loan amount", 13f, bold = true, color = Theme.sub(this)))
        body.addView(loanIn)
        val loanSlider = SeekBar(this).apply { max = 1000 }
        body.addView(loanSlider)
        body.addView(label("Interest rate (% per year)", 13f, bold = true, color = Theme.sub(this)))
        body.addView(rateIn)
        val rateSlider = SeekBar(this).apply { max = 2000 }
        body.addView(rateSlider)
        val tenureRow = flowRow()
        body.addView(tenureRow)
        body.addView(tenureIn)
        val tenureSlider = SeekBar(this).apply { max = 359 }
        body.addView(tenureSlider)
        body.addView(feeIn)

        val (resCard, resText) = resultCard()
        val splitWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        resCard.addView(splitWrap)
        body.addView(sectionTitle("Result"))
        body.addView(resCard)
        body.addView(actionButtons())

        // Prepayment
        body.addView(sectionTitle("Prepayment"))
        val extraIn = input("Extra payment every month (\u20B9)", number = true)
        val oneTimeIn = input("One-time prepayment (\u20B9)", number = true)
        val oneTimeMonthIn = input("One-time prepayment in month number", number = true)
        persist(extraIn, "calc_emi_extra")
        persist(oneTimeIn, "calc_emi_onetime")
        persist(oneTimeMonthIn, "calc_emi_onetime_month", "12")
        body.addView(extraIn); body.addView(oneTimeIn); body.addView(oneTimeMonthIn)
        var reduceTenure = prefs().getBoolean("calc_emi_reduce_tenure", true)
        val prepayRow = flowRow()
        body.addView(prepayRow)
        val (preCard, preText) = resultCard()
        body.addView(preCard)

        // Schedule
        body.addView(sectionTitle("Amortisation schedule"))
        val scheduleWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(scheduleWrap)
        body.addView(btn("Share schedule as CSV", Theme.accent2) {
            if (lastSchedule.isEmpty()) { toast("Enter loan details first"); return@btn }
            val sb = StringBuilder("month,emi,principal,interest,balance\n")
            lastSchedule.forEach { r ->
                sb.append("${r.month},${"%.2f".format(r.emi)},${"%.2f".format(r.principal)}," +
                    "${"%.2f".format(r.interest)},${"%.2f".format(r.balance)}\n")
            }
            shareText(sb.toString())
        })
        body.addView(disclaimer())

        fun months(): Int {
            val t = tenureIn.num() ?: return 0
            return if (tenureInYears) (t * 12).roundToInt() else t.roundToInt()
        }

        lateinit var updateRef: () -> Unit
        fun renderTenureRow() {
            tenureRow.removeAllViews()
            tenureRow.addView(chip("Months", !tenureInYears) {
                if (tenureInYears) {
                    tenureInYears = false
                    prefs().edit().putBoolean("calc_emi_years", false).apply()
                    tenureIn.num()?.let { tenureIn.setText((it * 12).roundToInt().toString()) }
                    renderTenureRow()
                }
            })
            tenureRow.addView(chip("Years", tenureInYears) {
                if (!tenureInYears) {
                    tenureInYears = true
                    prefs().edit().putBoolean("calc_emi_years", true).apply()
                    tenureIn.num()?.let { tenureIn.setText((it / 12).toString()) }
                    renderTenureRow()
                }
            })
        }

        fun renderPrepayRow() {
            prepayRow.removeAllViews()
            prepayRow.addView(chip("Reduce tenure", reduceTenure) {
                reduceTenure = true
                prefs().edit().putBoolean("calc_emi_reduce_tenure", true).apply()
                renderPrepayRow(); updateRef()
            })
            prepayRow.addView(chip("Reduce EMI", !reduceTenure) {
                reduceTenure = false
                prefs().edit().putBoolean("calc_emi_reduce_tenure", false).apply()
                renderPrepayRow(); updateRef()
            })
        }

        fun renderSchedule() {
            scheduleWrap.removeAllViews()
            if (lastSchedule.isEmpty()) {
                scheduleWrap.addView(label("Enter loan details to see the schedule.",
                    14f, color = Theme.sub(this)))
                return
            }
            val years = lastSchedule.groupBy { (it.month - 1) / 12 + 1 }
            years.forEach { (year, rows) ->
                val c = card()
                val princ = rows.sumOf { it.principal }
                val intr = rows.sumOf { it.interest }
                c.addView(label(
                    "Year $year \u00B7 Principal ${money0(princ)} \u00B7 Interest ${money0(intr)} \u00B7 " +
                        "Balance ${money0(rows.last().balance)}",
                    14f, bold = true))
                c.addView(actionRow(smallBtn(
                    if (year in expandedYears) "Hide months" else "Show months") {
                    if (year in expandedYears) expandedYears.remove(year)
                    else expandedYears.add(year)
                    renderSchedule()
                }))
                if (year in expandedYears) {
                    rows.forEach { r ->
                        c.addView(label(
                            "Month ${r.month}: EMI ${money0(r.emi)} " +
                                "(P ${money0(r.principal)} + I ${money0(r.interest)}) \u00B7 " +
                                "Balance ${money0(r.balance)}",
                            13f, color = Theme.sub(this)))
                    }
                }
                scheduleWrap.addView(c)
            }
        }

        var syncing = false
        fun syncSliders() {
            if (syncing) return
            syncing = true
            loanIn.num()?.let { v ->
                if (v in 10000.0..10000000.0) {
                    loanSlider.progress =
                        (ln(v / 10000) / ln(1000.0) * 1000).roundToInt().coerceIn(0, 1000)
                }
            }
            rateIn.num()?.let { rateSlider.progress = (it * 100).roundToInt().coerceIn(0, 2000) }
            tenureSlider.progress = (months() - 1).coerceIn(0, 359)
            syncing = false
        }

        fun update() {
            val principal = loanIn.num()
            val rate = rateIn.num()
            val n = months()
            if (principal == null || principal <= 0 || rate == null || rate < 0 || n <= 0) {
                resText.text = "Enter loan amount, rate and tenure."
                splitWrap.removeAllViews()
                lastSchedule = emptyList(); lastResult = ""
                preText.text = "Enter extra payment to see savings."
                renderSchedule(); return
            }
            val emi = emiOf(principal, rate, n)
            val totalInterest = emi * n - principal
            val fee = feeIn.num() ?: 0.0
            val sb = StringBuilder()
            sb.append("Monthly EMI: ${money(emi)}\n")
            sb.append("Total interest: ${money(totalInterest)}\n")
            sb.append("Total payable: ${money(emi * n)}")
            if (fee > 0) {
                sb.append("\nProcessing fee: ${money(fee)}")
                sb.append("\nEffective cost (interest + fee): ${money(totalInterest + fee)}")
                effectiveRate(principal - fee, emi, n)?.let { eff ->
                    sb.append("\nEffective rate with fee: ${"%.2f".format(eff)}% per year")
                }
            }
            resText.text = sb.toString()
            lastTitle = "EMI ${money0(principal)} @ $rate% / $n months"
            lastResult = "$lastTitle\n$sb"
            splitWrap.removeAllViews()
            splitWrap.addView(SplitBarView(this, principal, max(0.0, totalInterest)).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(14)).apply {
                    topMargin = dp(10)
                }
            })
            splitWrap.addView(label(
                "Principal ${money0(principal)} \u00B7 Interest ${money0(totalInterest)}",
                13f, color = Theme.onPrimaryContainer(this)))
            lastSchedule = schedule(principal, rate, n)

            // Prepayment result
            val extra = extraIn.num() ?: 0.0
            val oneTime = oneTimeIn.num() ?: 0.0
            if (extra <= 0 && oneTime <= 0) {
                preText.text = "Enter extra payment to see how much interest you save."
            } else {
                val oneMonth = (oneTimeMonthIn.num()?.roundToInt() ?: 12).coerceIn(1, n)
                val (taken, interestPaid, newEmi) =
                    simulate(principal, rate, n, extra, oneTime, oneMonth, reduceTenure)
                val saved = totalInterest - interestPaid
                preText.text = if (reduceTenure) {
                    "Loan ends in $taken months (${n - taken} months early)\n" +
                        "Interest saved: ${money(max(0.0, saved))}"
                } else {
                    "Tenure stays $n months, EMI drops to ${money(newEmi)}\n" +
                        "Interest saved: ${money(max(0.0, saved))}"
                }
            }
            syncSliders()
            renderSchedule()
        }

        loanSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser || syncing) return
                val v = 10000 * 1000.0.pow(p / 1000.0)
                loanIn.setText((v / 1000).roundToInt().times(1000).toString())
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        rateSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser || syncing) return
                rateIn.setText((p / 100.0).toString())
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        tenureSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser || syncing) return
                val m = p + 1
                tenureIn.setText(if (tenureInYears)
                    String.format("%.2f", m / 12.0) else m.toString())
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        renderTenureRow()
        renderPrepayRow()
        updateRef = { update() }
        onChange(loanIn, rateIn, tenureIn, feeIn, extraIn, oneTimeIn, oneTimeMonthIn) { update() }
        update()
    }

    /** Annual % rate that makes EMI payments worth `netReceived` today (bisection). */
    private fun effectiveRate(netReceived: Double, emi: Double, months: Int): Double? {
        if (netReceived <= 0 || emi <= 0 || months <= 0) return null
        fun pv(monthlyRate: Double): Double =
            if (monthlyRate == 0.0) emi * months
            else emi * (1 - (1 + monthlyRate).pow(-months)) / monthlyRate
        var lo = 0.0; var hi = 0.1
        if (pv(hi) > netReceived) return null
        repeat(60) {
            val mid = (lo + hi) / 2
            if (pv(mid) > netReceived) lo = mid else hi = mid
        }
        return (lo + hi) / 2 * 12 * 100
    }

    // ---------- GST ----------
    private fun showGst() {
        val amountIn = input("Amount (\u20B9)", number = true)
        val rateIn = input("GST rate % (custom)", number = true)
        persist(amountIn, "calc_gst_amount", "1000")
        persist(rateIn, "calc_gst_rate", "18")
        var addGst = prefs().getBoolean("calc_gst_add", true)
        var intraState = prefs().getBoolean("calc_gst_intra", true)

        body.addView(amountIn)
        body.addView(label("GST slab", 13f, bold = true, color = Theme.sub(this)))
        val slabRow = flowRow()
        body.addView(slabRow)
        body.addView(rateIn)
        val modeRow = flowRow()
        body.addView(modeRow)
        val splitRow = flowRow()
        body.addView(splitRow)

        val (resCard, resText) = resultCard()
        body.addView(sectionTitle("Result"))
        body.addView(resCard)
        body.addView(actionButtons())
        body.addView(disclaimer())

        lateinit var updateRef: () -> Unit
        fun renderChips() {
            slabRow.removeAllViews()
            listOf(0, 5, 12, 18, 28).forEach { slab ->
                slabRow.addView(chip("$slab%", rateIn.num() == slab.toDouble()) {
                    rateIn.setText(slab.toString()); renderChips()
                })
            }
            modeRow.removeAllViews()
            modeRow.addView(chip("Add GST", addGst) {
                addGst = true; prefs().edit().putBoolean("calc_gst_add", true).apply()
                renderChips(); updateRef()
            })
            modeRow.addView(chip("Remove GST (included)", !addGst) {
                addGst = false; prefs().edit().putBoolean("calc_gst_add", false).apply()
                renderChips(); updateRef()
            })
            splitRow.removeAllViews()
            splitRow.addView(chip("CGST + SGST (same state)", intraState) {
                intraState = true; prefs().edit().putBoolean("calc_gst_intra", true).apply()
                renderChips(); updateRef()
            })
            splitRow.addView(chip("IGST (other state)", !intraState) {
                intraState = false; prefs().edit().putBoolean("calc_gst_intra", false).apply()
                renderChips(); updateRef()
            })
        }

        fun update() {
            val amount = amountIn.num(); val rate = rateIn.num()
            if (amount == null || amount < 0 || rate == null || rate < 0) {
                resText.text = "Enter amount and GST rate."; lastResult = ""; return
            }
            val base: Double; val tax: Double; val total: Double
            if (addGst) {
                base = amount; tax = amount * rate / 100; total = amount + tax
            } else {
                total = amount; base = amount * 100 / (100 + rate); tax = amount - base
            }
            val split = if (intraState)
                "CGST (${rate / 2}%): ${money(tax / 2)}\nSGST (${rate / 2}%): ${money(tax / 2)}"
            else "IGST ($rate%): ${money(tax)}"
            val text = "Base price: ${money(base)}\n$split\nTotal GST: ${money(tax)}\n" +
                "Total: ${money(total)}"
            resText.text = text
            lastTitle = "GST $rate% on ${money0(amount)} (${if (addGst) "add" else "remove"})"
            lastResult = "$lastTitle\n$text"
        }

        updateRef = { update() }
        renderChips()
        onChange(amountIn, rateIn) { renderChips(); updateRef() }
        update()
    }

    // ---------- Discount ----------
    private fun showDiscount() {
        val priceIn = input("Price / MRP (\u20B9)", number = true)
        val off1In = input("Discount %", number = true)
        val off2In = input("Extra discount % (double discount, optional)", number = true)
        val flatIn = input("Flat discount (\u20B9, optional)", number = true)
        val gstIn = input("GST % added after discount (optional)", number = true)
        persist(priceIn, "calc_disc_price", "1000")
        persist(off1In, "calc_disc_off1", "20")
        persist(off2In, "calc_disc_off2")
        persist(flatIn, "calc_disc_flat")
        persist(gstIn, "calc_disc_gst")
        body.addView(priceIn); body.addView(off1In); body.addView(off2In)
        body.addView(flatIn); body.addView(gstIn)

        val (resCard, resText) = resultCard()
        body.addView(sectionTitle("Result"))
        body.addView(resCard)
        body.addView(actionButtons())
        body.addView(label(
            "Order: % discount, then extra % discount, then flat \u20B9 off, then GST.",
            12f, color = Theme.sub(this)))

        fun update() {
            val price = priceIn.num(); val off1 = off1In.num() ?: 0.0
            if (price == null || price < 0) {
                resText.text = "Enter the price."; lastResult = ""; return
            }
            val off2 = off2In.num() ?: 0.0
            val flat = flatIn.num() ?: 0.0
            val gst = gstIn.num() ?: 0.0
            val after1 = price * (1 - off1 / 100)
            val after2 = after1 * (1 - off2 / 100)
            val afterFlat = max(0.0, after2 - flat)
            val gstAmt = afterFlat * gst / 100
            val pay = afterFlat + gstAmt
            val save = price - afterFlat
            val effPct = if (price > 0) save / price * 100 else 0.0
            val sb = StringBuilder()
            sb.append("Price: ${money(price)}\n")
            if (off1 > 0) sb.append("After $off1% off: ${money(after1)}\n")
            if (off2 > 0) sb.append("After extra $off2% off: ${money(after2)}\n")
            if (flat > 0) sb.append("After flat ${money0(flat)} off: ${money(afterFlat)}\n")
            if (gst > 0) sb.append("GST $gst% added: ${money(gstAmt)}\n")
            sb.append("You save: ${money(save)} (${"%.1f".format(effPct)}%)\n")
            sb.append("You pay: ${money(pay)}")
            resText.text = sb.toString()
            lastTitle = "Discount on ${money0(price)}"
            lastResult = "$lastTitle\n$sb"
        }
        onChange(priceIn, off1In, off2In, flatIn, gstIn) { update() }
        update()
    }

    // ---------- Percentage ----------
    private fun showPercentage() {
        var type = prefs().getInt("calc_pct_type", 0)
        val aIn = input("First number", number = true)
        val bIn = input("Second number", number = true)
        persist(aIn, "calc_pct_a", "500")
        persist(bIn, "calc_pct_b", "20")
        val typeRow = flowRow()
        body.addView(typeRow)
        val hint = label("", 14f, color = Theme.sub(this))
        body.addView(hint)
        body.addView(aIn); body.addView(bIn)
        val (resCard, resText) = resultCard()
        body.addView(sectionTitle("Result"))
        body.addView(resCard)
        body.addView(actionButtons())

        val labels = listOf(
            "X% of Y" to "First = percentage (X), Second = number (Y)",
            "X is what % of Y" to "First = X, Second = Y",
            "% change X \u2192 Y" to "First = old value (X), Second = new value (Y)",
            "X after \u00B1Y%" to "First = value (X), Second = percentage (Y); negative Y = decrease"
        )

        lateinit var updateRef: () -> Unit
        fun renderTypes() {
            typeRow.removeAllViews()
            labels.forEachIndexed { i, (name, _) ->
                typeRow.addView(chip(name, type == i) {
                    type = i; prefs().edit().putInt("calc_pct_type", i).apply()
                    renderTypes(); updateRef()
                })
            }
            hint.text = labels[type].second
        }

        fun fmt(v: Double) = indianFormat(v, 2)
        fun update() {
            val a = aIn.num(); val b = bIn.num()
            if (a == null || b == null) {
                resText.text = "Enter both numbers."; lastResult = ""; return
            }
            val text = when (type) {
                0 -> "$a% of ${fmt(b)} = ${fmt(a * b / 100)}"
                1 -> if (b == 0.0) "Cannot divide by zero."
                     else "${fmt(a)} is ${fmt(a / b * 100)}% of ${fmt(b)}"
                2 -> if (a == 0.0) "Old value cannot be zero."
                     else {
                         val change = (b - a) / abs(a) * 100
                         val word = when {
                             change > 0 -> "increase"; change < 0 -> "decrease"; else -> "no change"
                         }
                         "${fmt(a)} \u2192 ${fmt(b)} is a ${fmt(abs(change))}% $word"
                     }
                else -> "${fmt(a)} ${if (b >= 0) "increased" else "decreased"} by ${fmt(abs(b))}% = " +
                    fmt(a * (1 + b / 100))
            }
            resText.text = text
            lastTitle = "Percentage: ${labels[type].first}"
            lastResult = text
        }
        renderTypes()
        updateRef = { update() }
        onChange(aIn, bIn) { update() }
        update()
    }

    // ---------- Compare 2 loans ----------
    private fun showCompare() {
        fun loanFields(prefix: String, title: String): Triple<EditText, EditText, EditText> {
            body.addView(sectionTitle(title))
            val amt = input("Loan amount (\u20B9)", number = true)
            val rate = input("Rate (% per year)", number = true)
            val months = input("Tenure (months)", number = true)
            persist(amt, "calc_cmp_${prefix}_amt", "500000")
            persist(rate, "calc_cmp_${prefix}_rate", if (prefix == "a") "9" else "8.5")
            persist(months, "calc_cmp_${prefix}_months", "60")
            body.addView(amt); body.addView(rate); body.addView(months)
            return Triple(amt, rate, months)
        }
        val a = loanFields("a", "Loan A")
        val b = loanFields("b", "Loan B")
        val (resCard, resText) = resultCard()
        body.addView(sectionTitle("Result"))
        body.addView(resCard)
        body.addView(actionButtons())
        body.addView(disclaimer())

        fun loanResult(f: Triple<EditText, EditText, EditText>): Pair<Double, Double>? {
            val p = f.first.num(); val r = f.second.num(); val n = f.third.num()?.roundToInt()
            if (p == null || p <= 0 || r == null || r < 0 || n == null || n <= 0) return null
            val emi = emiOf(p, r, n)
            return emi to (emi * n - p)
        }

        fun update() {
            val ra = loanResult(a); val rb = loanResult(b)
            if (ra == null || rb == null) {
                resText.text = "Enter both loans fully."; lastResult = ""; return
            }
            val cheaper = when {
                ra.second < rb.second -> "Loan A is cheaper by ${money(rb.second - ra.second)} in interest."
                rb.second < ra.second -> "Loan B is cheaper by ${money(ra.second - rb.second)} in interest."
                else -> "Both loans cost the same interest."
            }
            val text = "Loan A: EMI ${money(ra.first)} \u00B7 Interest ${money(ra.second)}\n" +
                "Loan B: EMI ${money(rb.first)} \u00B7 Interest ${money(rb.second)}\n" +
                cheaper
            resText.text = text
            lastTitle = "Loan comparison"
            lastResult = text
        }
        onChange(a.first, a.second, a.third, b.first, b.second, b.third) { update() }
        update()
    }

    // ---------- Solve for ----------
    private fun showSolve() {
        var solveFor = prefs().getString("calc_solve_for", "loan") ?: "loan"
        val emiIn = input("Monthly EMI (\u20B9)", number = true)
        val loanIn = input("Loan amount (\u20B9)", number = true)
        val rateIn = input("Rate (% per year)", number = true)
        val monthsIn = input("Tenure (months)", number = true)
        val feeIn = input("Processing fee (\u20B9, optional)", number = true)
        persist(emiIn, "calc_solve_emi", "10000")
        persist(loanIn, "calc_solve_loan", "500000")
        persist(rateIn, "calc_solve_rate", "9")
        persist(monthsIn, "calc_solve_months", "60")
        persist(feeIn, "calc_solve_fee")

        val solveRow = flowRow()
        body.addView(label("I know the EMI \u2014 find:", 14f, bold = true))
        body.addView(solveRow)
        body.addView(emiIn); body.addView(loanIn); body.addView(rateIn)
        body.addView(monthsIn); body.addView(feeIn)
        val (resCard, resText) = resultCard()
        body.addView(sectionTitle("Result"))
        body.addView(resCard)
        body.addView(actionButtons())
        body.addView(disclaimer())

        lateinit var updateRef: () -> Unit
        fun renderRow() {
            solveRow.removeAllViews()
            listOf("loan" to "Loan amount", "tenure" to "Tenure", "rate" to "Rate")
                .forEach { (value, name) ->
                    solveRow.addView(chip(name, solveFor == value) {
                        solveFor = value
                        prefs().edit().putString("calc_solve_for", value).apply()
                        renderRow(); updateRef()
                    })
                }
            loanIn.visibility = if (solveFor == "loan") View.GONE else View.VISIBLE
            monthsIn.visibility = if (solveFor == "tenure") View.GONE else View.VISIBLE
            rateIn.visibility = if (solveFor == "rate") View.GONE else View.VISIBLE
        }

        fun update() {
            val emi = emiIn.num()
            if (emi == null || emi <= 0) {
                resText.text = "Enter the EMI."; lastResult = ""; return
            }
            val fee = feeIn.num() ?: 0.0
            var text: String? = null
            var loanAmt: Double? = null
            var monthsVal: Int? = null
            when (solveFor) {
                "loan" -> {
                    val rate = rateIn.num(); val n = monthsIn.num()?.roundToInt()
                    if (rate != null && rate >= 0 && n != null && n > 0) {
                        val r = rate / 12 / 100
                        loanAmt = if (r == 0.0) emi * n
                            else emi * (1 - (1 + r).pow(-n)) / r
                        monthsVal = n
                        text = "You can borrow about ${money(loanAmt)}\n" +
                            "Total payable: ${money(emi * n)} \u00B7 " +
                            "Interest: ${money(emi * n - loanAmt)}"
                    }
                }
                "tenure" -> {
                    val loan = loanIn.num(); val rate = rateIn.num()
                    if (loan != null && loan > 0 && rate != null && rate >= 0) {
                        val r = rate / 12 / 100
                        if (r > 0 && emi <= loan * r) {
                            text = "EMI is too small \u2014 it does not even cover monthly interest " +
                                "(${money(loan * r)}). The loan would never end."
                        } else {
                            val n = if (r == 0.0) loan / emi
                                else ln(emi / (emi - loan * r)) / ln(1 + r)
                            monthsVal = n.roundToInt()
                            loanAmt = loan
                            text = "Tenure: about ${"%.1f".format(n)} months " +
                                "(${"%.1f".format(n / 12)} years)\n" +
                                "Total payable: ${money(emi * n)} \u00B7 " +
                                "Interest: ${money(emi * n - loan)}"
                        }
                    }
                }
                else -> { // rate
                    val loan = loanIn.num(); val n = monthsIn.num()?.roundToInt()
                    if (loan != null && loan > 0 && n != null && n > 0) {
                        if (emi * n < loan) {
                            text = "Total of EMIs is less than the loan \u2014 check the numbers."
                        } else {
                            loanAmt = loan; monthsVal = n
                            val eff = effectiveRate(loan, emi, n)
                            text = if (eff == null) "Could not solve the rate."
                                else "Interest rate: about ${"%.2f".format(eff)}% per year\n" +
                                    "Total interest: ${money(emi * n - loan)}"
                        }
                    }
                }
            }
            if (text == null) {
                resText.text = "Fill the other fields."; lastResult = ""; return
            }
            if (fee > 0 && loanAmt != null && monthsVal != null && monthsVal > 0) {
                val eff = effectiveRate(loanAmt - fee, emi, monthsVal)
                text += "\nWith ${money0(fee)} processing fee, effective cost: " +
                    money(emi * monthsVal - loanAmt + fee) +
                    if (eff != null) " (effective rate ${"%.2f".format(eff)}%)" else ""
            }
            resText.text = text
            lastTitle = "Solve for $solveFor (EMI ${money0(emi)})"
            lastResult = "$lastTitle\n$text"
        }
        renderRow()
        updateRef = { update() }
        onChange(emiIn, loanIn, rateIn, monthsIn, feeIn) { update() }
        update()
    }

    // ---------- History ----------
    private fun showHistory() {
        val list = Store.list(this, "calc_history")
        if (list.isEmpty()) {
            body.addView(emptyState("calc", "No saved calculations",
                "Use Save on any result to keep it here."))
            return
        }
        body.addView(label("Last ${list.size} saved calculations", 14f,
            color = Theme.sub(this)))
        list.forEach { h ->
            val c = card()
            val name = h.optString("name")
            c.addView(label(
                if (name.isNotEmpty()) name else h.optString("title"),
                16f, bold = true))
            if (name.isNotEmpty())
                c.addView(label(h.optString("title"), 13f, color = Theme.sub(this)))
            c.addView(label(h.optString("summary"), 14f))
            c.addView(label(fmtDate(h.optLong("at")), 12f, color = Theme.sub(this)))
            c.addView(actionRow(
                smallBtn("Copy") {
                    val cm = getSystemService(android.content.ClipboardManager::class.java)
                    cm.setPrimaryClip(android.content.ClipData.newPlainText(
                        "KD Daily", h.optString("summary")))
                    toast("Copied")
                },
                smallBtn("Share") { shareText(h.optString("summary")) },
                smallBtn("Delete", Theme.danger) {
                    Store.saveList(this, "calc_history",
                        Store.list(this, "calc_history")
                            .filter { it.optLong("id") != h.optLong("id") })
                    show()
                }
            ))
            body.addView(c)
        }
        body.addView(btn("Clear history", Theme.danger) {
            Store.saveList(this, "calc_history", emptyList()); show()
        })
    }
}
