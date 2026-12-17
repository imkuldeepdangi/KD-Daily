package com.kuldeep.kddaily

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import org.json.JSONObject

/** Shared notes UI. Secure mode stores each note encrypted and needs device unlock first. */
abstract class NotesBase(private val secure: Boolean) : Activity() {
    private lateinit var body: LinearLayout
    private val key get() = if (secure) "secure_notes" else "notes"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen(
            if (secure) "Secure Notes" else "Notes",
            if (secure) "Encrypted, behind your fingerprint or PIN"
            else "Saved only on this phone"
        )
        if (secure) unlockThenShow() else show()
    }

    private fun unlockThenShow() {
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isDeviceSecure) {
            body.addView(emptyState("secure", "Screen lock required",
                "Set a PIN, pattern or fingerprint lock on your phone first. " +
                    "Secure Notes stays off until then, so your notes stay protected."))
            return
        }
        val intent = km.createConfirmDeviceCredentialIntent("Secure Notes", "Unlock to view your notes")
        @Suppress("DEPRECATION") startActivityForResult(intent, 77)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 77) {
            if (resultCode == RESULT_OK) show() else { toast("Unlock cancelled"); finish() }
        }
    }

    private fun readNotes(): MutableList<JSONObject> {
        val raw = Store.list(this, key)
        if (!secure) return raw
        return raw.mapNotNull { o ->
            try {
                JSONObject().apply {
                    put("id", o.optLong("id"))
                    put("title", Crypto.decrypt(o.optString("title")))
                    put("text", Crypto.decrypt(o.optString("text")))
                    put("at", o.optLong("at"))
                }
            } catch (e: Exception) { null }
        }.toMutableList()
    }

    private fun writeNotes(notes: List<JSONObject>) {
        if (!secure) { Store.saveList(this, key, notes); return }
        Store.saveList(this, key, notes.map { o ->
            JSONObject().apply {
                put("id", o.optLong("id"))
                put("title", Crypto.encrypt(o.optString("title")))
                put("text", Crypto.encrypt(o.optString("text")))
                put("at", o.optLong("at"))
            }
        })
    }

    private fun show() {
        body.removeAllViews()
        body.addView(sectionTitle("New note").apply { setPadding(0, 0, 0, dp(8)) })
        val titleIn = input("Title")
        val textIn = input("Write your note...", multi = true)
        body.addView(titleIn); body.addView(textIn)
        body.addView(btn("Save note") {
            val t = titleIn.text.toString().trim()
            val x = textIn.text.toString().trim()
            if (t.isEmpty() && x.isEmpty()) { toast("Write something first"); return@btn }
            val notes = readNotes()
            notes.add(0, JSONObject().apply {
                put("id", System.currentTimeMillis())
                put("title", if (t.isEmpty()) "Untitled note" else t)
                put("text", x)
                put("at", System.currentTimeMillis())
            })
            writeNotes(notes); toast("Note saved"); show()
        })
        val notes = readNotes()
        body.addView(sectionTitle(if (secure) "Your secure notes (${notes.size})"
            else "Your notes (${notes.size})"))
        if (notes.isEmpty()) body.addView(emptyState(
            if (secure) "secure" else "notes", "No notes yet",
            "Notes you save will appear here."))
        notes.forEach { n ->
            val c = card()
            c.addView(label(n.optString("title"), 16f, bold = true))
            if (n.optString("text").isNotEmpty()) c.addView(label(n.optString("text")))
            c.addView(label(fmtDate(n.optLong("at")), 12f, color = Theme.sub(this)))
            c.addView(row(
                smallBtn("Edit") { editDialog(n) },
                smallBtn("Delete", Theme.danger) {
                    writeNotes(readNotes().filter { it.optLong("id") != n.optLong("id") })
                    toast("Note deleted"); show()
                }
            ))
            body.addView(c)
        }
    }

    private fun editDialog(n: JSONObject) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0)
        }
        val titleIn = input("Title").apply { setText(n.optString("title")) }
        val textIn = input("Note", multi = true).apply { setText(n.optString("text")) }
        layout.addView(titleIn); layout.addView(textIn)
        AlertDialog.Builder(this)
            .setTitle("Edit note")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val notes = readNotes()
                notes.firstOrNull { it.optLong("id") == n.optLong("id") }?.apply {
                    put("title", titleIn.text.toString().trim().ifEmpty { "Untitled note" })
                    put("text", textIn.text.toString().trim())
                    put("at", System.currentTimeMillis())
                }
                writeNotes(notes); show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

class NotesActivity : NotesBase(false)
class SecureNotesActivity : NotesBase(true)
