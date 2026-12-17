package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.autofill.AutofillManager
import android.widget.LinearLayout
import android.widget.Switch
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class SettingsActivity : Activity() {
    private lateinit var body: LinearLayout

    companion object { const val VERSION_NAME = "1.1.0" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Settings", "Theme, backup, permissions and updates")
        show()
    }

    override fun onResume() { super.onResume(); show() }

    /** A settings row with a switch on the right. */
    private fun switchRow(title: String, subtitle: String, checked: Boolean,
                          onChange: (Boolean) -> Unit): LinearLayout {
        val rowLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        texts.addView(label(title, 15f, bold = true))
        texts.addView(label(subtitle, 13f, color = Theme.sub(this)))
        rowLayout.addView(texts)
        rowLayout.addView(Switch(this).apply {
            isChecked = checked
            thumbTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Theme.onPrimary(this@SettingsActivity), Theme.sub(this@SettingsActivity)))
            trackTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Theme.primary(this@SettingsActivity), Theme.outline(this@SettingsActivity)))
            setOnCheckedChangeListener { _, value -> onChange(value) }
        })
        return rowLayout
    }

    private fun show() {
        body.removeAllViews()
        val prefs = getSharedPreferences("kd", Context.MODE_PRIVATE)

        // ---- About ----
        body.addView(sectionTitle("About").apply { setPadding(0, 0, 0, dp(8)) })
        val about = card()
        about.addView(label("KD Daily", 17f, bold = true))
        about.addView(label("Version $VERSION_NAME (2)\nPackage: com.kuldeep.kddaily\n" +
            "15 everyday tools in one app. Your data stays on this phone. " +
            "The internet is used only to check for updates.",
            14f, color = Theme.sub(this)))
        body.addView(about)

        // ---- App Updates ----
        body.addView(sectionTitle("App updates"))
        val updateStatus = label("Check whether a newer version is available.",
            14f, color = Theme.sub(this))
        val updateCard = card()
        updateCard.addView(updateStatus)
        body.addView(updateCard)
        body.addView(btn("Check for updates") {
            updateStatus.text = "Checking..."
            Thread {
                try {
                    val conn = URL("https://api.github.com/repos/imkuldeepdangi/KD-Daily/releases/latest")
                        .openConnection() as HttpURLConnection
                    conn.setRequestProperty("Accept", "application/vnd.github+json")
                    conn.connectTimeout = 10000; conn.readTimeout = 10000
                    if (conn.responseCode == 404) {
                        runOnUiThread { updateStatus.text =
                            "No release published yet. You are on version $VERSION_NAME." }
                        return@Thread
                    }
                    val json = JSONObject(conn.inputStream.bufferedReader().readText())
                    val tag = json.optString("tag_name").removePrefix("v")
                    val assets = json.optJSONArray("assets")
                    var apkUrl = json.optString("html_url")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.optJSONObject(i)
                            if (a != null && a.optString("name").endsWith(".apk")) {
                                apkUrl = a.optString("browser_download_url"); break
                            }
                        }
                    }
                    runOnUiThread {
                        if (isNewer(tag, VERSION_NAME)) {
                            updateStatus.text = "Version $tag is available."
                            body.addView(btn("Download version $tag", Theme.accent2) {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl)))
                            }, 4)
                        } else {
                            updateStatus.text = "You are on the latest version ($VERSION_NAME)."
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        updateStatus.text =
                            "Could not check for updates. Check your internet connection and try again."
                    }
                }
            }.start()
        })

        // ---- Appearance ----
        body.addView(sectionTitle("Appearance"))
        val appearance = card()
        appearance.addView(label("Theme", 15f, bold = true))
        val current = prefs.getString("theme", "system")
        val themeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0)
        }
        listOf("system" to "System", "light" to "Light", "dark" to "Dark").forEach { (value, text) ->
            themeRow.addView(chip(text, current == value) { setThemeMode(value) })
        }
        appearance.addView(themeRow)
        body.addView(appearance)

        // ---- Security & reminders ----
        body.addView(sectionTitle("Security and reminders"))
        val security = card()
        security.addView(switchRow("App lock",
            "Ask for fingerprint or PIN when the app opens",
            prefs.getBoolean("app_lock", false)) { value ->
            prefs.edit().putBoolean("app_lock", value).apply()
            if (value) MainActivity.unlockedThisSession = true
            toast(if (value) "App lock on" else "App lock off")
        })
        security.addView(switchRow("Reminder vibration",
            "Vibrate when a reminder notification arrives",
            prefs.getBoolean("vibrate", true)) { value ->
            prefs.edit().putBoolean("vibrate", value).apply()
        })
        body.addView(security)

        // ---- Backup ----
        body.addView(sectionTitle("Data backup"))
        body.addView(label(
            "Backs up notes, to-dos, expenses, habits and bill reminders to a file. " +
                "Password Wallet and Secure Notes stay ENCRYPTED in the backup, never plain text, " +
                "so they can only be restored on this phone.",
            13f, color = Theme.sub(this)))
        body.addView(btn("Export backup", Theme.accent2) {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "kd-daily-backup.json")
            }
            @Suppress("DEPRECATION") startActivityForResult(intent, 201)
        })
        body.addView(btn("Import backup", Theme.accent2) {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
            }
            @Suppress("DEPRECATION") startActivityForResult(intent, 202)
        })

        // ---- Storage ----
        body.addView(sectionTitle("Storage"))
        fun dirSize(name: String): Long {
            val dir = java.io.File(getExternalFilesDir(null), name)
            return dir.listFiles()?.sumOf { it.length() } ?: 0L
        }
        val recMb = dirSize("recordings") / 1024 / 1024
        val screenMb = dirSize("screen-recordings") / 1024 / 1024
        val storage = card()
        storage.addView(label("Voice recordings: $recMb MB", 14f))
        storage.addView(label("Screen recordings: $screenMb MB", 14f))
        body.addView(storage)
        body.addView(btn("Delete all recordings", Theme.danger) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Delete all recordings?")
                .setMessage("All voice and screen recordings will be deleted. This cannot be undone.")
                .setPositiveButton("Delete") { _, _ ->
                    listOf("recordings", "screen-recordings").forEach { name ->
                        java.io.File(getExternalFilesDir(null), name)
                            .listFiles()?.forEach { it.delete() }
                    }
                    toast("Recordings deleted"); show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })

        // ---- Permissions ----
        body.addView(sectionTitle("Permissions"))
        fun permRow(name: String, why: String, granted: Boolean, action: () -> Unit) {
            val c = card()
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(label(name, 15f, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            top.addView(label(if (granted) "Granted" else "Not granted", 12f, bold = true,
                color = if (granted) Theme.secondary(this) else Theme.error(this)))
            c.addView(top)
            c.addView(label(why, 13f, color = Theme.sub(this)))
            if (!granted) c.addView(row(smallBtn("Turn on") { action() }))
            body.addView(c)
        }
        val am = getSystemService(AutofillManager::class.java)
        permRow("Password auto-fill",
            "For Password Wallet. Choose 'KD Daily Password Wallet' as the autofill service in Settings.",
            am != null && am.hasEnabledAutofillServices()) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE).apply {
                    data = Uri.parse("package:$packageName")
                })
            } catch (e: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            permRow("Notifications",
                "For to-do, bill/birthday and habit reminders.",
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }
        permRow("Microphone", "For Voice Notes and Voice Recording.",
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
        }
        permRow("Location (GPS)", "For the Speedometer.",
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 3)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            val alarm = getSystemService(AlarmManager::class.java)
            permRow("Exact alarms", "So reminders ring at exactly the right time.",
                alarm.canScheduleExactAlarms()) {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:$packageName")))
                } catch (e: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
        }
        body.addView(label(
            "Screen recording permission is asked by your phone each time you start recording. " +
                "That is an Android rule.",
            13f, color = Theme.sub(this)))

        // ---- Danger zone ----
        body.addView(sectionTitle("Danger zone"))
        body.addView(btn("Delete all data", Theme.danger) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Delete all data?")
                .setMessage("Notes, to-dos, expenses, habits and Password Wallet will all be deleted. Take a backup first!")
                .setPositiveButton("Delete everything") { _, _ ->
                    getSharedPreferences("kd", Context.MODE_PRIVATE).edit().clear().apply()
                    listOf("recordings", "screen-recordings").forEach { name ->
                        java.io.File(getExternalFilesDir(null), name)
                            .listFiles()?.forEach { it.delete() }
                    }
                    toast("All data deleted")
                    show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        })
    }

    private fun setThemeMode(mode: String) {
        getSharedPreferences("kd", Context.MODE_PRIVATE).edit().putString("theme", mode).apply()
        recreate()
    }

    private fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split(".").map { it.toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        try {
            when (requestCode) {
                201 -> {
                    val backup = JSONObject().apply {
                        put("app", "KD Daily"); put("version", 1)
                        for (key in listOf("notes", "todos", "expenses", "habits", "bills",
                            "secure_notes", "vault")) {
                            put(key, Store.load(this@SettingsActivity, key))
                        }
                    }
                    contentResolver.openOutputStream(uri)?.use {
                        it.write(backup.toString(2).toByteArray())
                    }
                    toast("Backup saved")
                }
                202 -> {
                    val text = contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.readText() ?: throw Exception("empty")
                    val backup = JSONObject(text)
                    for (key in listOf("notes", "todos", "expenses", "habits", "bills",
                        "secure_notes", "vault")) {
                        backup.optJSONArray(key)?.let { Store.save(this, key, it) }
                    }
                    Scheduler.rescheduleAll(this)
                    toast("Backup restored")
                    show()
                }
            }
        } catch (e: Exception) {
            toast("Backup failed. Please check the file.")
        }
    }
}
