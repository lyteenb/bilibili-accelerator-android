package io.github.jh_mmm.biliaccelerator.receiver

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.github.jh_mmm.biliaccelerator.core.IpcSecurity
import io.github.jh_mmm.biliaccelerator.core.StatsManager
import io.github.jh_mmm.biliaccelerator.provider.RewriteReportPayload
import io.github.jh_mmm.biliaccelerator.provider.StatsProvider
import java.util.concurrent.atomic.AtomicBoolean

class StatsReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_RECORD_REWRITE = "io.github.jh_mmm.biliaccelerator.ACTION_RECORD_REWRITE"
        const val ACTION_RECORD_DEBUG_EVENTS = "io.github.jh_mmm.biliaccelerator.ACTION_RECORD_DEBUG_EVENTS"
        const val ACTION_HANDSHAKE = "io.github.jh_mmm.biliaccelerator.ACTION_HANDSHAKE"
        const val EXTRA_REWRITE_RESULT = "extra_rewrite_result"
        const val EXTRA_REWRITE_BATCH_JSON = "extra_rewrite_batch_json"
        const val EXTRA_AUTH_TOKEN = "extra_auth_token"
        const val EXTRA_CLIENT_PACKAGE = "extra_client_package"
        const val EXTRA_CLIENT_VERSION = "extra_client_version"
        const val EXTRA_CLIENT_PROCESS = "extra_client_process"
        const val EXTRA_HOOK_STATUS_JSON = "extra_hook_status_json"

        private const val TAG = "BiliAccelerator-StatsReceiver"
        private val gson = Gson()
        private val debugSettingInitialized = AtomicBoolean(false)

        internal fun isPayloadLegitimate(batchJson: String?, singleJson: String?): Boolean =
            RewriteReportPayload.decode(batchJson, singleJson).isNotEmpty()
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        val action = intent.action
        if (action != ACTION_RECORD_REWRITE && action != ACTION_HANDSHAKE && action != ACTION_RECORD_DEBUG_EVENTS) return
        if (!IpcSecurity.isDirectedToPackage(intent, context)) return

        // Android 14 shares the actual sender; older releases also need a payload MAC.
        val authToken: PendingIntent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { intent.getParcelableExtra(EXTRA_AUTH_TOKEN, PendingIntent::class.java) }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            runCatching { intent.getParcelableExtra<PendingIntent>(EXTRA_AUTH_TOKEN) }.getOrNull()
        }
        val creatorUid = runCatching { authToken?.creatorUid }.getOrNull()
        val creatorPackage = runCatching { authToken?.creatorPackage }.getOrNull()
        val trustedCreator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val sender = sentFromUid
            if (sender < 0 || (creatorUid != null && sender != creatorUid)) null
            else IpcSecurity.resolveTrustedPackage(context, sender, sentFromPackage ?: creatorPackage)
        } else {
            creatorUid?.let { uid ->
                IpcSecurity.resolveTrustedPackage(context, uid, creatorPackage, allowEnrollment = false)
                    ?.takeIf { LegacyReportAuthentication.verify(context, intent, uid, it) }
            }
        }
        if (trustedCreator == null) {
            Log.w(TAG, "拒绝未鉴权广播：creatorPackage=$creatorPackage, creatorUid=$creatorUid")
            return
        }

        StatsManager.ensureInitialized(context)
        if (debugSettingInitialized.compareAndSet(false, true)) {
            io.github.jh_mmm.biliaccelerator.core.DebugEventBuffer.setEnabled(
                StatsProvider.loadConfig(context).enableDebugLogging
            )
        }

        if (action == ACTION_RECORD_DEBUG_EVENTS) {
            io.github.jh_mmm.biliaccelerator.core.DebugEventBuffer.ingestHostEvents(
                intent.getStringExtra(StatsProvider.EXTRA_DEBUG_EVENTS),
                trustedCreator,
                intent.getStringExtra(EXTRA_CLIENT_PROCESS),
                viaBroadcast = true
            )
            return
        }

        // 3. 处理独立握手广播 (ACTION_HANDSHAKE)
        if (action == ACTION_HANDSHAKE) {
            val clientVer = IpcSecurity.sanitizeSingleLine(intent.getStringExtra(EXTRA_CLIENT_VERSION), 64)
            val clientProc = IpcSecurity.sanitizeSingleLine(intent.getStringExtra(EXTRA_CLIENT_PROCESS), 128)

            StatsManager.recordHandshake(
                pkg = trustedCreator,
                version = clientVer,
                process = clientProc,
                context = context
            )

            intent.getStringExtra(EXTRA_HOOK_STATUS_JSON)?.let { hookJson ->
                if (!IpcSecurity.isJsonSizeAllowed(hookJson, IpcSecurity.MAX_HOOK_JSON_CHARS)) {
                    Log.w(TAG, "忽略超限 Hook 状态 JSON")
                    return@let
                }
                try {
                    val mapType = object : TypeToken<Map<String, String?>>() {}.type
                    val rawHookMap: Map<String, String?> = gson.fromJson(hookJson, mapType)
                    val sanitizedMap = rawHookMap.entries
                        .take(50)
                        .filter { it.key.isNotBlank() && it.value != null }
                        .associate { entry ->
                            (IpcSecurity.sanitizeSingleLine(entry.key, 64) ?: "") to
                                (IpcSecurity.sanitizeSingleLine(entry.value, 256) ?: "")
                        }
                        .filterKeys { it.isNotEmpty() }
                    StatsManager.recordHookStatus(sanitizedMap, context)
                } catch (_: Exception) {}
            }
            Log.i(TAG, "通过 Broadcast 成功记录宿主握手心跳: pkg=$trustedCreator ver=$clientVer proc=$clientProc")
            return
        }

        val results = RewriteReportPayload.decode(
            intent.getStringExtra(EXTRA_REWRITE_BATCH_JSON),
            intent.getStringExtra(EXTRA_REWRITE_RESULT)
        )
        if (results.isEmpty()) {
            Log.w(TAG, "拒绝无有效条目的统计广播")
            return
        }

        val reportProc = IpcSecurity.sanitizeSingleLine(intent.getStringExtra(EXTRA_CLIENT_PROCESS), 128)
        StatsManager.recordRequests(results, context)
        StatsManager.recordHeartbeat(context)
        StatsManager.recordHandshake(pkg = trustedCreator, version = null, process = reportProc, context = context)
        Log.i(TAG, "通过 Broadcast 成功记录重定向 (${results.size} 条)")
    }
}
