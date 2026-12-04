package io.github.jh_mmm.biliaccelerator.receiver

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.jh_mmm.biliaccelerator.core.IpcSecurity
import io.github.jh_mmm.biliaccelerator.provider.StatsProvider
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Authenticates legacy broadcast payloads with a key issued over Binder. */
internal object LegacyReportAuthentication {
    private const val PREFS = "legacy_report_keys"
    private const val EXTRA_TIME = "report_sent_at"
    private const val EXTRA_NONCE = "report_nonce"
    private const val EXTRA_MAC = "report_mac"
    private const val MAX_AGE_MS = 30_000L
    private const val MAX_RECENT_REPORTS = 4096
    private val noncePattern = Regex("[0-9a-f-]{36}")
    private val fields = listOf(
        StatsReceiver.EXTRA_REWRITE_BATCH_JSON,
        StatsReceiver.EXTRA_REWRITE_RESULT,
        StatsProvider.EXTRA_DEBUG_EVENTS,
        StatsReceiver.EXTRA_CLIENT_VERSION,
        StatsReceiver.EXTRA_CLIENT_PROCESS,
        StatsReceiver.EXTRA_HOOK_STATUS_JSON
    )
    private val received = LinkedHashMap<String, Long>()

    @Synchronized
    fun issueKey(context: Context, uid: Int, packageName: String): String {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val name = "$uid:$packageName"
        return preferences.getString(name, null) ?: Base64.getEncoder()
            .encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
            .also { preferences.edit().putString(name, it).apply() }
    }

    fun sign(intent: Intent, key: String, packageName: String) {
        val sent = SystemClock.elapsedRealtime()
        val nonce = UUID.randomUUID().toString()
        val mac = calculate(intent, key, packageName, sent, nonce)
        intent.putExtra(EXTRA_TIME, sent)
        intent.putExtra(EXTRA_NONCE, nonce)
        intent.putExtra(EXTRA_MAC, mac)
    }

    fun verify(context: Context, intent: Intent, uid: Int, packageName: String): Boolean = runCatching {
        val now = SystemClock.elapsedRealtime()
        val sent = intent.getLongExtra(EXTRA_TIME, -1L)
        val nonce = intent.getStringExtra(EXTRA_NONCE)?.takeIf(noncePattern::matches) ?: return false
        val supplied = intent.getByteArrayExtra(EXTRA_MAC)?.takeIf { it.size == 32 } ?: return false
        if (sent < 0L || now - sent !in 0..MAX_AGE_MS) return false
        val key = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("$uid:$packageName", null) ?: return false
        val expected = calculate(intent, key, packageName, sent, nonce)
        if (!MessageDigest.isEqual(supplied, expected)) return false
        acceptOnce("$uid:$nonce", now, sent)
    }.getOrDefault(false)

    @Synchronized
    private fun acceptOnce(nonce: String, now: Long, sent: Long): Boolean {
        received.entries.removeAll { now - it.value > MAX_AGE_MS }
        if (received.size >= MAX_RECENT_REPORTS || received.containsKey(nonce)) return false
        received[nonce] = sent
        return true
    }

    private fun calculate(intent: Intent, key: String, packageName: String, sent: Long, nonce: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Base64.getDecoder().decode(key), "HmacSHA256"))
        val length = ByteBuffer.allocate(Int.SIZE_BYTES)
        fun add(value: String?) {
            require(IpcSecurity.isJsonSizeAllowed(value))
            val bytes = value?.toByteArray(Charsets.UTF_8)
            length.clear()
            mac.update(length.putInt(bytes?.size ?: -1).array())
            if (bytes != null) mac.update(bytes)
        }
        add(packageName)
        add(intent.action)
        add(sent.toString())
        add(nonce)
        for (field in fields) add(intent.getStringExtra(field))
        return mac.doFinal()
    }
}
