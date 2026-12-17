package com.kuldeep.kddaily

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.Settings
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveInfo
import android.service.autofill.SaveRequest
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.widget.LinearLayout
import android.widget.RemoteViews
import org.json.JSONObject

/**
 * Password vault. Usernames/passwords are stored AES-256-GCM encrypted with a
 * key in the Android KeyStore. Plaintext never leaves the device and is
 * never logged. (The app's only network use is the GitHub update check.)
 */
object VaultStore {
    data class Entry(val id: Long, val app: String, val label: String, val username: String, val password: String)

    fun entries(ctx: Context): List<Entry> = Store.list(ctx, "vault").mapNotNull { o ->
        try {
            Entry(
                o.optLong("id"), o.optString("app"), o.optString("label"),
                Crypto.decrypt(o.optString("u")), Crypto.decrypt(o.optString("p"))
            )
        } catch (e: Exception) { null }
    }

    fun save(ctx: Context, app: String, label: String, username: String, password: String) {
        val all = Store.list(ctx, "vault")
        val existing = all.firstOrNull {
            it.optString("app") == app &&
                try { Crypto.decrypt(it.optString("u")) == username } catch (e: Exception) { false }
        }
        if (existing != null) {
            existing.put("p", Crypto.encrypt(password))
            existing.put("label", label)
        } else {
            all.add(JSONObject().apply {
                put("id", System.currentTimeMillis())
                put("app", app); put("label", label)
                put("u", Crypto.encrypt(username)); put("p", Crypto.encrypt(password))
            })
        }
        Store.saveList(ctx, "vault", all)
    }

    fun delete(ctx: Context, id: Long) {
        Store.saveList(ctx, "vault", Store.list(ctx, "vault").filter { it.optLong("id") != id })
    }
}

class VaultActivity : Activity() {
    private lateinit var body: LinearLayout
    private var unlocked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = screen("Password Wallet", "Auto-save and auto-fill, locked with fingerprint or PIN")
        unlock()
    }

    private fun unlock() {
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isDeviceSecure) {
            body.removeAllViews()
            body.addView(emptyState("vault", "Screen lock required",
                "Set a PIN, pattern or fingerprint lock on your phone first. " +
                    "Without a lock your passwords would not be safe, so the Wallet stays off."))
            return
        }
        @Suppress("DEPRECATION")
        startActivityForResult(
            km.createConfirmDeviceCredentialIntent("Password Wallet", "Unlock to view your passwords"), 88
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 88) {
            if (resultCode == RESULT_OK) { unlocked = true; show() }
            else { toast("Unlock cancelled"); finish() }
        }
    }

    private fun show() {
        if (!unlocked) return
        body.removeAllViews()
        val am = getSystemService(AutofillManager::class.java)
        val enabled = am != null && am.hasEnabledAutofillServices()
        val status = card()
        status.addView(label(
            if (enabled) "Auto-fill is ON. On any app or website login, your saved password can be filled in for you, and new logins will offer to save."
            else "Auto-fill is not ON yet. Tap the button below and choose 'KD Daily Password Wallet' in Settings. It is a one-time setup.",
            14f
        ))
        body.addView(status)
        if (!enabled) {
            body.addView(btn("Turn on auto-fill (opens Settings)") {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE).apply {
                        data = android.net.Uri.parse("package:$packageName")
                    })
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            })
        }

        body.addView(sectionTitle("Add a password"))
        val appIn = input("App or website name, e.g. Gmail, instagram.com")
        val userIn = input("Username / Email / Mobile")
        val passIn = input("Password", password = true)
        body.addView(appIn); body.addView(userIn); body.addView(passIn)
        body.addView(btn("Save password") {
            val app = appIn.text.toString().trim()
            val user = userIn.text.toString().trim()
            val pass = passIn.text.toString()
            if (app.isEmpty() || pass.isEmpty()) { toast("Enter the app name and password"); return@btn }
            VaultStore.save(this, app.lowercase(), app, user, pass)
            toast("Saved, encrypted"); show()
        })

        val entries = VaultStore.entries(this)
        body.addView(sectionTitle("Saved passwords (${entries.size})"))
        if (entries.isEmpty()) {
            body.addView(emptyState("vault", "No passwords saved yet",
                "Add one above, or sign in to an app and you will be asked to save it (with auto-fill ON)."))
        }
        entries.forEach { e ->
            val c = card()
            c.addView(label(e.label, 16f, bold = true))
            c.addView(label("Username: ${e.username.ifEmpty { "—" }}", 14f, color = Theme.sub(this)))
            c.addView(label("Password: \u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022", 14f, color = Theme.sub(this)))
            c.addView(actionRow(
                smallBtn("Show") {
                    AlertDialog.Builder(this)
                        .setTitle(e.label)
                        .setMessage("Username: ${e.username}\nPassword: ${e.password}")
                        .setPositiveButton("Close", null)
                        .show()
                },
                smallBtn("Copy", Theme.accent2) {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm.setPrimaryClip(ClipData.newPlainText("password", e.password))
                    toast("Password copied. Paste it and clear your clipboard after.")
                },
                smallBtn("Delete", Theme.danger) {
                    VaultStore.delete(this, e.id); show()
                }
            ))
            body.addView(c)
        }
    }
}

/** Launched when the user picks a saved login in another app; unlocks, then fills. */
class VaultAuthActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isDeviceSecure) { finish(); return }
        @Suppress("DEPRECATION")
        startActivityForResult(
            km.createConfirmDeviceCredentialIntent("Password Wallet", "Unlock to fill in this login"), 99
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 99) return
        if (resultCode != RESULT_OK) { setResult(RESULT_CANCELED); finish(); return }
        val entryId = intent.getLongExtra("entryId", -1)
        @Suppress("DEPRECATION")
        val userId = intent.getParcelableExtra<AutofillId>("userId")
        @Suppress("DEPRECATION")
        val passId = intent.getParcelableExtra<AutofillId>("passId")
        val entry = VaultStore.entries(this).firstOrNull { it.id == entryId }
        if (entry == null || passId == null) { setResult(RESULT_CANCELED); finish(); return }
        val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, "${entry.label} \u2014 ${entry.username}")
        }
        val builder = Dataset.Builder(presentation)
        if (userId != null) builder.setValue(userId, AutofillValue.forText(entry.username))
        builder.setValue(passId, AutofillValue.forText(entry.password))
        val result = Intent().apply {
            putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, builder.build())
        }
        setResult(RESULT_OK, result)
        finish()
    }
}

class KdAutofillService : AutofillService() {

    private class Fields {
        var userId: AutofillId? = null
        var passId: AutofillId? = null
        var webDomain: String? = null
        var userText: String? = null
        var passText: String? = null
    }

    private fun collect(node: AssistStructure.ViewNode, f: Fields) {
        val hints = node.autofillHints?.map { it.lowercase() } ?: emptyList()
        val hintText = (node.hint ?: "").lowercase()
        val idEntry = (node.idEntry ?: "").lowercase()
        if (node.webDomain != null && f.webDomain == null) f.webDomain = node.webDomain
        val isPassword = hints.any { it.contains("password") } ||
            hintText.contains("password") || idEntry.contains("password") ||
            (node.inputType and 0x00000080) != 0 && (node.className ?: "").contains("EditText") &&
                hintText.contains("pass")
        val isUsername = hints.any { it.contains("username") || it.contains("email") } ||
            hintText.contains("username") || hintText.contains("email") ||
            hintText.contains("mobile") || hintText.contains("phone") ||
            idEntry.contains("username") || idEntry.contains("email")
        if (node.autofillId != null) {
            if (isPassword && f.passId == null) {
                f.passId = node.autofillId
                f.passText = node.autofillValue?.takeIf { it.isText }?.textValue?.toString()
            } else if (isUsername && f.userId == null) {
                f.userId = node.autofillId
                f.userText = node.autofillValue?.takeIf { it.isText }?.textValue?.toString()
            }
        }
        for (i in 0 until node.childCount) collect(node.getChildAt(i), f)
    }

    private fun parse(structure: AssistStructure): Fields {
        val f = Fields()
        for (i in 0 until structure.windowNodeCount) {
            collect(structure.getWindowNodeAt(i).rootViewNode, f)
        }
        return f
    }

    override fun onFillRequest(request: FillRequest, cancellation: CancellationSignal, callback: FillCallback) {
        try {
            val structure = request.fillContexts.last().structure
            val pkg = structure.activityComponent?.packageName ?: ""
            if (pkg == packageName) { callback.onSuccess(null); return }
            val f = parse(structure)
            if (f.passId == null) { callback.onSuccess(null); return }
            val appKey = (f.webDomain ?: pkg).lowercase()
            val matches = VaultStore.entries(this).filter { e ->
                val key = e.app.lowercase()
                key == appKey || key == pkg.lowercase() ||
                    (f.webDomain != null && key.contains(f.webDomain!!.lowercase())) ||
                    appKey.contains(key) && key.length >= 4
            }
            val builder = FillResponse.Builder()
            matches.forEach { e ->
                val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
                    setTextViewText(android.R.id.text1, "${e.label} \u2014 ${e.username} (unlock to fill)")
                }
                val authIntent = Intent(this, VaultAuthActivity::class.java).apply {
                    putExtra("entryId", e.id)
                    putExtra("userId", f.userId)
                    putExtra("passId", f.passId)
                }
                val sender = PendingIntent.getActivity(
                    this, (e.id % 100000).toInt(), authIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                ).intentSender
                val dataset = Dataset.Builder(presentation)
                    .setAuthentication(sender)
                    .apply {
                        // Placeholder values; real values come after unlock.
                        if (f.userId != null) setValue(f.userId!!, null)
                        setValue(f.passId!!, null)
                    }
                    .build()
                builder.addDataset(dataset)
            }
            val saveIds = listOfNotNull(f.userId, f.passId).toTypedArray()
            val saveType = if (f.userId != null)
                SaveInfo.SAVE_DATA_TYPE_USERNAME or SaveInfo.SAVE_DATA_TYPE_PASSWORD
            else SaveInfo.SAVE_DATA_TYPE_PASSWORD
            builder.setSaveInfo(SaveInfo.Builder(saveType, saveIds).build())
            callback.onSuccess(builder.build())
        } catch (e: Exception) {
            callback.onSuccess(null)
        }
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        try {
            val structure = request.fillContexts.last().structure
            val pkg = structure.activityComponent?.packageName ?: ""
            val f = parse(structure)
            val password = f.passText
            if (!password.isNullOrEmpty() && pkg != packageName) {
                val appKey = (f.webDomain ?: pkg).lowercase()
                val label = f.webDomain ?: pkg.substringAfterLast('.')
                    .replaceFirstChar { it.uppercase() }
                VaultStore.save(this, appKey, label, f.userText ?: "", password)
            }
        } catch (e: Exception) { /* never block the user's login */ }
        callback.onSuccess()
    }
}
