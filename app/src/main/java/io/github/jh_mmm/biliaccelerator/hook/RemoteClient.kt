package io.github.jh_mmm.biliaccelerator.hook

import android.app.PendingIntent
import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.os.Build
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParser
import io.github.jh_mmm.biliaccelerator.btr.BtrLocalProxyServer
import io.github.jh_mmm.biliaccelerator.core.AcceleratorConfig
import io.github.jh_mmm.biliaccelerator.core.BiliAcceleratorCore
import io.github.jh_mmm.biliaccelerator.core.IpcSecurity
import io.github.jh_mmm.biliaccelerator.core.DebugEvent
import io.github.jh_mmm.biliaccelerator.core.DebugEventBuffer
import io.github.jh_mmm.biliaccelerator.core.DebugHostBatch
import io.github.jh_mmm.biliaccelerator.core.DebugHostQueue
import io.github.jh_mmm.biliaccelerator.core.DebugSendOutcome
import io.github.jh_mmm.biliaccelerator.core.RewriteResult
import io.github.jh_mmm.biliaccelerator.provider.StatsProvider
import io.github.jh_mmm.biliaccelerator.receiver.StatsReceiver
import io.github.jh_mmm.biliaccelerator.receiver.LegacyReportAuthentication
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object RemoteClient {

    private const val TAG = "BiliAccelerator-Remote"
    private const val TARGET_PREFS_NAME = "bili_accelerator_target_cache"
    private const val KEY_CACHED_CONFIG = "cached_config_json"
    private const val KEY_CONFIG_VERIFIED_AT = "config_verified_at"
    private const val KEY_LEGACY_REPORT_KEY = "legacy_report_key"

    private val gson = Gson()
    private val configExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RemoteClient-ConfigWorker").apply { isDaemon = true }
    }
    // Expiration must still run if a Provider call is stuck on the config worker.
    private val configExpiryExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RemoteClient-ConfigExpiry").apply { isDaemon = true }
    }
    private val reportScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RemoteClient-ReportWorker").apply { isDaemon = true }
    }

    // Fail closed until a real cached/provider configuration is available.
    // This prevents a temporarily unreachable Provider from silently turning
    // on host rewriting or BTR with hard-coded defaults.
    private val disabledConfig = AcceleratorConfig(enabled = false)
    @Volatile
    private var cachedConfig: AcceleratorConfig = disabledConfig
    @Volatile
    private var hasResolvedConfig = false
    private val configRefresh = ConfigRefreshState()
    private val configObserverRegistered = AtomicBoolean(false)
    private val initialHandshakeScheduled = AtomicBoolean(false)
    private val handshakeQueued = AtomicBoolean(false)
    private val configCacheNanos = TimeUnit.SECONDS.toNanos(30)
    private val configRetryNanos = TimeUnit.SECONDS.toNanos(5)
    private val configGraceNanos = TimeUnit.MINUTES.toNanos(2)
    private val debugLeaseNanos = TimeUnit.SECONDS.toNanos(40)
    private var scheduledRefresh: ScheduledFuture<*>? = null
    private var debugExpiry: ScheduledFuture<*>? = null
    private var configExpiry: ScheduledFuture<*>? = null
    private var loadedLocalConfig = false
    @Volatile private var configValidUntil: Long? = null
    @Volatile private var legacyReportKey: String? = null

    private val pendingBatch = ArrayDeque<RewriteResult>()
    private const val BATCH_MAX_SIZE = 50
    private const val MAX_PENDING_BATCH = 200
    private const val FLUSH_INTERVAL_MS = 1500L
    private const val BROADCAST_INTERVAL_MS = 1000L
    private val flushLock = Any()
    private var reportFlushScheduled = false
    private var lastRewriteBroadcastNanos: Long? = null
    private val pendingDebug = DebugHostQueue()
    private val debugScheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "RemoteClient-DebugWorker").apply { isDaemon = true }
    }
    private var debugFlushScheduled = false
    private const val DEBUG_FLUSH_INTERVAL_MS = 750L

    @Volatile
    private var appContext: Context? = null

    fun setAppContext(context: Context) {
        val app = try {
            context.applicationContext ?: context
        } catch (_: Throwable) {
            context
        }
        appContext = app
        DebugEventBuffer.setForwarder(::queueDebugEvent)

        requestConfig(app)
        if (initialHandshakeScheduled.compareAndSet(false, true)) sendHandshakeAsync(app)
    }

    fun getContext(): Context? {
        appContext?.let { return it }
        return try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentAppMethod = activityThreadClass.getMethod("currentApplication")
            val app = currentAppMethod.invoke(null) as? Context
            if (app != null) {
                setAppContext(app)
                app
            } else null
        } catch (t: Throwable) {
            Log.d(TAG, "getContext via ActivityThread failed: ${t.message}")
            null
        }
    }

    private fun loadConfigFromLocalCache(context: Context) {
        try {
            val sp = context.getSharedPreferences(TARGET_PREFS_NAME, Context.MODE_PRIVATE)
            legacyReportKey = sp.getString(KEY_LEGACY_REPORT_KEY, null)
            val json = sp.getString(KEY_CACHED_CONFIG, null)
            val verifiedAt = sp.getLong(KEY_CONFIG_VERIFIED_AT, 0L)
            val age = System.currentTimeMillis() - verifiedAt
            val grace = TimeUnit.NANOSECONDS.toMillis(configGraceNanos)
            if (verifiedAt == 0L || age !in 0 until grace) return
            if (!json.isNullOrEmpty()) {
                val saved = parseConfigJson(json)
                if (saved != null) {
                    synchronized(configRefresh) {
                        if (!hasResolvedConfig) {
                            cachedConfig = saved.copy(
                                enableDebugLogging = false,
                                mcdnStrategy = BiliAcceleratorCore.normalizeMcdnStrategy(saved.mcdnStrategy),
                                customCdnPool = BiliAcceleratorCore.normalizeCustomCdnPool(
                                    saved.customCdnPool, BiliAcceleratorCore.resolveProxyHost(saved)
                                )
                            )
                            hasResolvedConfig = true
                            scheduleConfigExpiry(context, TimeUnit.MILLISECONDS.toNanos(grace - age))
                            Log.i(TAG, "Loaded cached config from local target app storage: targetHost=${saved.targetHost}")
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to load local cached config: ${t.message}")
        }
    }

    internal fun parseConfigJson(json: String): AcceleratorConfig? {
        val obj = runCatching { JsonParser.parseString(json) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
        val parsed = gson.fromJson(json, AcceleratorConfig::class.java) ?: return null
        return if (obj != null && !obj.has("allowDrmTechTypeOne")) {
            parsed.copy(allowDrmTechTypeOne = true)
        } else parsed
    }

    private fun saveConfigToLocalCache(context: Context, config: AcceleratorConfig) {
        try {
            val sp = context.getSharedPreferences(TARGET_PREFS_NAME, Context.MODE_PRIVATE)
            sp.edit()
                .putString(KEY_CACHED_CONFIG, gson.toJson(config))
                .putLong(KEY_CONFIG_VERIFIED_AT, System.currentTimeMillis())
                .apply()
        } catch (_: Throwable) {}
    }

    val isConfigResolved: Boolean
        get() = hasResolvedConfig

    fun fetchConfig(): AcceleratorConfig {
        if (!configRefresh.isFresh(System.nanoTime())) {
            getContext()?.let(::requestConfig)
        }
        return currentConfig()
    }

    private fun currentConfig(): AcceleratorConfig {
        val snapshot = cachedConfig
        return if (configValidUntil?.let { System.nanoTime() - it < 0L } == true) snapshot
        else disabledConfig
    }

    private fun applyResolvedConfig(context: Context, config: AcceleratorConfig) {
        cachedConfig = config
        hasResolvedConfig = true
        scheduleConfigExpiry(context, configGraceNanos)
        debugExpiry?.cancel(false)
        applyDebugLogging(config.enableDebugLogging)
        if (config.enableDebugLogging) {
            val deadline = configValidUntil
            debugExpiry = configExpiryExecutor.schedule({
                synchronized(configRefresh) {
                    if (configValidUntil == deadline) applyDebugLogging(false)
                }
            }, debugLeaseNanos, TimeUnit.NANOSECONDS)
        }
        saveConfigToLocalCache(context, config)
        updateProxyStatus(context, config)
    }

    private fun scheduleConfigExpiry(context: Context, delayNanos: Long) {
        val deadline = System.nanoTime() + delayNanos
        configValidUntil = deadline
        configExpiry?.cancel(false)
        configExpiry = configExpiryExecutor.schedule({
            synchronized(configRefresh) {
                if (configValidUntil == deadline) {
                    cachedConfig = cachedConfig.copy(enabled = false, enableDebugLogging = false)
                    applyDebugLogging(false)
                    updateProxyStatus(context, cachedConfig)
                }
            }
        }, delayNanos, TimeUnit.NANOSECONDS)
    }

    private fun updateProxyStatus(context: Context, config: AcceleratorConfig) {
        val process = resolveProcessName(context) ?: context.packageName
        val status = if (config.enabled && config.enableBtr) {
            val port = ensureBtrProxyPort(updateOptions = true)
            if (port > 0) "127.0.0.1:$port" else "start_failed"
        } else {
            BtrLocalProxyServer.stop()
            "disabled"
        }
        val key = "btr_proxy_$process"
        if (HookStatusTracker.getSnapshot()[key] != status) {
            HookStatusTracker.recordStatus(key, status)
            if (initialHandshakeScheduled.get()) sendHandshakeAsync(context)
        }
    }

    // Configuration publication and proxy starts share the same lock.
    internal fun ensureBtrProxyPort(updateOptions: Boolean = false): Int = synchronized(configRefresh) {
        val current = currentConfig()
        if (!current.enabled || !current.enableBtr) return@synchronized 0
        if (updateOptions || !BtrLocalProxyServer.isStarted) {
            BtrLocalProxyServer.start(
                concurrency = current.btrConcurrency,
                chunkSizeKb = current.btrChunkSizeKb,
                autoConcurrency = current.btrAutoConcurrency,
                autoChunkSize = current.btrAutoChunkSize
            )
        }
        BtrLocalProxyServer.port
    }

    private fun fetchConfigDirect(context: Context): AcceleratorConfig? {
        return try {
            val response = context.contentResolver.call(
                StatsProvider.CONTENT_URI,
                StatsProvider.METHOD_GET_CONFIG,
                null,
                null
            )
            val json = response?.getString(StatsProvider.EXTRA_CONFIG_JSON)
            response?.getString(StatsProvider.EXTRA_LEGACY_REPORT_KEY)?.takeIf { it != legacyReportKey }?.let { key ->
                legacyReportKey = key
                context.getSharedPreferences(TARGET_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_LEGACY_REPORT_KEY, key).apply()
            }
            if (!json.isNullOrEmpty()) {
                parseConfigJson(json)?.let { loaded ->
                    loaded.copy(mcdnStrategy = BiliAcceleratorCore.normalizeMcdnStrategy(loaded.mcdnStrategy))
                }
            } else null
        } catch (t: Throwable) {
            Log.d(TAG, "Direct config fetch failed: ${t.message}")
            null
        }
    }

    private fun registerConfigObserver(context: Context) {
        if (!configObserverRegistered.compareAndSet(false, true)) return
        try {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    configRefresh.invalidate()
                    requestConfig(context)
                }
            }
            context.contentResolver.registerContentObserver(StatsProvider.CONTENT_URI, true, observer)
        } catch (e: Throwable) {
            configObserverRegistered.set(false)
            Log.w(TAG, "Failed to register config observer", e)
        }
    }

    private fun requestConfig(context: Context) {
        synchronized(configRefresh) {
            if (configRefresh.isFresh(System.nanoTime())) return
            val revision = configRefresh.begin() ?: return
            scheduledRefresh?.cancel(false)
            configExecutor.execute {
                registerConfigObserver(context)
                if (!loadedLocalConfig) {
                    loadedLocalConfig = true
                    loadConfigFromLocalCache(context)
                }
                readConfig(context, revision)
            }
        }
    }

    private fun readConfig(context: Context, revision: Long) {
        var retryAfter = configRetryNanos
        try {
            val config = fetchConfigDirect(context)
            if (config != null) {
                configRefresh.publish(revision, System.nanoTime() + configCacheNanos) {
                    applyResolvedConfig(context, config)
                }
                retryAfter = configCacheNanos
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Config refresh failed: ${t.message}")
        } finally {
            synchronized(configRefresh) {
                if (retryAfter == configRetryNanos) {
                    configRefresh.publish(revision, System.nanoTime() + retryAfter) {
                        applyDebugLogging(false)
                    }
                }
                if (configRefresh.finish(revision)) {
                    requestConfig(context)
                } else {
                    // The cache timestamp is sampled slightly later than the successful read.
                    scheduledRefresh = configExecutor.schedule({
                        requestConfig(context)
                    }, retryAfter + TimeUnit.MILLISECONDS.toNanos(10), TimeUnit.NANOSECONDS)
                }
            }
        }
    }

    fun sendHandshakeAsync(context: Context) {
        if (!handshakeQueued.compareAndSet(false, true)) return
        configExecutor.execute {
            handshakeQueued.set(false)
            sendHandshakeDirect(context)
        }
    }

    internal fun resolveProcessName(context: Context? = null): String? {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            runCatching { android.app.Application.getProcessName() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
        }
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val method = activityThreadClass.getDeclaredMethod("currentProcessName")
            method.isAccessible = true
            (method.invoke(null) as? String)?.takeIf { it.isNotBlank() }
        }.getOrNull()?.let { return it }
        return context?.packageName
    }

    private fun sendHandshakeDirect(context: Context) {
        val pkgName = context.packageName
        val procName = resolveProcessName(context) ?: pkgName
        if (!ProcessFilter.isRelevantProcess(pkgName, procName)) {
            return
        }
        val pm = context.packageManager
        val pInfo = runCatching { pm.getPackageInfo(pkgName, 0) }.getOrNull()
        val verName = pInfo?.versionName ?: "unknown"
        val hookSnapshotJson = gson.toJson(HookStatusTracker.getSnapshot())
        var handshakeOk = false

        // 1. 优先尝试 ContentProvider 握手
        try {
            val extras = Bundle().apply {
                putString(StatsProvider.EXTRA_CLIENT_PACKAGE, pkgName)
                putString(StatsProvider.EXTRA_CLIENT_VERSION, verName)
                putString(StatsProvider.EXTRA_CLIENT_PROCESS, procName)
                putString(StatsProvider.EXTRA_HOOK_STATUS_JSON, hookSnapshotJson)
            }
            val res = context.contentResolver.call(
                StatsProvider.CONTENT_URI,
                StatsProvider.METHOD_HANDSHAKE,
                null,
                extras
            )
            if (res?.getBoolean(StatsProvider.EXTRA_SUCCESS) == true) {
                handshakeOk = true
                Log.i(TAG, "Successfully sent handshake to module provider from $pkgName ($procName, v$verName)")
            }
        } catch (t: Throwable) {
            Log.d(TAG, "sendHandshakeDirect via provider failed: ${t.message}")
        }

        // 2. 兜底通道：若 Provider 不可达（如高版本 Android 包可见性拦截），发送握手显式广播
        if (!handshakeOk) {
            try {
                val authToken = broadcastAuthToken(context)

                val intent = Intent(StatsReceiver.ACTION_HANDSHAKE).apply {
                    setPackage(BiliAcceleratorCore.MODULE_PACKAGE)
                    addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    putExtra(StatsReceiver.EXTRA_CLIENT_PACKAGE, pkgName)
                    putExtra(StatsReceiver.EXTRA_CLIENT_VERSION, verName)
                    putExtra(StatsReceiver.EXTRA_CLIENT_PROCESS, procName)
                    putExtra(StatsReceiver.EXTRA_HOOK_STATUS_JSON, hookSnapshotJson)
                    putExtra(StatsReceiver.EXTRA_AUTH_TOKEN, authToken)
                }
                if (sendReportBroadcast(context, intent)) {
                    Log.i(TAG, "Successfully sent handshake to module via broadcast fallback from $pkgName ($procName, v$verName)")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "sendHandshakeDirect via broadcast failed: ${t.message}")
            }
        }
    }

    private fun broadcastAuthToken(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent().setPackage(context.packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun sendReportBroadcast(context: Context, intent: Intent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val options = BroadcastOptions.makeBasic().apply { setShareIdentityEnabled(true) }.toBundle()
            context.sendOrderedBroadcast(intent, null, options, null, null, 0, null, null)
        } else {
            val key = legacyReportKey ?: return false
            LegacyReportAuthentication.sign(intent, key, context.packageName)
            context.sendBroadcast(intent)
        }
        return true
    }

    private fun applyDebugLogging(enabled: Boolean) {
        DebugEventBuffer.setEnabled(enabled)
        if (!enabled) synchronized(pendingDebug) {
            if (!DebugEventBuffer.isEnabled) pendingDebug.reset()
        }
    }

    private fun queueDebugEvent(event: DebugEvent) {
        synchronized(pendingDebug) {
            if (!DebugEventBuffer.isCurrentCapture(event.captureId)) return
            pendingDebug.offer(event)
            if (!debugFlushScheduled) {
                debugFlushScheduled = true
                debugScheduler.schedule(::flushDebugEvents, DEBUG_FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun flushDebugEvents() {
        val batch = synchronized(pendingDebug) {
            if (!DebugEventBuffer.isEnabled) pendingDebug.reset()
            pendingDebug.batch(DebugEventBuffer.IPC_BATCH_SIZE)
        }
        try {
            val context = appContext ?: return
            if (batch == null || !DebugEventBuffer.isCurrentCapture(batch.captureId)) return
            val outcome = sendDebugBatch(context, batch)
            synchronized(pendingDebug) {
                if (DebugEventBuffer.isCurrentCapture(batch.captureId)) pendingDebug.sent(batch, outcome)
            }
        } finally {
            synchronized(pendingDebug) {
                debugFlushScheduled = pendingDebug.hasEvents
                if (debugFlushScheduled) {
                    debugScheduler.schedule(::flushDebugEvents, DEBUG_FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    private fun sendDebugBatch(context: Context, batch: DebugHostBatch): DebugSendOutcome {
        val json = DebugEventBuffer.encodeHostEvents(batch)
        val process = resolveProcessName(context)
        val response = runCatching {
            val extras = Bundle().apply {
                putString(StatsProvider.EXTRA_DEBUG_EVENTS, json)
                putString(StatsProvider.EXTRA_CLIENT_PROCESS, process)
            }
            context.contentResolver.call(StatsProvider.CONTENT_URI, StatsProvider.METHOD_RECORD_DEBUG_EVENTS, null, extras)
        }.getOrNull()
        if (response?.getBoolean(StatsProvider.EXTRA_SUCCESS) == true) return DebugSendOutcome.ACCEPTED
        if (response?.containsKey(StatsProvider.EXTRA_DEBUG_RESULT) == true) return DebugSendOutcome.REJECTED
        if (!DebugEventBuffer.isCurrentCapture(batch.captureId)) return DebugSendOutcome.FAILED
        return runCatching {
            val intent = Intent(StatsReceiver.ACTION_RECORD_DEBUG_EVENTS).apply {
                setPackage(BiliAcceleratorCore.MODULE_PACKAGE)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra(StatsProvider.EXTRA_DEBUG_EVENTS, json)
                putExtra(StatsProvider.EXTRA_CLIENT_PROCESS, process)
                putExtra(StatsReceiver.EXTRA_AUTH_TOKEN, broadcastAuthToken(context))
            }
            if (sendReportBroadcast(context, intent)) DebugSendOutcome.BROADCAST_SUBMITTED
            else DebugSendOutcome.REJECTED
        }.getOrDefault(DebugSendOutcome.FAILED)
    }

    fun notifyRewrite(result: RewriteResult) {
        val sanitized = sanitizeForIpc(result)
        synchronized(flushLock) {
            if (pendingBatch.size == MAX_PENDING_BATCH) pendingBatch.removeFirst()
            pendingBatch.addLast(sanitized)
            if (!reportFlushScheduled) {
                reportFlushScheduled = true
                reportScheduler.schedule(::flushBatch, FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    internal fun sanitizeForIpc(result: RewriteResult): RewriteResult {
        val segKey = result.segmentKey.ifBlank {
            BiliAcceleratorCore.parseUri(result.originalUrl)?.let { BiliAcceleratorCore.extractSegmentKey(it.path) } ?: ""
        }
        return RewriteResult(
            changed = result.changed,
            originalUrl = "",
            finalUrl = "",
            originalHost = IpcSecurity.sanitizeSingleLine(result.originalHost, 128) ?: "",
            targetHost = IpcSecurity.sanitizeSingleLine(result.targetHost, 128) ?: "",
            reason = IpcSecurity.sanitizeSingleLine(result.reason, 128) ?: "unknown",
            isPcdn = result.isPcdn,
            isMcdn = result.isMcdn,
            segmentKey = IpcSecurity.sanitizeSingleLine(segKey, 96) ?: "",
            isBtr = result.isBtr,
            btrChunks = result.btrChunks.coerceIn(0, 1_000_000),
            btrBytes = result.btrBytes.coerceIn(0L, 1L shl 40),
            btrConcurrency = result.btrConcurrency.coerceIn(0, 64),
            btrCdnCount = result.btrCdnCount.coerceIn(0, 64),
            btrAvgLatencyMs = result.btrAvgLatencyMs.coerceIn(0L, 600_000L)
        )
    }

    private fun flushBatch() {
        val batch = synchronized(flushLock) {
            List(minOf(BATCH_MAX_SIZE, pendingBatch.size)) { pendingBatch.removeFirst() }
        }
        var retryDelay = 0L
        try {
            if (batch.isNotEmpty()) retryDelay = reportRewriteBatch(batch)
        } finally {
            synchronized(flushLock) {
                if (retryDelay > 0L) {
                    val retryCount = minOf(batch.size, MAX_PENDING_BATCH - pendingBatch.size)
                    for (index in batch.lastIndex downTo batch.size - retryCount) {
                        pendingBatch.addFirst(batch[index])
                    }
                }
                if (pendingBatch.isEmpty()) {
                    reportFlushScheduled = false
                } else {
                    reportScheduler.schedule(::flushBatch, retryDelay, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    private fun reportRewriteBatch(batch: List<RewriteResult>): Long {
        val context = getContext()
        if (context == null) {
            Log.w(TAG, "统计批量上报跳过：目标进程 Context 为空 (丢弃 ${batch.size} 条)")
            return 0L
        }

        val json = gson.toJson(batch)
        var reported = false

        // 1. 优先尝试 ContentProvider 批量 IPC
        try {
            val extras = Bundle().apply {
                putString(StatsProvider.EXTRA_REWRITE_BATCH_JSON, json)
            }
            val response = context.contentResolver.call(
                StatsProvider.CONTENT_URI,
                StatsProvider.METHOD_RECORD_BATCH_REWRITE,
                null,
                extras
            )
            if (response?.getBoolean(StatsProvider.EXTRA_SUCCESS) == true) {
                reported = true
                Log.i(TAG, "[Provider] 批量上报成功 (${batch.size} 条重定向)")
            }
        } catch (t: Throwable) {
            Log.d(TAG, "[Provider] 暂不可达: ${t.javaClass.simpleName} (${t.message})")
        }

        if (reported) return 0L

        // Limit the authenticated broadcast fallback independently of Provider delivery.
        val now = System.nanoTime()
        val elapsed = lastRewriteBroadcastNanos?.let { TimeUnit.NANOSECONDS.toMillis(now - it) }
        if (elapsed != null && elapsed < BROADCAST_INTERVAL_MS) {
            return BROADCAST_INTERVAL_MS - elapsed
        }

        lastRewriteBroadcastNanos = now
        try {
            val authToken = broadcastAuthToken(context)
            val procName = resolveProcessName(context) ?: context.packageName
            val intent = Intent(StatsReceiver.ACTION_RECORD_REWRITE).apply {
                setPackage(BiliAcceleratorCore.MODULE_PACKAGE)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra(StatsReceiver.EXTRA_REWRITE_BATCH_JSON, json)
                putExtra(StatsReceiver.EXTRA_AUTH_TOKEN, authToken)
                putExtra(StatsReceiver.EXTRA_CLIENT_PACKAGE, context.packageName)
                putExtra(StatsReceiver.EXTRA_CLIENT_PROCESS, procName)
            }
            if (sendReportBroadcast(context, intent)) {
                Log.i(TAG, "[Broadcast] 备用通道批量发送成功 (${batch.size} 条重定向)")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "[Broadcast] 发送异常: $t")
        }
        return 0L
    }
}
