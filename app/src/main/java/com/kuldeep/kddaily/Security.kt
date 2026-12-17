package com.kuldeep.kddaily

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.util.Base64
import android.view.WindowManager
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Shared security helpers for Password Wallet and Secure Notes.
 *
 * Notes.kt (Secure Notes) can reuse these without touching Vault.kt:
 *  - Security.applyFlagSecure(activity)      -> block screenshots / recents preview
 *  - Security.markUnlocked(ctx, "secure_notes")
 *  - Security.markBackground(ctx, "secure_notes")   (call from onPause)
 *  - Security.shouldLock(ctx, "secure_notes")       (call from onResume)
 *  - Security.autoLockMinutes(ctx) / setAutoLockMinutes(ctx, min)
 *  - Security.copySensitive(ctx, label, text)       (sensitive flag + auto-clear)
 *  - Security.recordAuthFailure(ctx) / recordAuthSuccess(ctx) / lockoutRemainingMs(ctx)
 *
 * Secrets are never written to plain storage, logs or notifications here.
 * Only timestamps, counters and settings live in SharedPreferences.
 */
object Security {
    const val PREF_AUTO_LOCK_MIN = "vault_autolock_min"   // 0 = immediately, -1 = never
    const val PREF_CLIP_CLEAR_SEC = "clip_clear_sec"      // 0 = never
    private const val PREF_FAIL_COUNT = "vault_fail_count"
    private const val PREF_LOCKOUT_UNTIL = "vault_lockout_until"
    private const val PREF_CLIP_CLEAR_AT = "clip_clear_at"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("kd", Context.MODE_PRIVATE)

    /** Block screenshots, screen recording and the recents thumbnail. */
    fun applyFlagSecure(activity: Activity) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    // ---- Auto-lock -------------------------------------------------------
    fun autoLockMinutes(ctx: Context): Int = prefs(ctx).getInt(PREF_AUTO_LOCK_MIN, 5)

    fun setAutoLockMinutes(ctx: Context, minutes: Int) {
        prefs(ctx).edit().putInt(PREF_AUTO_LOCK_MIN, minutes).apply()
    }

    /** Call after a successful unlock and on every user interaction. */
    fun markUnlocked(ctx: Context, scope: String = "vault") {
        prefs(ctx).edit()
            .putLong("${scope}_last_active", System.currentTimeMillis())
            .putLong("${scope}_background_at", 0L)
            .apply()
    }

    /** Call from onPause when the screen is leaving the foreground. */
    fun markBackground(ctx: Context, scope: String = "vault") {
        prefs(ctx).edit()
            .putLong("${scope}_background_at", System.currentTimeMillis())
            .apply()
    }

    /**
     * True when the auto-lock timer says this scope must lock again.
     * 0 minutes = lock as soon as the app goes to background;
     * otherwise lock after that many minutes away / idle.
     */
    fun shouldLock(ctx: Context, scope: String = "vault"): Boolean {
        val minutes = autoLockMinutes(ctx)
        if (minutes < 0) return false
        val p = prefs(ctx)
        val backgroundAt = p.getLong("${scope}_background_at", 0L)
        val lastActive = p.getLong("${scope}_last_active", 0L)
        val now = System.currentTimeMillis()
        if (minutes == 0) return backgroundAt > 0L
        val awaySince = when {
            backgroundAt > 0L -> backgroundAt
            lastActive > 0L -> lastActive
            else -> return false
        }
        return now - awaySince >= minutes * 60_000L
    }

    // ---- Wrong PIN / biometric lockout (growing) --------------------------
    fun lockoutRemainingMs(ctx: Context): Long =
        (prefs(ctx).getLong(PREF_LOCKOUT_UNTIL, 0L) - System.currentTimeMillis())
            .coerceAtLeast(0L)

    fun recordAuthSuccess(ctx: Context) {
        prefs(ctx).edit().putInt(PREF_FAIL_COUNT, 0).putLong(PREF_LOCKOUT_UNTIL, 0L).apply()
    }

    /**
     * Counts a failed/cancelled unlock. First 4 failures are free (the system
     * credential prompt does not tell us cancel vs wrong PIN apart), then the
     * wait doubles: 30s, 1m, 2m, 4m ... capped at 15 minutes.
     * Returns the lockout now in force, in milliseconds (0 = none).
     */
    fun recordAuthFailure(ctx: Context): Long {
        val p = prefs(ctx)
        val count = p.getInt(PREF_FAIL_COUNT, 0) + 1
        var lockMs = 0L
        if (count >= 5) {
            val steps = (count - 5).coerceAtMost(5)
            lockMs = (30_000L shl steps).coerceAtMost(15 * 60_000L)
        }
        p.edit().putInt(PREF_FAIL_COUNT, count)
            .putLong(PREF_LOCKOUT_UNTIL, if (lockMs > 0) System.currentTimeMillis() + lockMs else 0L)
            .apply()
        return lockMs
    }

    // ---- Sensitive clipboard with auto-clear ------------------------------
    fun clipClearSeconds(ctx: Context): Int = prefs(ctx).getInt(PREF_CLIP_CLEAR_SEC, 30)

    fun setClipClearSeconds(ctx: Context, seconds: Int) {
        prefs(ctx).edit().putInt(PREF_CLIP_CLEAR_SEC, seconds).apply()
    }

    private val clipHandler = Handler(Looper.getMainLooper())
    private var pendingClipClear: Runnable? = null

    /**
     * Copies a secret with the Android 13+ sensitive flag (hides the clipboard
     * preview) and clears it after the configured delay. The clear runs in this
     * process and also via an alarm to AlarmReceiver, so it still fires if the
     * Wallet screen is closed. Only a timestamp is persisted, never the secret.
     */
    fun copySensitive(ctx: Context, label: String, text: String) {
        val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(label, text)
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        cm.setPrimaryClip(clip)
        val seconds = clipClearSeconds(ctx)
        pendingClipClear?.let { clipHandler.removeCallbacks(it) }
        if (seconds <= 0) {
            prefs(ctx).edit().putLong(PREF_CLIP_CLEAR_AT, 0L).apply()
            return
        }
        val clearAt = System.currentTimeMillis() + seconds * 1000L
        prefs(ctx).edit().putLong(PREF_CLIP_CLEAR_AT, clearAt).apply()
        val expectedHash = sha256(text)
        val task = Runnable { clearClipboardIfOurs(ctx, expectedHash, clearAt) }
        pendingClipClear = task
        clipHandler.postDelayed(task, seconds * 1000L)
        // Backstop alarm in case this process/screen goes away first.
        try {
            val intent = android.content.Intent(ctx, AlarmReceiver::class.java).apply {
                action = ACTION_CLIP_CLEAR
                putExtra("clearAt", clearAt)
            }
            val pi = android.app.PendingIntent.getBroadcast(
                ctx, 7201, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val am = ctx.getSystemService(android.app.AlarmManager::class.java)
            am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, clearAt, pi)
        } catch (e: Exception) { /* in-process handler still covers the common case */ }
    }

    const val ACTION_CLIP_CLEAR = "com.kuldeep.kddaily.CLIP_CLEAR"

    /** Called by the in-process timer and by AlarmReceiver. */
    fun clearClipboardIfOurs(ctx: Context, expectedHash: String?, clearAt: Long) {
        val p = prefs(ctx)
        if (p.getLong(PREF_CLIP_CLEAR_AT, 0L) != clearAt) return // a newer copy replaced it
        val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return
        try {
            val current = cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(ctx)?.toString()
            // If we can read the clipboard and it no longer holds our secret,
            // leave the user's newer copy alone. If Android blocks the read
            // (app in background), clear anyway — that is the safe side.
            if (current != null && expectedHash != null && sha256(current) != expectedHash) {
                p.edit().putLong(PREF_CLIP_CLEAR_AT, 0L).apply()
                return
            }
            cm.setPrimaryClip(ClipData.newPlainText("", ""))
        } catch (e: Exception) { /* clipboard access blocked; nothing else we can do */ }
        p.edit().putLong(PREF_CLIP_CLEAR_AT, 0L).apply()
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/** Password / passphrase generator. SecureRandom only. */
object PasswordGen {
    private val random = SecureRandom()
    private const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val LOWER = "abcdefghijklmnopqrstuvwxyz"
    private const val DIGITS = "0123456789"
    private const val SYMBOLS = "!@#\$%^&*()-_=+[]{};:,.?/"
    private const val AMBIGUOUS = "0O1lI|`'\""

    fun generate(
        length: Int, upper: Boolean, lower: Boolean, digits: Boolean,
        symbols: Boolean, avoidAmbiguous: Boolean
    ): String {
        fun clean(s: String) = if (avoidAmbiguous) s.filter { it !in AMBIGUOUS } else s
        val classes = mutableListOf<String>()
        if (upper) classes.add(clean(UPPER))
        if (lower) classes.add(clean(LOWER))
        if (digits) classes.add(clean(DIGITS))
        if (symbols) classes.add(clean(SYMBOLS))
        if (classes.isEmpty()) classes.add(clean(LOWER))
        val all = classes.joinToString("")
        val out = CharArray(length.coerceIn(4, 128))
        // Guarantee at least one character from every chosen class.
        classes.forEachIndexed { i, cls -> out[i] = cls[random.nextInt(cls.length)] }
        for (i in classes.size until out.size) out[i] = all[random.nextInt(all.length)]
        // Fisher-Yates shuffle so the guaranteed characters are not up front.
        for (i in out.size - 1 downTo 1) {
            val j = random.nextInt(i + 1)
            val t = out[i]; out[i] = out[j]; out[j] = t
        }
        return String(out)
    }

    fun passphrase(words: Int, capitalise: Boolean, addNumber: Boolean): String {
        val picked = (1..words.coerceIn(3, 12)).map {
            val w = WORDS[random.nextInt(WORDS.size)]
            if (capitalise) w.replaceFirstChar { c -> c.uppercase() } else w
        }
        var result = picked.joinToString("-")
        if (addNumber) result += "-" + (10 + random.nextInt(90))
        return result
    }

    /** Rough offline strength: 0 weak, 1 fair, 2 good, 3 strong. */
    fun strength(password: String): Int {
        if (password.isEmpty()) return 0
        var classes = 0
        if (password.any { it.isLowerCase() }) classes++
        if (password.any { it.isUpperCase() }) classes++
        if (password.any { it.isDigit() }) classes++
        if (password.any { !it.isLetterOrDigit() }) classes++
        val common = password.lowercase() in COMMON
        return when {
            common || password.length < 8 -> 0
            password.length < 12 || classes < 3 -> 1
            password.length < 16 || classes < 4 -> 2
            else -> 3
        }
    }

    fun strengthLabel(password: String): String =
        listOf("Weak", "Fair", "Good", "Strong")[strength(password)]

    private val COMMON = setOf(
        "password", "123456", "12345678", "123456789", "qwerty", "abc123",
        "password123", "admin", "letmein", "welcome", "india123", "iloveyou",
        "monkey", "dragon", "football", "sunshine", "princess", "kumar123"
    )

    // 256 everyday words: 5 words ≈ 40 bits, 6 words ≈ 48 bits before the number.
    private val WORDS = listOf(
        "apple", "river", "mountain", "ocean", "forest", "desert", "island", "valley",
        "bridge", "castle", "garden", "market", "school", "station", "airport", "harbor",
        "window", "door", "table", "chair", "kitchen", "mirror", "clock", "phone",
        "book", "paper", "pencil", "bottle", "basket", "candle", "camera", "wallet",
        "tiger", "elephant", "monkey", "rabbit", "turtle", "eagle", "horse", "zebra",
        "banana", "mango", "orange", "grapes", "lemon", "peach", "melon", "cherry",
        "summer", "winter", "monsoon", "sunrise", "sunset", "rainbow", "thunder", "breeze",
        "village", "city", "street", "temple", "palace", "tower", "museum", "library",
        "train", "bicycle", "scooter", "boat", "rocket", "wheel", "engine", "anchor",
        "silver", "golden", "copper", "iron", "diamond", "pearl", "ruby", "crystal",
        "happy", "brave", "gentle", "clever", "quiet", "bright", "strong", "swift",
        "morning", "evening", "midnight", "holiday", "journey", "picnic", "festival", "wedding",
        "coffee", "tea", "sugar", "honey", "butter", "cheese", "bread", "rice",
        "cotton", "silk", "wool", "leather", "wooden", "marble", "glass", "plastic",
        "doctor", "teacher", "farmer", "singer", "painter", "driver", "baker", "tailor",
        "parrot", "peacock", "sparrow", "penguin", "dolphin", "shark", "whale", "octopus",
        "lotus", "rose", "tulip", "jasmine", "sunflower", "marigold", "orchid", "lily",
        "cricket", "football", "tennis", "hockey", "boxing", "running", "swimming", "dancing",
        "guitar", "piano", "violin", "flute", "drums", "trumpet", "harmony", "melody",
        "planet", "comet", "meteor", "galaxy", "nebula", "orbit", "eclipse", "zenith",
        "canyon", "glacier", "volcano", "waterfall", "lagoon", "meadow", "prairie", "tundra",
        "bamboo", "coconut", "almond", "walnut", "cashew", "peanut", "ginger", "turmeric",
        "saffron", "cardamom", "cinnamon", "pepper", "mustard", "coriander", "mint", "basil",
        "voyage", "compass", "lantern", "beacon", "harbour", "sailor", "captain", "pirate",
        "wizard", "knight", "dragon", "phoenix", "unicorn", "mermaid", "fairy", "giant",
        "velvet", "satin", "denim", "linen", "canvas", "ribbon", "button", "zipper",
        "meadowlark", "firefly", "butterfly", "ladybird", "honeybee", "dragonfly", "cricket", "spider",
        "blanket", "pillow", "curtain", "carpet", "sofa", "wardrobe", "drawer", "shelf",
        "ladder", "hammer", "wrench", "screw", "nail", "rope", "chain", "magnet",
        "battery", "circuit", "sensor", "motor", "turbine", "solar", "lunar", "atomic",
        "meadow", "willow", "cedar", "maple", "birch", "pine", "oak", "teak"
    )
}

/**
 * TOTP (RFC 6238) written from the spec — no dependency.
 * Accepts a raw Base32 secret or a full otpauth:// URI.
 * The secret itself is only ever stored encrypted (see VaultStore).
 */
object Totp {
    data class Config(val secret: String, val digits: Int, val periodSec: Int, val algorithm: String)

    fun parse(raw: String): Config? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.lowercase().startsWith("otpauth://")) {
            val query = text.substringAfter('?', "")
            val params = query.split('&').mapNotNull {
                val parts = it.split('=', limit = 2)
                if (parts.size == 2) parts[0].lowercase() to
                    java.net.URLDecoder.decode(parts[1], "UTF-8") else null
            }.toMap()
            val secret = params["secret"] ?: return null
            return Config(
                secret,
                (params["digits"]?.toIntOrNull() ?: 6).coerceIn(6, 8),
                (params["period"]?.toIntOrNull() ?: 30).coerceIn(15, 120),
                (params["algorithm"] ?: "SHA1").uppercase()
            )
        }
        return Config(text, 6, 30, "SHA1")
    }

    fun isValid(raw: String): Boolean {
        val cfg = parse(raw) ?: return false
        return try { decodeBase32(cfg.secret).isNotEmpty() } catch (e: Exception) { false }
    }

    /** Current code, or null if the secret cannot be decoded. */
    fun code(raw: String, atMillis: Long = System.currentTimeMillis()): String? {
        val cfg = parse(raw) ?: return null
        return try {
            val key = decodeBase32(cfg.secret)
            val counter = (atMillis / 1000L) / cfg.periodSec
            val msg = ByteArray(8)
            var c = counter
            for (i in 7 downTo 0) { msg[i] = (c and 0xFF).toByte(); c = c shr 8 }
            val macName = when (cfg.algorithm) {
                "SHA256" -> "HmacSHA256"
                "SHA512" -> "HmacSHA512"
                else -> "HmacSHA1"
            }
            val mac = Mac.getInstance(macName)
            mac.init(SecretKeySpec(key, macName))
            val hash = mac.doFinal(msg)
            val offset = hash[hash.size - 1].toInt() and 0x0F
            val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)
            val mod = Math.pow(10.0, cfg.digits.toDouble()).toInt()
            (binary % mod).toString().padStart(cfg.digits, '0')
        } catch (e: Exception) { null }
    }

    fun secondsLeft(raw: String, atMillis: Long = System.currentTimeMillis()): Int {
        val period = parse(raw)?.periodSec ?: 30
        return period - ((atMillis / 1000L) % period).toInt()
    }

    private fun decodeBase32(input: String): ByteArray {
        val clean = input.uppercase().replace(" ", "").replace("-", "").trimEnd('=')
        if (clean.isEmpty()) throw IllegalArgumentException("empty secret")
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val out = mutableListOf<Byte>()
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val value = alphabet.indexOf(ch)
            if (value < 0) throw IllegalArgumentException("not base32")
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer shr bits) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }
}

/**
 * Encrypted backup files protected by a user passphrase.
 * PBKDF2-HMAC-SHA256 (210k iterations, random salt) -> AES-256-GCM.
 * Deliberately NOT the KeyStore key: a backup must open on another phone.
 * Zero-dependency, so no Argon2 — the passphrase strength matters.
 */
object BackupCrypto {
    const val MAGIC = "KDDAILY_ENCRYPTED_BACKUP"
    private const val ITERATIONS = 210_000

    fun encrypt(kind: String, plainJson: String, passphrase: String): String {
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt, ITERATIONS),
            GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))
        return JSONObject().apply {
            put("magic", MAGIC)
            put("version", 1)
            put("kind", kind)
            put("kdf", "PBKDF2WithHmacSHA256")
            put("iterations", ITERATIONS)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("data", Base64.encodeToString(ct, Base64.NO_WRAP))
        }.toString(2)
    }

    /** Returns the decrypted JSON text, or null for wrong passphrase / bad file. */
    fun decrypt(fileText: String, passphrase: String): String? = try {
        val o = JSONObject(fileText)
        if (o.optString("magic") != MAGIC) null
        else {
            val salt = Base64.decode(o.optString("salt"), Base64.NO_WRAP)
            val iv = Base64.decode(o.optString("iv"), Base64.NO_WRAP)
            val ct = Base64.decode(o.optString("data"), Base64.NO_WRAP)
            val iterations = o.optInt("iterations", ITERATIONS).coerceIn(10_000, 2_000_000)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt, iterations),
                GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }
    } catch (e: Exception) { null }

    fun kindOf(fileText: String): String? = try {
        val o = JSONObject(fileText)
        if (o.optString("magic") == MAGIC) o.optString("kind") else null
    } catch (e: Exception) { null }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
