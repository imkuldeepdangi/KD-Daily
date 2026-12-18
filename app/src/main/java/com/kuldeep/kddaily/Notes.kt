package com.kuldeep.kddaily

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Notes + Secure Notes (v2.0.0 batch C).
 *
 * Plain notes store ("notes"): [{id,title,text,at,createdAt,pinned,archived,
 * color,labels[<=3],checklist,items[{text,done}],trashedAt}] — legacy
 * {id,title,text,at} loads with defaults, nothing is lost.
 *
 * Secure notes store ("secure_notes"): [{id,at,trashedAt,enc}] where enc is
 * Crypto.encrypt(JSON of the whole note incl. title/text/labels/items and
 * versions[<=5]). Legacy {id,title:enc,text:enc,at} still loads and is
 * rewritten in the new format on the next save. Title/body/tags are never
 * stored, logged, notified or shown while locked; search runs in memory
 * only after unlock. FLAG_SECURE is always on in secure mode and the vault
 * auto-locks per pref "vault_autolock_min" (minutes; 0 = as soon as the app
 * is backgrounded, negative = never, default 5).
 *
 * Quick-add: intent extra "quick_add" = "note" | "voice" (plain only),
 * optional "quick_add_text" prefill. Secure mode queues it until unlock.
 */
abstract class NotesBase(private val secure: Boolean) : Activity() {
    private lateinit var body: LinearLayout
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var pendingVoiceInEditor: Boolean? = null
    private val handler = Handler(Looper.getMainLooper())
    private val key get() = if (secure) "secure_notes" else "notes"
    private val prefs get() = getSharedPreferences("kd", Context.MODE_PRIVATE)

    // Lock state (secure mode)
    private var unlocked = false
    private var pausedAt = 0L
    private var unlocking = false
    private var externalFlow = false // our own document picker / share sheet
    private var pendingQuickAdd: String? = null
    private var pendingQuickText: String? = null

    // List state
    private var filter = "all" // all | archived | trash
    private var labelFilter: String? = null
    private var query = ""
    private var listContainer: LinearLayout? = null
    private var chipsContainer: LinearLayout? = null
    private var lastDeletedId = 0L

    // Editor state
    private var draftNote: JSONObject? = null
    private var editorIsNew = false
    private var openSnapshot = ""
    private var openNoteCopy: JSONObject? = null
    private var titleIn: EditText? = null
    private var textIn: EditText? = null
    private var itemsContainer: LinearLayout? = null
    private var metaLabel: TextView? = null
    private var statusLabel: TextView? = null
    private var voiceStatus: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (secure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        body = screen(
            if (secure) "Secure Notes" else "Notes",
            if (secure) "Encrypted, behind your fingerprint or PIN" else null
        )
        pendingQuickAdd = intent?.getStringExtra("quick_add")
        pendingQuickText = intent?.getStringExtra("quick_add_text")
        if (secure) {
            showLocked()
            unlockThenShow()
        } else {
            unlocked = true
            showList()
            consumeQuickAdd()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingQuickAdd = intent?.getStringExtra("quick_add")
        pendingQuickText = intent?.getStringExtra("quick_add_text")
        if (!secure || unlocked) consumeQuickAdd()
    }

    private fun consumeQuickAdd() {
        val action = pendingQuickAdd ?: return
        pendingQuickAdd = null
        val prefill = pendingQuickText
        pendingQuickText = null
        when (action) {
            "note" -> openEditor(null, prefillTitle = prefill)
            "voice" -> if (!secure) startVoice(inEditor = false)
        }
    }

    // ------------------------------------------------------------ locking ----

    private fun showLocked() {
        draftNote = null
        body.removeAllViews()
        body.addView(emptyState("secure", "Locked",
            "Unlock to view your secure notes."))
        body.addView(btn("Unlock") { unlockThenShow() })
    }

    private fun unlockThenShow() {
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isDeviceSecure) {
            body.removeAllViews()
            body.addView(emptyState("secure", "Screen lock required",
                "Set a PIN, pattern or fingerprint lock on your phone first. " +
                    "Secure Notes stays off until then, so your notes stay protected."))
            body.addView(btn("Try again") { unlockThenShow() })
            return
        }
        unlocking = true
        val intent = km.createConfirmDeviceCredentialIntent("Secure Notes", "Unlock to view your notes")
        @Suppress("DEPRECATION") startActivityForResult(intent, 77)
    }

    private fun lockNow() {
        unlocked = false
        pausedAt = 0
        query = ""
        showLocked()
    }

    override fun onPause() {
        super.onPause()
        if (secure && unlocked && !unlocking && !externalFlow) {
            pausedAt = System.currentTimeMillis()
        }
    }

    override fun onResume() {
        super.onResume()
        if (secure && unlocked && pausedAt > 0) {
            val limitMin = prefs.getInt("vault_autolock_min", 5)
            val elapsed = System.currentTimeMillis() - pausedAt
            pausedAt = 0
            if (limitMin >= 0 && elapsed > limitMin * 60000L) {
                lockNow()
                unlockThenShow()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            77 -> {
                unlocking = false
                if (resultCode == RESULT_OK) {
                    unlocked = true
                    showList()
                    consumeQuickAdd()
                } else {
                    toast("Unlock cancelled")
                    if (!unlocked) finish()
                }
            }
            81 -> { // export document chosen
                externalFlow = false
                val uri = data?.data
                val pass = pendingExportPass
                pendingExportPass = null
                if (resultCode == RESULT_OK && uri != null && pass != null) {
                    try {
                        val payload = buildExport(pass)
                        contentResolver.openOutputStream(uri)?.use {
                            it.write(payload.toByteArray(Charsets.UTF_8))
                        }
                        toast("Encrypted backup saved")
                    } catch (e: Exception) {
                        toast("Could not save the backup file")
                    }
                }
            }
            82 -> { // import document chosen
                externalFlow = false
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    try {
                        val text = contentResolver.openInputStream(uri)
                            ?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
                        askImportPassphrase(text)
                    } catch (e: Exception) {
                        toast("Could not read that file")
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ storage ----

    private fun withDefaults(o: JSONObject): JSONObject {
        if (!o.has("createdAt")) o.put("createdAt", o.optLong("at", o.optLong("id")))
        if (!o.has("pinned")) o.put("pinned", false)
        if (!o.has("archived")) o.put("archived", false)
        if (!o.has("color")) o.put("color", 0)
        if (!o.has("labels")) o.put("labels", JSONArray())
        if (!o.has("checklist")) o.put("checklist", false)
        if (!o.has("items")) o.put("items", JSONArray())
        if (!o.has("trashedAt")) o.put("trashedAt", 0L)
        if (!o.has("title")) o.put("title", "")
        if (!o.has("text")) o.put("text", "")
        return o
    }

    private fun readNotes(): MutableList<JSONObject> {
        val raw = Store.list(this, key)
        if (!secure) return raw.map { withDefaults(it) }.toMutableList()
        if (!unlocked) return mutableListOf()
        return raw.mapNotNull { o ->
            try {
                val note = if (o.has("enc")) {
                    JSONObject(Crypto.decrypt(o.optString("enc")))
                } else {
                    // Legacy format: title/text encrypted separately.
                    JSONObject().apply {
                        put("id", o.optLong("id"))
                        put("title", Crypto.decrypt(o.optString("title")))
                        put("text", Crypto.decrypt(o.optString("text")))
                        put("at", o.optLong("at"))
                    }
                }
                if (!note.has("id")) note.put("id", o.optLong("id"))
                if (!note.has("at")) note.put("at", o.optLong("at"))
                withDefaults(note)
            } catch (e: Exception) { null }
        }.toMutableList()
    }

    private fun writeNotes(notes: List<JSONObject>) {
        if (!secure) { Store.saveList(this, key, notes); return }
        Store.saveList(this, key, notes.map { o ->
            JSONObject().apply {
                put("id", o.optLong("id"))
                put("at", o.optLong("at"))
                put("trashedAt", o.optLong("trashedAt", 0))
                put("enc", Crypto.encrypt(o.toString()))
            }
        })
    }

    private fun upsert(note: JSONObject) {
        val notes = readNotes()
        val idx = notes.indexOfFirst { it.optLong("id") == note.optLong("id") }
        if (idx >= 0) notes[idx] = note else notes.add(0, note)
        writeNotes(notes)
    }

    private fun trashRetentionDays(): Int {
        val v = if (secure && prefs.contains("secure_trash_days"))
            prefs.getInt("secure_trash_days", 30)
        else prefs.getInt("notes_trash_days", 30)
        return v // <= 0 means keep forever
    }

    private fun purgeTrash(notes: MutableList<JSONObject>): MutableList<JSONObject> {
        val days = trashRetentionDays()
        if (days <= 0) return notes
        val cutoff = System.currentTimeMillis() - days * 86400000L
        val kept = notes.filter {
            val t = it.optLong("trashedAt", 0)
            t == 0L || t > cutoff
        }.toMutableList()
        if (kept.size != notes.size) writeNotes(kept)
        return kept
    }

    // --------------------------------------------------------------- list ----

    private fun noteColors(): List<Pair<String, Int>> {
        val night = Theme.night(this)
        fun c(hex: String) = Color.parseColor(hex)
        return listOf(
            "Default" to Theme.card(this),
            "Yellow" to if (night) c("#4A4020") else c("#FFF3C4"),
            "Green" to if (night) c("#1E4634") else c("#D3F2DF"),
            "Blue" to if (night) c("#1E3A5C") else c("#D6E9FF"),
            "Pink" to if (night) c("#52243A") else c("#FFDDE8"),
            "Purple" to if (night) c("#3A2A5C") else c("#E7DEFF"),
            "Orange" to if (night) c("#54341A") else c("#FFE3C7"),
            "Grey" to if (night) c("#33333F") else c("#E8E8EE")
        )
    }

    private fun showList() {
        draftNote = null
        body.removeAllViews()

        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        topRow.addView(btn("New note") { openEditor(null) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { rightMargin = dp(8); bottomMargin = dp(12) }
        })
        if (!secure) {
            topRow.addView(btn("Templates", Theme.accent2) { templateDialog() }.apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { bottomMargin = dp(12) }
            })
        }
        body.addView(topRow)

        if (!secure) {
            val voiceRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val langChipHolder = LinearLayout(this)
            fun renderLang() {
                langChipHolder.removeAllViews()
                langChipHolder.addView(chip(voiceLangLabel(), true) {
                    cycleVoiceLang(); renderLang()
                })
            }
            renderLang()
            voiceRow.addView(langChipHolder)
            voiceRow.addView(smallBtn("Voice note", Theme.accent2) { startVoice(inEditor = false) })
            body.addView(voiceRow)
            voiceStatus = label("", 14f, color = Theme.sub(this))
                .apply { visibility = View.GONE }
            body.addView(voiceStatus)
        } else {
            body.addView(actionRow(
                smallBtn("Export (encrypted)") { exportDialog() },
                smallBtn("Import") { importPicker() },
                smallBtn("Lock now", Theme.danger) { lockNow() }
            ))
        }

        val searchIn = input("Search notes").apply {
            setText(query)
            setSelection(text.length)
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    renderList()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        body.addView(searchIn)

        chipsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(chipsContainer)
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(listContainer)
        renderChips()
        renderList()
    }

    private fun renderChips() {
        val holder = chipsContainer ?: return
        holder.removeAllViews()
        val notes = readNotes()
        val trashCount = notes.count { it.optLong("trashedAt", 0) > 0 }
        val row1 = flowRow()
        listOf("all" to "All", "archived" to "Archived",
            "trash" to if (trashCount > 0) "Trash ($trashCount)" else "Trash")
            .forEach { (value, text) ->
                row1.addView(chip(text, filter == value) {
                    filter = value; renderChips(); renderList()
                })
            }
        row1.addView(chip(sortLabel(), false) { sortDialog() })
        row1.addView(chip(if (isGrid()) "Grid view" else "List view", false) {
            prefs.edit().putString("notes_view", if (isGrid()) "list" else "grid").apply()
            renderChips(); renderList()
        })
        holder.addView(row1)

        val labels = notes.filter { it.optLong("trashedAt", 0) == 0L }
            .flatMap { it.strList("labels") }.distinct().sorted()
        if (labels.isNotEmpty() && filter != "trash") {
            val row2 = flowRow()
            row2.addView(chip("All labels", labelFilter == null) {
                labelFilter = null; renderChips(); renderList()
            })
            labels.forEach { l ->
                row2.addView(chip(l, labelFilter == l) {
                    labelFilter = if (labelFilter == l) null else l
                    renderChips(); renderList()
                })
            }
            holder.addView(row2)
        }
    }

    private fun isGrid(): Boolean = prefs.getString("notes_view", "list") == "grid"

    private fun sortLabel(): String = "Sort: " + when (prefs.getString("notes_sort", "updated")) {
        "created" -> "Created"
        "title" -> "Title"
        else -> "Updated"
    }

    private fun sortDialog() {
        val options = listOf("updated" to "Recently updated",
            "created" to "Recently created", "title" to "Title A-Z")
        AlertDialog.Builder(this)
            .setTitle("Sort notes")
            .setItems(options.map { it.second }.toTypedArray()) { _, which ->
                prefs.edit().putString("notes_sort", options[which].first).apply()
                renderChips(); renderList()
            }
            .show()
    }

    private fun matchesQuery(n: JSONObject): Boolean {
        if (query.isBlank()) return true
        val q = query.trim().lowercase()
        if (n.optString("title").lowercase().contains(q)) return true
        if (n.optString("text").lowercase().contains(q)) return true
        if (n.strList("labels").any { it.lowercase().contains(q) }) return true
        val items = n.optJSONArray("items") ?: JSONArray()
        for (i in 0 until items.length()) {
            if (items.optJSONObject(i)?.optString("text")?.lowercase()?.contains(q) == true)
                return true
        }
        return false
    }

    private fun visibleNotes(): List<JSONObject> {
        val all = purgeTrash(readNotes())
        val filtered = all.filter { n ->
            val trashed = n.optLong("trashedAt", 0) > 0
            when (filter) {
                "trash" -> trashed
                "archived" -> !trashed && n.optBoolean("archived")
                else -> !trashed && !n.optBoolean("archived")
            } && (labelFilter == null || labelFilter in n.strList("labels")) && matchesQuery(n)
        }
        val comparator = when (prefs.getString("notes_sort", "updated")) {
            "created" -> compareByDescending<JSONObject> { it.optLong("createdAt") }
            "title" -> compareBy<JSONObject> { it.optString("title").lowercase() }
            else -> compareByDescending<JSONObject> { it.optLong("at") }
        }
        // Pinned first (except in Trash), then the chosen sort.
        return if (filter == "trash") filtered.sortedWith(comparator)
        else filtered.sortedWith(
            compareByDescending<JSONObject> { it.optBoolean("pinned") }.then(comparator))
    }

    private fun renderList() {
        val holder = listContainer ?: return
        holder.removeAllViews()

        if (!secure) {
            val draft = savedDraft()
            if (draft != null) {
                val c = tonalCard()
                c.addView(label("Unsaved draft", 15f, bold = true,
                    color = Theme.onPrimaryContainer(this)))
                c.addView(label(draft.optString("title").ifEmpty { "Untitled note" },
                    14f, color = Theme.onPrimaryContainer(this)))
                c.addView(actionRow(
                    smallBtn("Continue") { openEditor(draft, isDraft = true) },
                    smallBtn("Discard", Theme.danger) {
                        clearDraft(); renderList()
                    }
                ))
                holder.addView(c)
            }
        }

        if (lastDeletedId != 0L) {
            val c = tonalCard()
            c.addView(label("Note moved to Trash", 15f, bold = true,
                color = Theme.onPrimaryContainer(this)))
            c.addView(actionRow(
                smallBtn("Undo") {
                    val notes = readNotes()
                    notes.firstOrNull { it.optLong("id") == lastDeletedId }
                        ?.put("trashedAt", 0L)
                    writeNotes(notes)
                    lastDeletedId = 0
                    renderChips(); renderList()
                },
                smallBtn("Dismiss") { lastDeletedId = 0; renderList() }
            ))
            holder.addView(c)
        }

        if (filter == "trash") {
            val days = trashRetentionDays()
            holder.addView(label(
                if (days > 0) "Notes in Trash are deleted after $days days."
                else "Notes in Trash are kept until you delete them.",
                13f, color = Theme.sub(this)))
            val trash = visibleNotes()
            if (trash.isNotEmpty()) {
                holder.addView(smallBtn("Empty Trash", Theme.danger) {
                    confirmDialog("Empty Trash?",
                        "All ${trash.size} notes in Trash will be deleted forever.") {
                        writeNotes(readNotes().filter { it.optLong("trashedAt", 0) == 0L })
                        renderChips(); renderList()
                    }
                })
            }
        }

        val notes = visibleNotes()
        holder.addView(sectionTitle(when (filter) {
            "trash" -> "Trash (${notes.size})"
            "archived" -> "Archived (${notes.size})"
            else -> if (secure) "Your secure notes (${notes.size})" else "Your notes (${notes.size})"
        }))
        if (notes.isEmpty()) {
            holder.addView(emptyState(
                if (secure) "secure" else "notes",
                when {
                    query.isNotBlank() -> "No matches"
                    filter == "trash" -> "Trash is empty"
                    filter == "archived" -> "Nothing archived"
                    else -> "No notes yet"
                }, ""))
            return
        }
        if (isGrid() && filter != "trash") {
            var i = 0
            while (i < notes.size) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(noteCard(notes[i], compact = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                        .apply { rightMargin = dp(6); bottomMargin = dp(12) }
                })
                if (i + 1 < notes.size) {
                    row.addView(noteCard(notes[i + 1], compact = true).apply {
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                            .apply { leftMargin = dp(6); bottomMargin = dp(12) }
                    })
                } else {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                }
                holder.addView(row)
                i += 2
            }
        } else {
            notes.forEach { holder.addView(noteCard(it, compact = false)) }
        }
    }

    private fun noteCard(n: JSONObject, compact: Boolean): LinearLayout {
        val c = card()
        val colorIdx = n.optInt("color", 0).coerceIn(0, noteColors().size - 1)
        c.background = rounded(noteColors()[colorIdx].second, dp(16).toFloat(),
            Theme.outline(this), dp(1))
        if (n.optBoolean("pinned") && filter != "trash") {
            c.addView(label("Pinned", 12f, bold = true, color = Theme.secondary(this)))
        }
        c.addView(label(n.optString("title").ifEmpty { "Untitled note" }, 16f, bold = true))
        if (n.optBoolean("checklist")) {
            val items = n.optJSONArray("items") ?: JSONArray()
            val shown = minOf(items.length(), if (compact) 4 else 6)
            for (i in 0 until shown) {
                val item = items.optJSONObject(i) ?: continue
                c.addView(label(
                    (if (item.optBoolean("done")) "☑ " else "☐ ") + item.optString("text"),
                    14f,
                    color = if (item.optBoolean("done")) Theme.sub(this) else Theme.text(this)))
            }
            if (items.length() > shown)
                c.addView(label("+ ${items.length() - shown} more", 13f, color = Theme.sub(this)))
        } else if (n.optString("text").isNotEmpty()) {
            c.addView(label(n.optString("text"), 15f).apply {
                maxLines = if (compact) 5 else 8
            })
        }
        val labels = n.strList("labels")
        if (labels.isNotEmpty()) {
            c.addView(label(labels.joinToString("  ·  "), 13f, color = Theme.secondary(this)))
        }
        val words = wordCount(n.optString("text"))
        c.addView(label(
            fmtDate(n.optLong("at")) + if (words > 0) " · $words words" else "",
            12f, color = Theme.sub(this)))

        if (filter == "trash") {
            c.addView(actionRow(
                smallBtn("Restore") {
                    val notes = readNotes()
                    notes.firstOrNull { it.optLong("id") == n.optLong("id") }
                        ?.put("trashedAt", 0L)
                    writeNotes(notes); renderChips(); renderList()
                },
                smallBtn("Delete forever", Theme.danger) {
                    confirmDialog("Delete forever?",
                        "This note will be permanently deleted.") {
                        writeNotes(readNotes().filter { it.optLong("id") != n.optLong("id") })
                        renderChips(); renderList()
                    }
                }
            ))
        } else if (compact) {
            c.addView(actionRow(
                smallBtn("Open") { openEditor(n) },
                smallBtn("More") { noteMoreDialog(n) }
            ))
        } else {
            c.addView(actionRow(
                smallBtn("Open") { openEditor(n) },
                smallBtn(if (n.optBoolean("pinned")) "Unpin" else "Pin") {
                    toggleField(n.optLong("id"), "pinned")
                },
                smallBtn(if (n.optBoolean("archived")) "Unarchive" else "Archive") {
                    toggleField(n.optLong("id"), "archived")
                },
                smallBtn("More") { noteMoreDialog(n) }
            ))
        }
        c.setOnClickListener { if (filter != "trash") openEditor(n) }
        return c
    }

    private fun toggleField(id: Long, field: String) {
        val notes = readNotes()
        notes.firstOrNull { it.optLong("id") == id }?.let {
            it.put(field, !it.optBoolean(field))
        }
        writeNotes(notes)
        renderChips(); renderList()
    }

    private fun noteMoreDialog(n: JSONObject) {
        val options = mutableListOf<String>()
        options.add(if (n.optBoolean("pinned")) "Unpin" else "Pin")
        options.add(if (n.optBoolean("archived")) "Unarchive" else "Archive")
        options.add("Colour")
        options.add("Duplicate")
        if (!secure) options.add("Share as text")
        if (secure && (n.optJSONArray("versions")?.length() ?: 0) > 0)
            options.add("Version history")
        options.add("Move to Trash")
        AlertDialog.Builder(this)
            .setTitle(n.optString("title").ifEmpty { "Untitled note" })
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Pin", "Unpin" -> toggleField(n.optLong("id"), "pinned")
                    "Archive", "Unarchive" -> toggleField(n.optLong("id"), "archived")
                    "Colour" -> colourDialog(n)
                    "Duplicate" -> duplicateNote(n)
                    "Share as text" -> shareNote(n)
                    "Version history" -> versionHistoryDialog(n)
                    "Move to Trash" -> moveToTrash(n.optLong("id"))
                }
            }
            .show()
    }

    private fun moveToTrash(id: Long) {
        val notes = readNotes()
        notes.firstOrNull { it.optLong("id") == id }
            ?.put("trashedAt", System.currentTimeMillis())
        writeNotes(notes)
        lastDeletedId = id
        renderChips(); renderList()
        handler.postDelayed({
            if (lastDeletedId == id && draftNote == null) {
                lastDeletedId = 0; renderList()
            }
        }, 8000)
    }

    private fun duplicateNote(n: JSONObject) {
        val copy = JSONObject(n.toString())
        copy.put("id", System.currentTimeMillis())
        copy.put("title", n.optString("title").ifEmpty { "Untitled note" } + " copy")
        copy.put("pinned", false)
        copy.put("trashedAt", 0L)
        copy.put("at", System.currentTimeMillis())
        copy.put("createdAt", System.currentTimeMillis())
        copy.remove("versions")
        val notes = readNotes()
        notes.add(0, copy)
        writeNotes(notes)
        toast("Note duplicated")
        renderChips(); renderList()
    }

    private fun shareNote(n: JSONObject) {
        val text = buildString {
            append(n.optString("title"))
            if (n.optString("text").isNotEmpty()) append("\n\n").append(n.optString("text"))
        }
        externalFlow = true
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, n.optString("title"))
            putExtra(Intent.EXTRA_TEXT, text)
        }, "Share note"))
        handler.postDelayed({ externalFlow = false }, 1000)
    }

    private fun colourDialog(n: JSONObject) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        val dialog = AlertDialog.Builder(this).setTitle("Note colour").setView(dialogScroll(layout)).create()
        noteColors().forEachIndexed { idx, (name, color) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
                isClickable = true
            }
            row.addView(View(this).apply {
                background = rounded(color, dp(14).toFloat(),
                    if (n.optInt("color", 0) == idx) Theme.primary(this@NotesBase)
                    else Theme.outline(this@NotesBase), dp(2))
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                    .apply { rightMargin = dp(14) }
            })
            row.addView(label(name, 16f))
            row.setOnClickListener {
                val notes = readNotes()
                notes.firstOrNull { it.optLong("id") == n.optLong("id") }?.put("color", idx)
                writeNotes(notes)
                dialog.dismiss()
                if (draftNote != null) {
                    draftNote?.put("color", idx)
                    openEditor(draftNote, keepDraft = true)
                } else {
                    renderList()
                }
            }
            layout.addView(row)
        }
        dialog.show()
    }

    private fun confirmDialog(title: String, message: String, onYes: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title).setMessage(message)
            .setPositiveButton("Yes") { _, _ -> onYes() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ----------------------------------------------------------- templates ----

    private fun templateDialog() {
        val templates = listOf(
            "Blank note" to ("" to ""),
            "Meeting" to ("Meeting notes" to
                "Date: \nAttendees: \n\nAgenda:\n- \n\nDecisions:\n- \n\nAction items:\n- "),
            "Idea" to ("Idea" to "Idea:\n\nWhy it matters:\n\nFirst step:\n"),
            "Daily log" to ("Daily log" to
                "Today I did:\n- \n\nLearned:\n- \n\nTomorrow:\n- ")
        )
        AlertDialog.Builder(this)
            .setTitle("New note from template")
            .setItems(templates.map { it.first }.toTypedArray()) { _, which ->
                val (title, text) = templates[which].second
                val note = newNote().apply {
                    put("title", title); put("text", text)
                }
                openEditor(note, isNew = true)
            }
            .show()
    }

    private fun newNote(): JSONObject = withDefaults(JSONObject().apply {
        put("id", System.currentTimeMillis())
        put("title", ""); put("text", "")
        put("at", System.currentTimeMillis())
        put("createdAt", System.currentTimeMillis())
    })

    // -------------------------------------------------------------- editor ----

    private fun savedDraft(): JSONObject? {
        if (secure) return null
        val raw = prefs.getString("notes_draft", null) ?: return null
        return try {
            val o = JSONObject(raw)
            if (o.optString("title").isBlank() && o.optString("text").isBlank() &&
                (o.optJSONArray("items")?.length() ?: 0) == 0) null
            else withDefaults(o)
        } catch (e: Exception) { null }
    }

    private fun clearDraft() {
        prefs.edit().remove("notes_draft").apply()
    }

    /**
     * Open the editor. [existing] null = new note. [isDraft] resumes the
     * autosaved plain-note draft; [keepDraft] re-renders the current draft
     * (colour change) without resetting the open snapshot.
     */
    private fun openEditor(existing: JSONObject?, isNew: Boolean = false,
                           isDraft: Boolean = false, keepDraft: Boolean = false,
                           prefillTitle: String? = null) {
        val note = when {
            keepDraft && draftNote != null -> draftNote!!
            existing != null -> JSONObject(existing.toString())
            else -> newNote()
        }
        if (prefillTitle != null && note.optString("title").isEmpty()) {
            note.put("title", prefillTitle)
        }
        draftNote = note
        editorIsNew = isNew || existing == null || isDraft &&
            readNotes().none { it.optLong("id") == note.optLong("id") }
        if (!keepDraft) {
            openSnapshot = snapshotOf(note)
            openNoteCopy = JSONObject(note.toString())
        }
        renderEditor()
    }

    private fun snapshotOf(n: JSONObject): String =
        n.optString("title") + "\u0000" + n.optString("text") + "\u0000" +
            n.optBoolean("checklist") + "\u0000" + (n.optJSONArray("items")?.toString() ?: "")

    private fun renderEditor() {
        val note = draftNote ?: return
        body.removeAllViews()
        body.addView(smallBtn("Back to notes") { leaveEditor() })
        body.addView(sectionTitle(
            if (editorIsNew) "New note" else "Edit note").apply {
            setPadding(0, dp(8), 0, dp(8))
        })

        val colorIdx = note.optInt("color", 0).coerceIn(0, noteColors().size - 1)
        val editorCard = card().apply {
            background = rounded(noteColors()[colorIdx].second, dp(16).toFloat(),
                Theme.outline(this@NotesBase), dp(1))
        }

        titleIn = input("Title").apply {
            setText(note.optString("title"))
            addTextChangedListener(simpleWatcher {
                draftNote?.put("title", it)
                onEditorChanged()
            })
        }
        editorCard.addView(titleIn)

        if (note.optBoolean("checklist")) {
            itemsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            editorCard.addView(itemsContainer)
            renderChecklistItems()
            val addRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val addIn = input("Add item").apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { rightMargin = dp(8); topMargin = dp(6); bottomMargin = dp(6) }
            }
            addRow.addView(addIn)
            addRow.addView(smallBtn("Add") {
                val text = addIn.text.toString().trim()
                if (text.isEmpty()) return@smallBtn
                val items = draftNote?.optJSONArray("items") ?: JSONArray()
                items.put(JSONObject().apply { put("text", text); put("done", false) })
                draftNote?.put("items", items)
                addIn.setText("")
                renderChecklistItems()
                onEditorChanged()
            })
            editorCard.addView(addRow)
        } else {
            textIn = input("Write your note...", multi = true).apply {
                minLines = 8
                setText(note.optString("text"))
                addTextChangedListener(simpleWatcher {
                    draftNote?.put("text", it)
                    onEditorChanged()
                })
            }
            editorCard.addView(textIn)
        }

        metaLabel = label("", 13f, color = Theme.sub(this))
        editorCard.addView(metaLabel)
        statusLabel = label("", 13f, color = Theme.sub(this))
        editorCard.addView(statusLabel)
        body.addView(editorCard)
        updateMeta()

        // Labels
        body.addView(sectionTitle("Labels (max 3)"))
        val labelRow = flowRow()
        note.strList("labels").forEach { l ->
            labelRow.addView(chip("$l  ✕", true) {
                val labels = draftNote?.strList("labels") ?: mutableListOf()
                labels.remove(l)
                draftNote?.putStrList("labels", labels)
                onEditorChanged()
                renderEditor()
            })
        }
        if (note.strList("labels").size < 3) {
            labelRow.addView(chip("+ Add label", false) { addLabelDialog() })
        }
        body.addView(labelRow)

        // Colour swatches
        body.addView(sectionTitle("Colour"))
        val swatches = flowRow()
        noteColors().forEachIndexed { idx, (_, color) ->
            swatches.addView(View(this).apply {
                background = rounded(color, dp(18).toFloat(),
                    if (colorIdx == idx) Theme.primary(this@NotesBase)
                    else Theme.outline(this@NotesBase), dp(2))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                    .apply { rightMargin = dp(8); bottomMargin = dp(8) }
                contentDescription = "Colour ${idx + 1}"
                isClickable = true
                setOnClickListener {
                    draftNote?.put("color", idx)
                    onEditorChanged()
                    renderEditor()
                }
            })
        }
        body.addView(swatches)

        // Toggles
        val toggles = flowRow().apply { setPadding(0, dp(16), 0, 0) }
        toggles.addView(chip("Pinned", note.optBoolean("pinned")) {
            draftNote?.put("pinned", !note.optBoolean("pinned"))
            onEditorChanged(); renderEditor()
        })
        toggles.addView(chip("Archived", note.optBoolean("archived")) {
            draftNote?.put("archived", !note.optBoolean("archived"))
            onEditorChanged(); renderEditor()
        })
        toggles.addView(chip("Checklist", note.optBoolean("checklist")) {
            toggleChecklistMode()
        })
        body.addView(toggles)

        if (!secure) {
            val voiceRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val langHolder = LinearLayout(this)
            fun renderLang() {
                langHolder.removeAllViews()
                langHolder.addView(chip(voiceLangLabel(), true) {
                    cycleVoiceLang(); renderLang()
                })
            }
            renderLang()
            voiceRow.addView(langHolder)
            voiceRow.addView(smallBtn("Voice", Theme.accent2) { startVoice(inEditor = true) })
            body.addView(voiceRow)
            voiceStatus = label("", 14f, color = Theme.sub(this))
                .apply { visibility = View.GONE }
            body.addView(voiceStatus)
        }

        body.addView(btn("Save note") { saveEditor() })
        val extra = mutableListOf<View>()
        if (!secure) extra.add(smallBtn("Share") {
            syncDraftFromViews(); shareNote(draftNote ?: note)
        })
        if (secure && (note.optJSONArray("versions")?.length() ?: 0) > 0) {
            extra.add(smallBtn("History") { versionHistoryDialog(note) })
        }
        if (!editorIsNew) extra.add(smallBtn("Move to Trash", Theme.danger) {
            val id = note.optLong("id")
            draftNote = null
            if (!secure) clearDraft()
            showList()
            moveToTrash(id)
        })
        if (extra.isNotEmpty()) body.addView(actionRow(*extra.toTypedArray()))
    }

    private fun simpleWatcher(onChange: (String) -> Unit): TextWatcher =
        object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { onChange(s?.toString().orEmpty()) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        }

    private fun renderChecklistItems() {
        val holder = itemsContainer ?: return
        val note = draftNote ?: return
        holder.removeAllViews()
        val items = note.optJSONArray("items") ?: JSONArray()
        // Ticked items sink below unticked ones (stable within each group).
        val order = (0 until items.length()).sortedBy {
            if (items.optJSONObject(it)?.optBoolean("done") == true) 1 else 0
        }
        order.forEach { index ->
            val item = items.optJSONObject(index) ?: return@forEach
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val check = CheckBox(this).apply {
                isChecked = item.optBoolean("done")
                buttonTintList = android.content.res.ColorStateList.valueOf(
                    Theme.primary(this@NotesBase))
                setOnCheckedChangeListener { _, checked ->
                    item.put("done", checked)
                    renderChecklistItems()
                    onEditorChanged()
                }
            }
            row.addView(check)
            val edit = input("Item").apply {
                setText(item.optString("text"))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { rightMargin = dp(8); topMargin = dp(6); bottomMargin = dp(6) }
                addTextChangedListener(simpleWatcher {
                    item.put("text", it)
                    onEditorChanged()
                })
            }
            row.addView(edit)
            row.addView(smallBtn("✕", Theme.danger) {
                val kept = JSONArray()
                for (i in 0 until items.length()) {
                    if (i != index) kept.put(items.optJSONObject(i))
                }
                draftNote?.put("items", kept)
                renderChecklistItems()
                onEditorChanged()
            })
            holder.addView(row)
        }
    }

    private fun toggleChecklistMode() {
        val note = draftNote ?: return
        syncDraftFromViews()
        if (note.optBoolean("checklist")) {
            val items = note.optJSONArray("items") ?: JSONArray()
            val lines = (0 until items.length()).map {
                items.optJSONObject(it)?.optString("text").orEmpty()
            }.filter { it.isNotBlank() }
            note.put("text", lines.joinToString("\n"))
            note.put("checklist", false)
        } else {
            val items = JSONArray()
            note.optString("text").lines().map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { line ->
                    items.put(JSONObject().apply {
                        put("text", line.removePrefix("☐ ").removePrefix("☑ ")
                            .removePrefix("- "))
                        put("done", line.startsWith("☑"))
                    })
                }
            note.put("items", items)
            note.put("checklist", true)
        }
        onEditorChanged()
        renderEditor()
    }

    private fun addLabelDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val labelIn = input("Label name")
        layout.addView(labelIn)
        val existing = readNotes().flatMap { it.strList("labels") }.distinct().sorted()
            .filter { it !in (draftNote?.strList("labels") ?: emptyList()) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Add label")
            .setView(layout)
            .setPositiveButton("Add") { _, _ ->
                addLabel(labelIn.text.toString().trim())
            }
            .setNegativeButton("Cancel", null)
            .create()
        if (existing.isNotEmpty()) {
            val flow = flowRow()
            existing.forEach { l ->
                flow.addView(chip(l, false) {
                    dialog.dismiss()
                    addLabel(l)
                })
            }
            layout.addView(flow)
        }
        dialog.show()
    }

    private fun addLabel(label: String) {
        if (label.isEmpty()) return
        val labels = draftNote?.strList("labels") ?: mutableListOf()
        if (label in labels) { toast("Label already added"); return }
        if (labels.size >= 3) { toast("Maximum 3 labels per note"); return }
        labels.add(label)
        draftNote?.putStrList("labels", labels)
        onEditorChanged()
        renderEditor()
    }

    private fun syncDraftFromViews() {
        val note = draftNote ?: return
        titleIn?.let { note.put("title", it.text.toString()) }
        if (!note.optBoolean("checklist")) {
            textIn?.let { note.put("text", it.text.toString()) }
        } else {
            val items = note.optJSONArray("items") ?: JSONArray()
            val lines = (0 until items.length()).map {
                items.optJSONObject(it)?.optString("text").orEmpty()
            }
            note.put("text", lines.joinToString("\n"))
        }
    }

    private fun updateMeta() {
        val note = draftNote ?: return
        val text = if (note.optBoolean("checklist")) {
            val items = note.optJSONArray("items") ?: JSONArray()
            (0 until items.length()).joinToString(" ") {
                items.optJSONObject(it)?.optString("text").orEmpty()
            }
        } else note.optString("text")
        val words = wordCount(note.optString("title") + " " + text)
        metaLabel?.text = "$words words · ${text.length} characters" +
            if (!editorIsNew) " · Edited ${fmtDate(note.optLong("at"))}" else ""
    }

    private var autosaveRunnable: Runnable? = null

    private fun onEditorChanged() {
        updateMeta()
        autosaveRunnable?.let { handler.removeCallbacks(it) }
        val runnable = Runnable { autosave() }
        autosaveRunnable = runnable
        handler.postDelayed(runnable, 700)
    }

    private fun autosave() {
        val note = draftNote ?: return
        syncDraftFromViews()
        if (secure) {
            // Secure autosave goes straight into the encrypted store; a plain
            // draft file would leak the content.
            if (note.optString("title").isBlank() && note.optString("text").isBlank() &&
                (note.optJSONArray("items")?.length() ?: 0) == 0) return
            note.put("at", System.currentTimeMillis())
            upsert(JSONObject(note.toString()))
            editorIsNew = false
            statusLabel?.text = "Saved (encrypted)"
        } else {
            prefs.edit().putString("notes_draft", note.toString()).apply()
            statusLabel?.text = "Draft saved"
        }
    }

    private fun saveEditor() {
        val note = draftNote ?: return
        syncDraftFromViews()
        val title = note.optString("title").trim()
        val text = note.optString("text").trim()
        val itemCount = note.optJSONArray("items")?.length() ?: 0
        if (title.isEmpty() && text.isEmpty() && itemCount == 0) {
            toast("Write something first")
            return
        }
        note.put("title", title.ifEmpty { "Untitled note" })
        note.put("text", text)
        pushVersionIfChanged(note)
        note.put("at", System.currentTimeMillis())
        upsert(note)
        if (!secure) clearDraft()
        toast("Note saved")
        showList()
    }

    private fun leaveEditor() {
        val note = draftNote
        if (note != null) {
            syncDraftFromViews()
            if (secure) {
                // Content already autosaved encrypted; record a version when
                // this editing session changed the note.
                pushVersionIfChanged(note)
                if (snapshotOf(note) != openSnapshot &&
                    (note.optString("title").isNotBlank() ||
                        note.optString("text").isNotBlank())) {
                    note.put("at", System.currentTimeMillis())
                    upsert(note)
                }
            } else {
                val isEmpty = note.optString("title").isBlank() &&
                    note.optString("text").isBlank() &&
                    (note.optJSONArray("items")?.length() ?: 0) == 0
                val unchanged = snapshotOf(note) == openSnapshot && !editorIsNew
                if (isEmpty || unchanged) clearDraft()
                else prefs.edit().putString("notes_draft", note.toString()).apply()
            }
        }
        showList()
    }

    /**
     * Secure notes keep the content as it was when the editor opened as an
     * encrypted version (max 5). Autosave overwrites the stored note, so the
     * version must come from the open-time copy, not from storage.
     */
    private fun pushVersionIfChanged(note: JSONObject) {
        if (!secure) return
        val before = openNoteCopy ?: return
        if (snapshotOf(note) == openSnapshot) return
        if (before.optString("title").isBlank() &&
            before.optString("text").isBlank()) {
            openSnapshot = snapshotOf(note)
            openNoteCopy = JSONObject(note.toString())
            return
        }
        val versions = note.optJSONArray("versions") ?: JSONArray()
        val kept = JSONArray()
        kept.put(JSONObject().apply {
            put("at", before.optLong("at"))
            put("title", before.optString("title"))
            put("text", before.optString("text"))
            put("checklist", before.optBoolean("checklist"))
            put("items", before.optJSONArray("items") ?: JSONArray())
        })
        for (i in 0 until minOf(versions.length(), 4)) kept.put(versions.optJSONObject(i))
        note.put("versions", kept)
        openSnapshot = snapshotOf(note)
        openNoteCopy = JSONObject(note.toString())
    }

    private fun versionHistoryDialog(n: JSONObject) {
        val versions = n.optJSONArray("versions") ?: JSONArray()
        if (versions.length() == 0) { toast("No earlier versions"); return }
        val labels = (0 until versions.length()).map { i ->
            val v = versions.optJSONObject(i)
            fmtDate(v?.optLong("at") ?: 0) + " · " +
                (v?.optString("title")?.ifEmpty { "Untitled note" } ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("Version history")
            .setItems(labels.toTypedArray()) { _, which ->
                val v = versions.optJSONObject(which) ?: return@setItems
                confirmDialog("Restore this version?",
                    "The current content will be kept in history.") {
                    val notes = readNotes()
                    val target = notes.firstOrNull { it.optLong("id") == n.optLong("id") }
                        ?: return@confirmDialog
                    val kept = JSONArray()
                    kept.put(JSONObject().apply {
                        put("at", target.optLong("at"))
                        put("title", target.optString("title"))
                        put("text", target.optString("text"))
                        put("checklist", target.optBoolean("checklist"))
                        put("items", target.optJSONArray("items") ?: JSONArray())
                    })
                    val old = target.optJSONArray("versions") ?: JSONArray()
                    for (i in 0 until minOf(old.length(), 4)) kept.put(old.optJSONObject(i))
                    target.put("versions", kept)
                    target.put("title", v.optString("title"))
                    target.put("text", v.optString("text"))
                    target.put("checklist", v.optBoolean("checklist"))
                    target.put("items", v.optJSONArray("items") ?: JSONArray())
                    target.put("at", System.currentTimeMillis())
                    writeNotes(notes)
                    toast("Version restored")
                    if (draftNote != null) openEditor(target) else renderList()
                }
            }
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (draftNote != null) leaveEditor() else super.onBackPressed()
    }

    // --------------------------------------------------------------- voice ----

    private fun voiceLang(): String = prefs.getString("notes_voice_lang", "auto") ?: "auto"

    private fun voiceLangLabel(): String = "Voice: " + when (voiceLang()) {
        "en-IN" -> "English (India)"
        "hi-IN" -> "Hindi (India)"
        else -> "Auto"
    }

    private fun cycleVoiceLang() {
        val next = when (voiceLang()) {
            "auto" -> "en-IN"
            "en-IN" -> "hi-IN"
            else -> "auto"
        }
        prefs.edit().putString("notes_voice_lang", next).apply()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>,
                                            grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 5) {
            val inEditor = pendingVoiceInEditor
            pendingVoiceInEditor = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED &&
                inEditor != null) {
                startVoice(inEditor)
            } else if (inEditor != null) {
                toast("Microphone access is needed for voice notes")
            }
        }
    }

    private fun startVoice(inEditor: Boolean) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            pendingVoiceInEditor = inEditor
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 5)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Speech recognition is not available on this phone")
            return
        }
        if (listening) { recognizer?.stopListening(); return }
        val status = voiceStatus
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listening = true
                    status?.visibility = View.VISIBLE
                    status?.text = "Listening... speak now"
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (partial.isNotEmpty()) {
                        status?.visibility = View.VISIBLE
                        status?.text = partial
                    }
                }
                override fun onResults(results: Bundle?) {
                    listening = false
                    status?.visibility = View.GONE
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim().orEmpty()
                    if (text.isEmpty()) {
                        toast("I did not hear anything. Please try again.")
                        return
                    }
                    transcriptDialog(text, inEditor)
                }
                override fun onError(error: Int) {
                    listening = false
                    status?.visibility = View.VISIBLE
                    status?.text = "Could not hear you. Try again. " +
                        "Some phones need an internet connection for this."
                }
                override fun onEndOfSpeech() { listening = false }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            when (voiceLang()) {
                "en-IN", "hi-IN" -> putExtra(RecognizerIntent.EXTRA_LANGUAGE, voiceLang())
                else -> putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                    Locale.getDefault().toLanguageTag())
            }
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        })
    }

    /** Editable transcript: append to the current/latest note, or start a new one. */
    private fun transcriptDialog(transcript: String, inEditor: Boolean) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val edit = input("Transcript", multi = true).apply { setText(transcript) }
        layout.addView(edit)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Voice note")
            .setView(dialogScroll(layout))
            .setNegativeButton("Cancel", null)
            .create()
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (inEditor && draftNote != null) {
            buttons.addView(btn("Append to this note") {
                appendTranscript(edit.text.toString().trim())
                dialog.dismiss()
            })
        } else {
            val latest = readNotes()
                .filter { it.optLong("trashedAt", 0) == 0L && !it.optBoolean("archived") }
                .maxByOrNull { it.optLong("at") }
            if (latest != null) {
                buttons.addView(btn("Append to \"${latest.optString("title")
                    .ifEmpty { "Untitled note" }}\"") {
                    val text = edit.text.toString().trim()
                    if (text.isNotEmpty()) {
                        val notes = readNotes()
                        notes.firstOrNull { it.optLong("id") == latest.optLong("id") }
                            ?.let { target ->
                                val existing = target.optString("text").trim()
                                target.put("text",
                                    if (existing.isEmpty()) text else "$existing $text")
                                target.put("at", System.currentTimeMillis())
                            }
                        writeNotes(notes)
                        toast("Added to note")
                        renderList()
                    }
                    dialog.dismiss()
                })
            }
        }
        buttons.addView(btn("Create new note", Theme.accent2) {
            val text = edit.text.toString().trim()
            dialog.dismiss()
            if (text.isNotEmpty()) {
                val note = newNote().apply {
                    put("title", text.take(40))
                    put("text", text)
                }
                openEditor(note, isNew = true)
            }
        })
        layout.addView(buttons)
        dialog.show()
    }

    private fun appendTranscript(text: String) {
        if (text.isEmpty()) return
        val note = draftNote ?: return
        if (note.optBoolean("checklist")) {
            val items = note.optJSONArray("items") ?: JSONArray()
            items.put(JSONObject().apply { put("text", text); put("done", false) })
            note.put("items", items)
            renderChecklistItems()
        } else {
            val existing = textIn?.text?.toString()?.trim().orEmpty()
            val combined = if (existing.isEmpty()) text else "$existing $text"
            textIn?.setText(combined)
            textIn?.setSelection(combined.length)
            note.put("text", combined)
            if (note.optString("title").isBlank()) {
                note.put("title", text.take(40))
                titleIn?.setText(text.take(40))
            }
        }
        onEditorChanged()
    }

    // ------------------------------------------- secure export / import ----

    private var pendingExportPass: String? = null

    private fun exportDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        layout.addView(label(
            "The backup file is encrypted with this passphrase. " +
                "Without it, nobody can open the file — including you.",
            14f, color = Theme.sub(this)))
        val passIn = input("Backup passphrase", password = true)
        val confirmIn = input("Repeat passphrase", password = true)
        layout.addView(passIn); layout.addView(confirmIn)
        AlertDialog.Builder(this)
            .setTitle("Export secure notes")
            .setView(layout)
            .setPositiveButton("Choose file") { _, _ ->
                val pass = passIn.text.toString()
                if (pass.length < 8) {
                    toast("Use at least 8 characters"); return@setPositiveButton
                }
                if (pass != confirmIn.text.toString()) {
                    toast("Passphrases do not match"); return@setPositiveButton
                }
                pendingExportPass = pass
                externalFlow = true
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(Intent.EXTRA_TITLE, "kd-secure-notes-backup.json")
                }, 81)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun importPicker() {
        externalFlow = true
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }, 82)
    }

    private fun askImportPassphrase(fileText: String) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val passIn = input("Backup passphrase", password = true)
        layout.addView(passIn)
        AlertDialog.Builder(this)
            .setTitle("Import secure notes")
            .setView(layout)
            .setPositiveButton("Import") { _, _ ->
                importFromText(fileText, passIn.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** PBKDF2-HMAC-SHA256 (120k) + AES-256-GCM envelope; see file header. */
    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val keyBytes = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(keyBytes, "AES")
    }

    private fun buildExport(passphrase: String): String {
        val plain = JSONObject().apply {
            put("notes", JSONArray(readNotes().map { JSONObject(it.toString()) }))
        }.toString()
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val iterations = 120000
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt, iterations),
            GCMParameterSpec(128, iv))
        val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return JSONObject().apply {
            put("app", "KD Daily")
            put("kind", "secure-notes-export")
            put("v", 1)
            put("iter", iterations)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("data", Base64.encodeToString(data, Base64.NO_WRAP))
        }.toString(2)
    }

    private fun importFromText(fileText: String, passphrase: String) {
        try {
            val envelope = JSONObject(fileText)
            if (envelope.optString("kind") != "secure-notes-export") {
                toast("That is not a KD Daily secure-notes backup")
                return
            }
            val salt = Base64.decode(envelope.optString("salt"), Base64.NO_WRAP)
            val iv = Base64.decode(envelope.optString("iv"), Base64.NO_WRAP)
            val data = Base64.decode(envelope.optString("data"), Base64.NO_WRAP)
            val iterations = envelope.optInt("iter", 120000)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt, iterations),
                GCMParameterSpec(128, iv))
            val plain = JSONObject(String(cipher.doFinal(data), Charsets.UTF_8))
            val imported = plain.optJSONArray("notes") ?: JSONArray()
            val notes = readNotes()
            var baseId = System.currentTimeMillis()
            var count = 0
            for (i in 0 until imported.length()) {
                val n = imported.optJSONObject(i) ?: continue
                // Fresh ids so an import can never overwrite an existing note.
                n.put("id", baseId++)
                notes.add(0, withDefaults(n))
                count++
            }
            writeNotes(notes)
            toast("Imported $count secure notes")
            renderChips(); renderList()
        } catch (e: Exception) {
            toast("Wrong passphrase or damaged backup file")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        recognizer?.destroy()
        handler.removeCallbacksAndMessages(null)
    }
}

class NotesActivity : NotesBase(false)
class SecureNotesActivity : NotesBase(true)
