package com.kuldeep.kddaily

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveInfo
import android.service.autofill.SaveRequest
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.SeekBar
import org.json.JSONArray
import org.json.JSONObject

/**
 * Password Wallet. Usernames, passwords, TOTP secrets and tags are stored
 * AES-256-GCM encrypted with a key in the Android KeyStore. Plaintext never
 * leaves the device, is never logged and never appears in a notification.
 *
 * Storage (Store key "vault", a JSON array) — v1.2.0 fields are unchanged,
 * v2.0.0 only ADDS optional fields, so old data reads without migration:
 *   id, app, label, u (enc username), p (enc password)          [old]
 *   totp (enc, optional), tags (enc, optional), fav (bool),
 *   url (optional), created, updated                            [new]
 */
object VaultStore {
    data class Entry(
        val id: Long, val app: String, val label: String,
        val username: String, val password: String,
        val totp: String = "", val tags: String = "", val favourite: Boolean = false,
        val url: String = "", val created: Long = 0L, val updated: Long = 0L
    )

    fun entries(ctx: Context): List<Entry> = Store.list(ctx, "vault").mapNotNull { o ->
        try {
            val id = o.optLong("id")
            Entry(
                id = id,
                app = o.optString("app"),
                label = o.optString("label"),
                username = Crypto.decrypt(o.optString("u")),
                password = Crypto.decrypt(o.optString("p")),
                totp = o.optString("totp").takeIf { it.isNotEmpty() }
                    ?.let { Crypto.decrypt(it) } ?: "",
                tags = o.optString("tags").takeIf { it.isNotEmpty() }
                    ?.let { Crypto.decrypt(it) } ?: "",
                favourite = o.optBoolean("fav"),
                url = o.optString("url"),
                // Legacy entries have no timestamps; their id is the save time.
                created = o.optLong("created", id),
                updated = o.optLong("updated", o.optLong("created", id))
            )
        } catch (e: Exception) { null }
    }

    private fun toJson(e: Entry): JSONObject = JSONObject().apply {
        put("id", e.id); put("app", e.app); put("label", e.label)
        put("u", Crypto.encrypt(e.username)); put("p", Crypto.encrypt(e.password))
        if (e.totp.isNotEmpty()) put("totp", Crypto.encrypt(e.totp))
        if (e.tags.isNotEmpty()) put("tags", Crypto.encrypt(e.tags))
        put("fav", e.favourite)
        if (e.url.isNotEmpty()) put("url", e.url)
        put("created", e.created); put("updated", e.updated)
    }

    /** Insert or replace one entry (matched by id when id > 0). */
    fun put(ctx: Context, entry: Entry) {
        val all = Store.list(ctx, "vault")
        val now = System.currentTimeMillis()
        val withTimes = entry.copy(
            id = if (entry.id > 0) entry.id else now,
            created = if (entry.created > 0) entry.created else now,
            updated = now
        )
        val idx = all.indexOfFirst { it.optLong("id") == withTimes.id }
        if (idx >= 0) all[idx] = toJson(withTimes) else all.add(toJson(withTimes))
        Store.saveList(ctx, "vault", all)
    }

    /**
     * Original v1.2.0 API, kept for the autofill save path: updates the
     * password when the same app + username already exists, else adds.
     * Existing TOTP/tags/favourite on that entry are preserved.
     */
    fun save(ctx: Context, app: String, label: String, username: String, password: String) {
        val existing = entries(ctx).firstOrNull { it.app == app && it.username == username }
        if (existing != null) {
            put(ctx, existing.copy(password = password, label = label))
        } else {
            put(ctx, Entry(0, app, label, username, password))
        }
    }

    fun delete(ctx: Context, id: Long) {
        Store.saveList(ctx, "vault", Store.list(ctx, "vault").filter { it.optLong("id") != id })
    }

    fun replaceAll(ctx: Context, entries: List<Entry>) {
        Store.saveList(ctx, "vault", entries.map { toJson(it) })
    }

    // ---- Never-save list ---------------------------------------------------
    fun neverSave(ctx: Context): List<String> =
        Store.list(ctx, "vault_never_save").map { it.optString("app") }.filter { it.isNotEmpty() }

    fun isNeverSave(ctx: Context, appKey: String): Boolean =
        neverSave(ctx).any { it == appKey }

    fun addNeverSave(ctx: Context, appKey: String) {
        val key = appKey.trim().lowercase()
        if (key.isEmpty() || isNeverSave(ctx, key)) return
        val all = Store.list(ctx, "vault_never_save")
        all.add(JSONObject().put("app", key))
        Store.saveList(ctx, "vault_never_save", all)
    }

    fun removeNeverSave(ctx: Context, appKey: String) {
        Store.saveList(ctx, "vault_never_save",
            Store.list(ctx, "vault_never_save").filter { it.optString("app") != appKey })
    }

    // ---- Strict autofill matching -------------------------------------------
    /** "https://www.Example.com:443/login" -> "example.com"; packages stay as-is. */
    fun normaliseKey(raw: String): String {
        var s = raw.trim().lowercase()
        s = s.removePrefix("https://").removePrefix("http://")
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.substringBefore(':')
        s = s.removePrefix("www.").trimEnd('.')
        return s
    }

    /**
     * Strict match only — a near-miss must never receive a password.
     * Web: entry host must equal the page host or be its parent domain
     * (entry "google.com" fills "accounts.google.com", never "evil-google.com").
     * App: entry key must equal the package name exactly.
     */
    fun strictMatch(entryApp: String, target: String, targetIsWebDomain: Boolean): Boolean {
        val entry = normaliseKey(entryApp)
        val host = normaliseKey(target)
        if (entry.isEmpty() || host.isEmpty()) return false
        return if (targetIsWebDomain) {
            entry == host || host.endsWith(".$entry")
        } else {
            entry == host
        }
    }

    // ---- Vault health (fully offline) ---------------------------------------
    data class Issue(val entryId: Long, val label: String, val problem: String)

    fun healthIssues(entries: List<Entry>): List<Issue> {
        val issues = mutableListOf<Issue>()
        val byPassword = entries.groupBy { it.password }
        val yearAgo = System.currentTimeMillis() - 365L * 24 * 60 * 60 * 1000
        entries.forEach { e ->
            if (PasswordGen.strength(e.password) == 0)
                issues.add(Issue(e.id, e.label, "Weak password"))
            if ((byPassword[e.password]?.size ?: 0) > 1)
                issues.add(Issue(e.id, e.label, "Password reused on another entry"))
            if (e.updated in 1 until yearAgo)
                issues.add(Issue(e.id, e.label, "Not changed in over a year"))
            val site = (e.url.ifEmpty { e.app }).lowercase()
            if (site.startsWith("http://"))
                issues.add(Issue(e.id, e.label, "Site uses insecure http://"))
        }
        return issues
    }
}

class VaultActivity : Activity() {
    private lateinit var body: LinearLayout
    private var unlocked = false
    private var authInFlight = false
    // True while our own file picker / Settings trip is in front, so returning
    // from it does not count as "went to background" for auto-lock.
    private var externalFlowInFlight = false

    private var searchText = ""
    private var filter = "All"          // All / Favourites / Issues / a tag name
    private var sortRecent = false
    private var editingId: Long = -1L

    private val handler = Handler(Looper.getMainLooper())
    private val totpViews = mutableListOf<Triple<VaultStore.Entry, android.widget.TextView, android.widget.TextView>>()
    private var listContainer: LinearLayout? = null

    private val tick = object : Runnable {
        override fun run() {
            if (!unlocked) return
            // Idle auto-lock while the Wallet stays in the foreground.
            if (Security.shouldLock(this@VaultActivity, "vault")) { lockNow(); return }
            totpViews.forEach { (entry, codeView, leftView) ->
                codeView.text = Totp.code(entry.totp)?.chunked(3)?.joinToString(" ") ?: "Invalid secret"
                leftView.text = "New code in ${Totp.secondsLeft(entry.totp)}s"
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Security.applyFlagSecure(this)
        body = screen("Password Wallet", "Auto-save and auto-fill, locked with fingerprint or PIN")
        showLocked()
        unlock()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (unlocked) Security.markUnlocked(this, "vault")
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
        if (unlocked && !authInFlight && !externalFlowInFlight)
            Security.markBackground(this, "vault")
    }

    override fun onResume() {
        super.onResume()
        externalFlowInFlight = false
        if (unlocked) {
            if (Security.shouldLock(this, "vault")) lockNow()
            else { Security.markUnlocked(this, "vault"); handler.post(tick) }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    private fun lockNow() {
        unlocked = false
        editingId = -1L
        handler.removeCallbacks(tick)
        showLocked()
        toast("Wallet locked")
    }

    private fun showLocked() {
        totpViews.clear()
        body.removeAllViews()
        val waitMs = Security.lockoutRemainingMs(this)
        body.addView(emptyState("vault", "Wallet is locked",
            if (waitMs > 0) "Too many failed attempts. Try again in ${waitMs / 1000 + 1} seconds."
            else "Unlock with your fingerprint or phone PIN to see your passwords."))
        body.addView(btn("Unlock") { unlock() })
        if (waitMs > 0) {
            // Keep the countdown honest instead of a frozen number.
            handler.postDelayed({ if (!unlocked && !isFinishing) showLocked() }, 1000)
        }
    }

    private fun unlock() {
        val waitMs = Security.lockoutRemainingMs(this)
        if (waitMs > 0) {
            showLocked()
            toast("Locked out. Wait ${waitMs / 1000 + 1} seconds")
            return
        }
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isDeviceSecure) {
            body.removeAllViews()
            body.addView(emptyState("vault", "Screen lock required",
                "Set a PIN, pattern or fingerprint lock on your phone first. " +
                    "Without a lock your passwords would not be safe, so the Wallet stays off."))
            body.addView(btn("Open phone security settings") {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS))
                } catch (e: Exception) { toast("Open Settings > Security on your phone") }
            })
            body.addView(btn("Try again", Theme.accent2) { showLocked() })
            return
        }
        authInFlight = true
        @Suppress("DEPRECATION")
        startActivityForResult(
            km.createConfirmDeviceCredentialIntent("Password Wallet", "Unlock to view your passwords"), 88
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            88 -> {
                authInFlight = false
                if (resultCode == RESULT_OK) {
                    Security.recordAuthSuccess(this)
                    Security.markUnlocked(this, "vault")
                    unlocked = true
                    show()
                    handler.post(tick)
                } else {
                    val lockMs = Security.recordAuthFailure(this)
                    unlocked = false
                    showLocked()
                    toast(if (lockMs > 0)
                        "Too many failed attempts. Locked for ${lockMs / 1000} seconds"
                    else "Unlock cancelled")
                }
            }
            REQ_EXPORT -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    pendingExportPassphrase?.let { pass ->
                        writeBackup(uri, pass)
                    }
                }
                pendingExportPassphrase = null
            }
            REQ_IMPORT -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) readBackup(uri)
            }
        }
    }

    // ------------------------------------------------------------------ UI
    private fun show() {
        if (!unlocked) return
        totpViews.clear()
        body.removeAllViews()

        val am = getSystemService(AutofillManager::class.java)
        val enabled = am != null && am.hasEnabledAutofillServices()
        val status = card()
        status.addView(label(
            if (enabled) "Auto-fill is ON. On a login screen your saved password can be filled in after unlock, and new logins will offer to save."
            else "Auto-fill is not ON yet. Tap the button below and choose 'KD Daily Password Wallet' in Settings. It is a one-time setup.",
            14f
        ))
        body.addView(status)
        if (!enabled) {
            body.addView(btn("Turn on auto-fill (opens Settings)") {
                externalFlowInFlight = true
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE).apply {
                        data = android.net.Uri.parse("package:$packageName")
                    })
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            })
        }

        buildEntryForm()
        buildListSection()
        buildHealthSection()
        buildSecuritySection()
        buildBackupSection()
        buildNeverSaveSection()
    }

    private fun buildEntryForm() {
        val editing = if (editingId > 0)
            VaultStore.entries(this).firstOrNull { it.id == editingId } else null
        body.addView(sectionTitle(if (editing != null) "Edit password" else "Add a password"))
        val titleIn = input("Title, e.g. Gmail").apply { setText(editing?.label ?: "") }
        val appIn = input("Website domain or app package, e.g. instagram.com").apply {
            setText(editing?.app ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val userIn = input("Username / Email / Mobile").apply {
            setText(editing?.username ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val passIn = input("Password", password = true).apply { setText(editing?.password ?: "") }
        val strengthLabel = label("", 13f, color = Theme.sub(this))
        fun refreshStrength() {
            val p = passIn.text.toString()
            strengthLabel.text = if (p.isEmpty()) "" else
                "Strength: ${PasswordGen.strengthLabel(p)} (${p.length} characters)"
        }
        passIn.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refreshStrength()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        refreshStrength()
        val totpIn = input("2FA secret (optional, Base32 or otpauth link)").apply {
            setText(editing?.totp ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val tagsIn = input("Folder / tags (optional, comma separated)").apply {
            setText(editing?.tags ?: "")
        }
        body.addView(titleIn); body.addView(appIn); body.addView(userIn)
        body.addView(passIn); body.addView(strengthLabel)
        body.addView(btn("Generate a strong password", Theme.accent2) {
            showGenerator { generated -> passIn.setText(generated); refreshStrength() }
        })
        body.addView(totpIn); body.addView(tagsIn)
        body.addView(btn(if (editing != null) "Save changes" else "Save password") {
            val title = titleIn.text.toString().trim()
            val app = VaultStore.normaliseKey(appIn.text.toString())
            val user = userIn.text.toString().trim()
            val pass = passIn.text.toString()
            val totp = totpIn.text.toString().trim()
            if (title.isEmpty() || app.isEmpty() || pass.isEmpty()) {
                toast("Enter title, website/app and password"); return@btn
            }
            if (totp.isNotEmpty() && !Totp.isValid(totp)) {
                toast("That 2FA secret does not look valid"); return@btn
            }
            val entry = VaultStore.Entry(
                id = editing?.id ?: 0L, app = app, label = title, username = user,
                password = pass, totp = totp, tags = tagsIn.text.toString().trim(),
                favourite = editing?.favourite ?: false,
                url = if (appIn.text.toString().trim().lowercase().startsWith("http"))
                    appIn.text.toString().trim() else editing?.url ?: "",
                created = editing?.created ?: 0L
            )
            val duplicate = VaultStore.entries(this).firstOrNull {
                it.id != entry.id && it.app == app && it.username == user
            }
            if (duplicate != null && editing == null) {
                AlertDialog.Builder(this)
                    .setTitle("Already saved")
                    .setMessage("You already have \"$user\" saved for $app. Update that entry with the new password?")
                    .setPositiveButton("Update existing") { _, _ ->
                        VaultStore.put(this, entry.copy(id = duplicate.id,
                            favourite = duplicate.favourite, created = duplicate.created))
                        toast("Updated, encrypted"); editingId = -1L; show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                VaultStore.put(this, entry)
                toast("Saved, encrypted"); editingId = -1L; show()
            }
        })
        if (editing != null) {
            body.addView(btn("Cancel editing", Theme.danger) { editingId = -1L; show() })
        }
    }

    private fun showGenerator(onUse: (String) -> Unit) {
        val p = getSharedPreferences("kd", Context.MODE_PRIVATE)
        var length = p.getInt("vault_gen_len", 16)
        var upper = p.getBoolean("vault_gen_upper", true)
        var lower = p.getBoolean("vault_gen_lower", true)
        var digits = p.getBoolean("vault_gen_digits", true)
        var symbols = p.getBoolean("vault_gen_symbols", true)
        var avoid = p.getBoolean("vault_gen_avoid_ambiguous", true)
        var passphraseMode = p.getBoolean("vault_gen_passphrase", false)
        var words = p.getInt("vault_gen_words", 5)

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val preview = label("", 17f, bold = true)
        val lengthLabel = label("", 14f)
        val lengthBar = SeekBar(this).apply { max = 56; progress = length - 8 }
        val wordsLabel = label("", 14f)
        val wordsBar = SeekBar(this).apply { max = 4; progress = (words - 4).coerceIn(0, 4) }
        val chipRow = flowRow()

        fun regenerate() {
            preview.text = if (passphraseMode)
                PasswordGen.passphrase(words, capitalise = true, addNumber = true)
            else PasswordGen.generate(length, upper, lower, digits, symbols, avoid)
            lengthLabel.text = "Length: $length"
            wordsLabel.text = "Words: $words"
        }
        fun renderChips() {
            chipRow.removeAllViews()
            chipRow.addView(chip("Password", !passphraseMode) {
                passphraseMode = false; renderChips(); regenerate()
            })
            chipRow.addView(chip("Passphrase", passphraseMode) {
                passphraseMode = true; renderChips(); regenerate()
            })
            if (!passphraseMode) {
                chipRow.addView(chip("A-Z", upper) { upper = !upper; renderChips(); regenerate() })
                chipRow.addView(chip("a-z", lower) { lower = !lower; renderChips(); regenerate() })
                chipRow.addView(chip("0-9", digits) { digits = !digits; renderChips(); regenerate() })
                chipRow.addView(chip("Symbols", symbols) { symbols = !symbols; renderChips(); regenerate() })
                chipRow.addView(chip("Avoid 0/O, 1/l", avoid) { avoid = !avoid; renderChips(); regenerate() })
            }
            lengthBar.visibility = if (passphraseMode) android.view.View.GONE else android.view.View.VISIBLE
            lengthLabel.visibility = lengthBar.visibility
            wordsBar.visibility = if (passphraseMode) android.view.View.VISIBLE else android.view.View.GONE
            wordsLabel.visibility = wordsBar.visibility
        }
        lengthBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                length = progress + 8; regenerate()
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        wordsBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                words = progress + 4; regenerate()
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        box.addView(preview)
        box.addView(chipRow)
        box.addView(lengthLabel); box.addView(lengthBar)
        box.addView(wordsLabel); box.addView(wordsBar)
        box.addView(smallBtn("Generate another") { regenerate() })
        renderChips(); regenerate()

        AlertDialog.Builder(this)
            .setTitle("Password generator")
            .setView(box)
            .setPositiveButton("Use this") { _, _ ->
                p.edit()
                    .putInt("vault_gen_len", length)
                    .putBoolean("vault_gen_upper", upper)
                    .putBoolean("vault_gen_lower", lower)
                    .putBoolean("vault_gen_digits", digits)
                    .putBoolean("vault_gen_symbols", symbols)
                    .putBoolean("vault_gen_avoid_ambiguous", avoid)
                    .putBoolean("vault_gen_passphrase", passphraseMode)
                    .putInt("vault_gen_words", words)
                    .apply()
                onUse(preview.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildListSection() {
        val entries = VaultStore.entries(this)
        body.addView(sectionTitle("Saved passwords (${entries.size})"))
        val searchIn = input("Search title, username, website or tag").apply {
            setText(searchText)
            setSelection(text.length)
        }
        body.addView(searchIn)
        val chips = flowRow()
        body.addView(chips)
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        listContainer = container
        body.addView(container)

        fun allTags(): List<String> = entries.flatMap {
            it.tags.split(',').map { t -> t.trim() }.filter { t -> t.isNotEmpty() }
        }.distinct().sorted()

        fun renderChips() {
            chips.removeAllViews()
            listOf("All", "Favourites", "Issues").forEach { name ->
                chips.addView(chip(name, filter == name) { filter = name; renderChips(); renderList() })
            }
            allTags().forEach { tag ->
                chips.addView(chip(tag, filter == tag) { filter = tag; renderChips(); renderList() })
            }
            chips.addView(chip(if (sortRecent) "Sort: Recent" else "Sort: Name", sortRecent) {
                sortRecent = !sortRecent; renderChips(); renderList()
            })
        }

        searchIn.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                searchText = s?.toString() ?: ""
                renderList()
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        renderChips()
        renderList()
    }

    private fun renderList() {
        val container = listContainer ?: return
        totpViews.clear()
        container.removeAllViews()
        val all = VaultStore.entries(this)
        val issueIds = VaultStore.healthIssues(all).map { it.entryId }.toSet()
        val query = searchText.trim().lowercase()
        var shown = all.filter { e ->
            (query.isEmpty() || e.label.lowercase().contains(query) ||
                e.username.lowercase().contains(query) || e.app.contains(query) ||
                e.tags.lowercase().contains(query)) &&
                when (filter) {
                    "All" -> true
                    "Favourites" -> e.favourite
                    "Issues" -> e.id in issueIds
                    else -> e.tags.split(',').map { it.trim() }.contains(filter)
                }
        }
        shown = if (sortRecent) shown.sortedByDescending { it.updated }
            else shown.sortedWith(compareByDescending<VaultStore.Entry> { it.favourite }
                .thenBy { it.label.lowercase() })
        if (shown.isEmpty()) {
            container.addView(emptyState("vault",
                if (all.isEmpty()) "No passwords saved yet" else "Nothing matches",
                if (all.isEmpty()) "Add one above, or sign in to an app and you will be asked to save it (with auto-fill ON)."
                else "Try a different search or filter."))
            return
        }
        shown.forEach { e -> container.addView(entryCard(e, issueIds.contains(e.id))) }
    }

    private fun entryCard(e: VaultStore.Entry, hasIssue: Boolean): LinearLayout {
        val c = card()
        c.addView(label((if (e.favourite) "★ " else "") + e.label +
            (if (e.totp.isNotEmpty()) "  ·  2FA" else ""), 16f, bold = true))
        c.addView(label("${e.app} · Username: ${e.username.ifEmpty { "—" }}",
            14f, color = Theme.sub(this)))
        c.addView(label("Password: ••••••••" +
            (if (hasIssue) "  ·  needs attention" else "") +
            (if (e.tags.isNotEmpty()) "  ·  ${e.tags}" else ""),
            14f, color = if (hasIssue) Theme.error(this) else Theme.sub(this)))
        if (e.totp.isNotEmpty()) {
            val codeView = label("", 22f, bold = true)
            val leftView = label("", 12f, color = Theme.sub(this))
            codeView.text = Totp.code(e.totp)?.chunked(3)?.joinToString(" ") ?: "Invalid secret"
            leftView.text = "New code in ${Totp.secondsLeft(e.totp)}s"
            totpViews.add(Triple(e, codeView, leftView))
            c.addView(row(codeView, smallBtn("Copy code", Theme.accent2) {
                Totp.code(e.totp)?.let { code ->
                    Security.copySensitive(this, "2FA code", code)
                    toast("2FA code copied" + clipNote())
                }
            }))
            c.addView(leftView)
        }
        c.addView(actionRow(
            smallBtn("Show") { showPasswordDialog(e) },
            smallBtn("Copy", Theme.accent2) {
                Security.copySensitive(this, "password", e.password)
                toast("Password copied" + clipNote())
            },
            smallBtn(if (e.favourite) "Unfavourite" else "Favourite") {
                VaultStore.put(this, e.copy(favourite = !e.favourite)); show()
            }
        ))
        c.addView(actionRow(
            smallBtn("Edit") { editingId = e.id; show(); body.scrollParentToTop() },
            smallBtn("Delete", Theme.danger) {
                AlertDialog.Builder(this)
                    .setTitle("Delete \"${e.label}\"?")
                    .setMessage("This password will be removed from the Wallet.")
                    .setPositiveButton("Delete") { _, _ -> VaultStore.delete(this, e.id); show() }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        ))
        return c
    }

    private fun clipNote(): String {
        val sec = Security.clipClearSeconds(this)
        return if (sec > 0) ". Clipboard clears in ${sec}s" else ""
    }

    private fun showPasswordDialog(e: VaultStore.Entry) {
        val dialog = AlertDialog.Builder(this)
            .setTitle(e.label)
            .setMessage("Username: ${e.username}\nPassword: ${e.password}\n\nThis closes itself in 10 seconds.")
            .setPositiveButton("Close", null)
            .show()
        // Auto-hide so a shown password does not sit on screen.
        handler.postDelayed({ if (dialog.isShowing) dialog.dismiss() }, 10_000)
    }

    private fun buildHealthSection() {
        val entries = VaultStore.entries(this)
        if (entries.isEmpty()) return
        body.addView(sectionTitle("Vault health"))
        val issues = VaultStore.healthIssues(entries)
        val c = card()
        if (issues.isEmpty()) {
            c.addView(label("All ${entries.size} passwords look healthy. " +
                "Checked on this phone only — nothing was sent anywhere.", 14f))
        } else {
            c.addView(label("${issues.size} thing(s) to fix. Checked on this phone only.", 14f, bold = true))
            issues.take(10).forEach { issue ->
                c.addView(label("• ${issue.label}: ${issue.problem}", 14f, color = Theme.sub(this)))
            }
            if (issues.size > 10) c.addView(label("…and ${issues.size - 10} more", 14f, color = Theme.sub(this)))
            c.addView(smallBtn("Show entries with issues") { filter = "Issues"; show(); body.scrollParentToTop() })
        }
        body.addView(c)
    }

    private fun buildSecuritySection() {
        body.addView(sectionTitle("Security settings"))
        val c = card()
        c.addView(label("Auto-lock Wallet", 15f, bold = true))
        val lockRow = flowRow()
        fun renderLockRow() {
            lockRow.removeAllViews()
            listOf(0 to "Immediately", 1 to "1 min", 5 to "5 min", 15 to "15 min",
                30 to "30 min", -1 to "Never").forEach { (value, name) ->
                lockRow.addView(chip(name, Security.autoLockMinutes(this) == value) {
                    Security.setAutoLockMinutes(this, value); renderLockRow()
                })
            }
        }
        renderLockRow()
        c.addView(lockRow)
        c.addView(label("Screenshots and recents preview are blocked on Wallet screens. " +
            "Repeated failed unlocks add a growing wait.", 13f, color = Theme.sub(this)))
        c.addView(label("Clear copied passwords from clipboard", 15f, bold = true))
        val clipRow = flowRow()
        fun renderClipRow() {
            clipRow.removeAllViews()
            listOf(15 to "15 sec", 30 to "30 sec", 60 to "60 sec", 0 to "Never")
                .forEach { (value, name) ->
                    clipRow.addView(chip(name, Security.clipClearSeconds(this) == value) {
                        Security.setClipClearSeconds(this, value); renderClipRow()
                    })
                }
        }
        renderClipRow()
        c.addView(clipRow)
        c.addView(smallBtn("Lock now", Theme.danger) { lockNow() })
        body.addView(c)
    }

    private fun buildBackupSection() {
        body.addView(sectionTitle("Encrypted backup"))
        val c = card()
        c.addView(label("Export creates one encrypted file protected by a backup passphrase " +
            "you choose. Without that passphrase the file cannot be opened — there is no recovery. " +
            "Plain (unencrypted) export is not offered.", 14f, color = Theme.sub(this)))
        c.addView(actionRow(
            smallBtn("Export backup") { askExportPassphrase() },
            smallBtn("Import backup", Theme.accent2) {
                externalFlowInFlight = true
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                @Suppress("DEPRECATION") startActivityForResult(intent, REQ_IMPORT)
            }
        ))
        body.addView(c)
    }

    private var pendingExportPassphrase: String? = null

    private fun askExportPassphrase() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val pass1 = input("Backup passphrase (min 8 characters)", password = true)
        val pass2 = input("Repeat passphrase", password = true)
        box.addView(pass1); box.addView(pass2)
        AlertDialog.Builder(this)
            .setTitle("Export encrypted backup")
            .setMessage("Choose a strong passphrase. You will need it to import this backup.")
            .setView(box)
            .setPositiveButton("Choose file", null)
            .setNegativeButton("Cancel", null).create().showValidated {
                val a = pass1.text.toString(); val b = pass2.text.toString()
                when {
                    a.length < 8 -> { toast("Passphrase must be at least 8 characters"); false }
                    a != b -> { toast("Passphrases do not match"); false }
                    else -> {
                        externalFlowInFlight = true
                        pendingExportPassphrase = a
                        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "application/json"
                            putExtra(Intent.EXTRA_TITLE, "kd-daily-vault-backup.json")
                        }
                        @Suppress("DEPRECATION") startActivityForResult(intent, REQ_EXPORT)
                        true
                    }
                }
            }
    }

    private fun writeBackup(uri: android.net.Uri, passphrase: String) {
        try {
            val entriesJson = JSONArray()
            VaultStore.entries(this).forEach { e ->
                entriesJson.put(JSONObject().apply {
                    put("app", e.app); put("label", e.label)
                    put("username", e.username); put("password", e.password)
                    put("totp", e.totp); put("tags", e.tags)
                    put("fav", e.favourite); put("url", e.url)
                    put("created", e.created); put("updated", e.updated)
                })
            }
            val plain = JSONObject().apply {
                put("exportedAt", System.currentTimeMillis())
                put("entries", entriesJson)
            }.toString()
            val fileText = BackupCrypto.encrypt("vault", plain, passphrase)
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(fileText.toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException("Could not open the chosen file")
            toast("Encrypted backup saved")
        } catch (e: Exception) {
            toast("Backup failed: ${e.message ?: "unknown error"}")
        }
    }

    private fun readBackup(uri: android.net.Uri) {
        val fileText = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
        } catch (e: Exception) { null }
        if (fileText.isNullOrEmpty() || BackupCrypto.kindOf(fileText) != "vault") {
            toast("That is not a KD Daily vault backup file")
            return
        }
        val passIn = input("Backup passphrase", password = true)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(passIn)
        }
        AlertDialog.Builder(this)
            .setTitle("Import backup")
            .setView(box)
            .setPositiveButton("Open backup") { _, _ ->
                val plain = BackupCrypto.decrypt(fileText, passIn.text.toString())
                if (plain == null) {
                    toast("Wrong passphrase, or the file is damaged")
                } else {
                    previewImport(plain)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun previewImport(plainJson: String) {
        val imported = try {
            val arr = JSONObject(plainJson).optJSONArray("entries") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                VaultStore.Entry(
                    id = 0L, app = o.optString("app"), label = o.optString("label"),
                    username = o.optString("username"), password = o.optString("password"),
                    totp = o.optString("totp"), tags = o.optString("tags"),
                    favourite = o.optBoolean("fav"), url = o.optString("url"),
                    created = o.optLong("created"), updated = o.optLong("updated")
                )
            }.filter { it.app.isNotEmpty() && it.password.isNotEmpty() }
        } catch (e: Exception) { emptyList() }
        if (imported.isEmpty()) { toast("Backup has no passwords in it"); return }
        val existing = VaultStore.entries(this)
        val duplicates = imported.count { imp ->
            existing.any { it.app == imp.app && it.username == imp.username }
        }
        val preview = imported.take(8).joinToString("\n") { "• ${it.label} (${it.app})" } +
            if (imported.size > 8) "\n…and ${imported.size - 8} more" else ""
        AlertDialog.Builder(this)
            .setTitle("Import ${imported.size} passwords?")
            .setMessage(preview + "\n\n$duplicates already exist here. " +
                "Merge updates those and adds the rest. Replace deletes everything currently in the Wallet first.")
            .setPositiveButton("Merge") { _, _ ->
                imported.forEach { imp ->
                    val dup = VaultStore.entries(this).firstOrNull {
                        it.app == imp.app && it.username == imp.username
                    }
                    VaultStore.put(this, if (dup != null)
                        imp.copy(id = dup.id, created = dup.created) else imp)
                }
                toast("Backup imported"); show()
            }
            .setNeutralButton("Replace all") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Replace the whole Wallet?")
                    .setMessage("All ${existing.size} current passwords will be deleted and replaced by the backup.")
                    .setPositiveButton("Replace") { _, _ ->
                        var base = System.currentTimeMillis()
                        VaultStore.replaceAll(this, imported.map { it.copy(id = base++) })
                        toast("Wallet replaced from backup"); show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildNeverSaveSection() {
        body.addView(sectionTitle("Never ask to save"))
        val c = card()
        c.addView(label("For these websites/apps, auto-fill will not offer to save a new login. " +
            "Saved passwords can still be filled.", 14f, color = Theme.sub(this)))
        val addIn = input("Website domain or app package")
        c.addView(addIn)
        c.addView(smallBtn("Add to never-save list") {
            val key = VaultStore.normaliseKey(addIn.text.toString())
            if (key.isEmpty()) toast("Enter a website or app package")
            else { VaultStore.addNeverSave(this, key); show() }
        })
        VaultStore.neverSave(this).forEach { key ->
            c.addView(row(
                label(key, 15f).apply {
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                },
                smallBtn("Remove", Theme.danger) { VaultStore.removeNeverSave(this, key); show() }
            ))
        }
        body.addView(c)
    }

    companion object {
        private const val REQ_EXPORT = 71
        private const val REQ_IMPORT = 72
    }
}

/** Launched when the user picks a saved login in another app; unlocks, then fills. */
class VaultAuthActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Security.applyFlagSecure(this)
        if (Security.lockoutRemainingMs(this) > 0) {
            toast("Wallet is locked after failed attempts. Try again later.")
            setResult(RESULT_CANCELED); finish(); return
        }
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
        if (resultCode != RESULT_OK) {
            Security.recordAuthFailure(this)
            setResult(RESULT_CANCELED); finish(); return
        }
        Security.recordAuthSuccess(this)
        val entryId = intent.getLongExtra("entryId", -1)
        @Suppress("DEPRECATION")
        val userId = intent.getParcelableExtra<AutofillId>("userId")
        @Suppress("DEPRECATION")
        val passId = intent.getParcelableExtra<AutofillId>("passId")
        val expect = intent.getStringExtra("expect") ?: ""
        val expectIsWeb = intent.getBooleanExtra("expectIsWeb", false)
        val entry = VaultStore.entries(this).firstOrNull { it.id == entryId }
        // Defence in depth: re-check the strict match before releasing anything.
        if (entry == null || passId == null ||
            !VaultStore.strictMatch(entry.app, expect, expectIsWeb)) {
            setResult(RESULT_CANCELED); finish(); return
        }
        val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, "${entry.label} — ${entry.username}")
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
            val isWeb = f.webDomain != null
            val target = if (isWeb) f.webDomain!! else pkg
            val appKey = VaultStore.normaliseKey(target)
            // Strict match only: no substring/fuzzy matching, ever.
            val matches = VaultStore.entries(this).filter { e ->
                VaultStore.strictMatch(e.app, target, isWeb)
            }
            val builder = FillResponse.Builder()
            matches.forEach { e ->
                val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
                    setTextViewText(android.R.id.text1, "${e.label} — ${e.username} (unlock to fill)")
                }
                val authIntent = Intent(this, VaultAuthActivity::class.java).apply {
                    putExtra("entryId", e.id)
                    putExtra("userId", f.userId)
                    putExtra("passId", f.passId)
                    putExtra("expect", target)
                    putExtra("expectIsWeb", isWeb)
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
            // Offer to save new logins, unless the user put this site/app on
            // the never-save list.
            if (!VaultStore.isNeverSave(this, appKey) &&
                !VaultStore.isNeverSave(this, pkg.lowercase())) {
                val saveIds = listOfNotNull(f.userId, f.passId).toTypedArray()
                val saveType = if (f.userId != null)
                    SaveInfo.SAVE_DATA_TYPE_USERNAME or SaveInfo.SAVE_DATA_TYPE_PASSWORD
                else SaveInfo.SAVE_DATA_TYPE_PASSWORD
                builder.setSaveInfo(SaveInfo.Builder(saveType, saveIds).build())
            }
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
            val isWeb = f.webDomain != null
            val target = if (isWeb) f.webDomain!! else pkg
            val appKey = VaultStore.normaliseKey(target)
            if (!password.isNullOrEmpty() && pkg != packageName &&
                !VaultStore.isNeverSave(this, appKey) &&
                !VaultStore.isNeverSave(this, pkg.lowercase())) {
                val label = if (isWeb) appKey else pkg.substringAfterLast('.')
                    .replaceFirstChar { it.uppercase() }
                VaultStore.save(this, appKey, label, f.userText ?: "", password)
            }
        } catch (e: Exception) { /* never block the user's login */ }
        callback.onSuccess()
    }
}
