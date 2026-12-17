package com.kuldeep.kddaily

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.pow

fun money(v: Double): String = "\u20B9" + "%,.2f".format(v)

/** Old versions stored Hindi category names; show them in English. */
fun categoryLabel(raw: String): String = when (raw) {
    "Khana" -> "Food"
    else -> raw
}

class ExpenseActivity : Activity() {
    private lateinit var body: LinearLayout
    private var isIncome = false
    private var category = "Food"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Expense Tracker", "Track income and spending")
        show()
    }

    private fun show() {
        body.removeAllViews()
        val items = Store.list(this, "expenses")
        val now = Calendar.getInstance()
        val monthItems = items.filter {
            val c = Calendar.getInstance().apply { timeInMillis = it.optLong("at") }
            c.get(Calendar.YEAR) == now.get(Calendar.YEAR) && c.get(Calendar.MONTH) == now.get(Calendar.MONTH)
        }
        val income = monthItems.filter { it.optBoolean("income") }.sumOf { it.optDouble("amount") }
        val expense = monthItems.filter { !it.optBoolean("income") }.sumOf { it.optDouble("amount") }

        val summary = tonalCard()
        summary.addView(label("This month", 13f, bold = true,
            color = Theme.onPrimaryContainer(this)))
        val cols = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        fun stat(title: String, value: Double): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(TextView(this@ExpenseActivity).apply {
                text = title; textSize = 12f
                setTextColor(Theme.onPrimaryContainer(this@ExpenseActivity))
            })
            addView(TextView(this@ExpenseActivity).apply {
                text = money(value); textSize = 17f; typeface = bold()
                setTextColor(Theme.onPrimaryContainer(this@ExpenseActivity))
                setPadding(0, dp(2), 0, 0)
            })
        }
        cols.addView(stat("Income", income))
        cols.addView(stat("Spent", expense))
        cols.addView(stat("Saved", income - expense))
        summary.addView(cols)
        body.addView(summary)

        body.addView(sectionTitle("Add entry"))
        val amountIn = input("Amount (\u20B9)", number = true)
        val noteIn = input("Note, e.g. Groceries, Salary, Fuel")
        body.addView(amountIn); body.addView(noteIn)

        val typeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        body.addView(typeRow)
        val catWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(catWrap)

        fun renderSelectors() {
            typeRow.removeAllViews()
            typeRow.addView(chip("Expense", !isIncome) { isIncome = false; renderSelectors() })
            typeRow.addView(chip("Income", isIncome) { isIncome = true; renderSelectors() })
            catWrap.removeAllViews()
            val cats = listOf("Food", "Travel", "Shopping", "Bills", "Health", "Salary", "Other")
            var rowLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            cats.forEachIndexed { i, cat ->
                if (i == 4) { catWrap.addView(rowLayout)
                    rowLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL } }
                rowLayout.addView(chip(cat, category == cat) { category = cat; renderSelectors() })
            }
            catWrap.addView(rowLayout)
        }
        renderSelectors()

        body.addView(btn("Add entry") {
            val amt = amountIn.text.toString().toDoubleOrNull()
            if (amt == null || amt <= 0) { toast("Enter a valid amount"); return@btn }
            val all = Store.list(this, "expenses")
            all.add(0, JSONObject().apply {
                put("id", System.currentTimeMillis()); put("amount", amt)
                put("income", isIncome); put("category", category)
                put("note", noteIn.text.toString().trim()); put("at", System.currentTimeMillis())
            })
            Store.saveList(this, "expenses", all)
            toast("Entry added"); show()
        })

        body.addView(sectionTitle("Recent entries"))
        if (items.isEmpty()) body.addView(emptyState("expense", "No entries yet",
            "Add your first income or expense above."))
        items.take(100).forEach { e ->
            val c = card()
            val inc = e.optBoolean("income")
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(label(categoryLabel(e.optString("category")) +
                if (e.optString("note").isNotEmpty()) " \u00B7 ${e.optString("note")}" else "",
                15f, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            top.addView(label("${if (inc) "+" else "-"} ${money(e.optDouble("amount"))}",
                16f, bold = true,
                color = if (inc) Theme.secondary(this) else Theme.error(this)))
            c.addView(top)
            c.addView(label(fmtDay(e.optLong("at")), 12f, color = Theme.sub(this)))
            c.addView(row(smallBtn("Delete", Theme.danger) {
                Store.saveList(this, "expenses",
                    Store.list(this, "expenses").filter { it.optLong("id") != e.optLong("id") })
                show()
            }))
            body.addView(c)
        }
    }
}

class CalcActivity : Activity() {
    private lateinit var body: LinearLayout
    private var mode = "EMI"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("EMI / GST Calculator", "Quick money calculations")
        show()
    }

    private fun show() {
        body.removeAllViews()
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("EMI", "GST", "Discount", "Percentage").forEach { m ->
            modeRow.addView(chip(m, mode == m) { mode = m; show() })
        }
        body.addView(modeRow)

        val resultCard = tonalCard()
        val result = label("Your result will appear here.", 16f,
            color = Theme.onPrimaryContainer(this))
        resultCard.addView(result)

        fun showResult(text: String) {
            result.text = text
            result.setTextColor(Theme.onPrimaryContainer(this))
            result.typeface = bold(); result.textSize = 17f
        }

        when (mode) {
            "EMI" -> {
                val p = input("Loan amount (\u20B9)", number = true)
                val r = input("Interest rate (% per year)", number = true)
                val n = input("Duration (months)", number = true)
                body.addView(p); body.addView(r); body.addView(n)
                body.addView(btn("Calculate EMI") {
                    val principal = p.text.toString().toDoubleOrNull()
                    val rate = r.text.toString().toDoubleOrNull()
                    val months = n.text.toString().toDoubleOrNull()
                    if (principal == null || rate == null || months == null || months <= 0) {
                        toast("Enter all three numbers"); return@btn
                    }
                    val monthly = rate / 12 / 100
                    val emi = if (monthly == 0.0) principal / months
                    else principal * monthly * (1 + monthly).pow(months) / ((1 + monthly).pow(months) - 1)
                    showResult("Monthly EMI: ${money(emi)}\n" +
                        "Total payable: ${money(emi * months)}\n" +
                        "Total interest: ${money(emi * months - principal)}")
                })
            }
            "GST" -> {
                val amt = input("Amount (\u20B9)", number = true)
                val rate = input("GST rate %, e.g. 18", number = true)
                body.addView(amt); body.addView(rate)
                body.addView(btn("Add GST to amount") {
                    val a = amt.text.toString().toDoubleOrNull(); val g = rate.text.toString().toDoubleOrNull()
                    if (a == null || g == null) { toast("Enter both numbers"); return@btn }
                    val tax = a * g / 100
                    showResult("GST: ${money(tax)}\nTotal: ${money(a + tax)}")
                })
                body.addView(btn("Remove GST from total", Theme.accent2) {
                    val a = amt.text.toString().toDoubleOrNull(); val g = rate.text.toString().toDoubleOrNull()
                    if (a == null || g == null) { toast("Enter both numbers"); return@btn }
                    val base = a * 100 / (100 + g)
                    showResult("Base price: ${money(base)}\nGST included: ${money(a - base)}")
                })
            }
            "Discount" -> {
                val price = input("Price (\u20B9)", number = true)
                val off = input("Discount %", number = true)
                body.addView(price); body.addView(off)
                body.addView(btn("Calculate discounted price") {
                    val p = price.text.toString().toDoubleOrNull(); val d = off.text.toString().toDoubleOrNull()
                    if (p == null || d == null) { toast("Enter both numbers"); return@btn }
                    val save = p * d / 100
                    showResult("You save: ${money(save)}\nYou pay: ${money(p - save)}")
                })
            }
            else -> {
                val a = input("Number, e.g. 500", number = true)
                val b = input("Percentage %, e.g. 20", number = true)
                body.addView(a); body.addView(b)
                body.addView(btn("Calculate percentage") {
                    val x = a.text.toString().toDoubleOrNull(); val y = b.text.toString().toDoubleOrNull()
                    if (x == null || y == null) { toast("Enter both numbers"); return@btn }
                    showResult("$y% of $x = ${"%,.2f".format(x * y / 100)}")
                })
            }
        }
        body.addView(sectionTitle("Result"))
        body.addView(resultCard)
    }
}
