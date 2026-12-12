package io.github.jh_mmm.biliaccelerator.core

import android.net.Uri
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.jh_mmm.biliaccelerator.BuildConfig
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

data class RewriteResult(
    val changed: Boolean,
    val originalUrl: String,
    val finalUrl: String,
    val originalHost: String,
    val targetHost: String,
    val reason: String,
    val isPcdn: Boolean,
    val isMcdn: Boolean,
    val segmentKey: String = "",
    val isBtr: Boolean = false,
    val btrChunks: Int = 0,
    val btrBytes: Long = 0L,
    val btrConcurrency: Int = 0,
    val btrCdnCount: Int = 0,
    val btrAvgLatencyMs: Long = 0L
)

data class AcceleratorConfig(
    val enabled: Boolean = true,
    val targetHost: String = "upos-sz-mirrorcos.bilivideo.com",
    val proxyHost: String = "proxy-tf-all-ws.bilivideo.com",
    val blockPcdn: Boolean = true,
    val proxyMcdn: Boolean = true,
    val mcdnStrategy: String = "proxy-all", // proxy-all | proxy-v1
    val forceUpos: Boolean = false,
    val rewriteAkamai: Boolean = false,
    val portHeuristic: Boolean = true,
    val enableMossHook: Boolean = false,
    val enableBtr: Boolean = true,
    val btrAutoConcurrency: Boolean = true,
    val btrConcurrency: Int = 6,
    val btrAutoChunkSize: Boolean = true,
    val btrChunkSizeKb: Int = 512,
    val customCdnPool: List<String> = emptyList(),
    val btrCdnPoolSize: Int = 8,
    val enableEpisodeAcceleration: Boolean = true,
    val allowDrmTechTypeOne: Boolean = true,
    val enableDebugLogging: Boolean = false
)

object BiliAcceleratorCore {

    const val SAFE_FALLBACK_REASON = "safe-fallback"

    val MODULE_PACKAGE: String = BuildConfig.APPLICATION_ID

    val TARGET_PACKAGES = setOf(
        "tv.danmaku.bili",
        "com.bilibili.app.in",
        "com.bstar.intl",
        "tv.danmaku.bilipr",
        "tv.danmaku.bilibilihd",
        "com.bilibili.app.blue",
        "com.bilibili.studio",
        "com.bilibili.comic"
    )

    private val PACKAGE_NAME_REGEX = Regex("""^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$""")

    fun isTargetPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val p = packageName.trim().lowercase()
        if (!PACKAGE_NAME_REGEX.matches(p)) return false
        if (TARGET_PACKAGES.contains(p)) return true
        return p.startsWith("tv.danmaku.bili.") ||
                p.startsWith("com.bilibili.") ||
                p.startsWith("com.bstar.")
    }

    /**
     * IPC is stricter than injection scope: only an explicit set of supported
     * Bilibili packages may read configuration or submit statistics. Keeping
     * known variants here avoids reintroducing the old arbitrary-prefix trust
     * while preserving the tablet and Bstar variant paths.
     */
    val TRUSTED_IPC_PACKAGES: Set<String> = TARGET_PACKAGES + setOf(
        "tv.danmaku.bili.pad",
        "com.bstar.intl.play"
    )

    fun isTrustedIpcPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val p = packageName.trim().lowercase()
        return PACKAGE_NAME_REGEX.matches(p) && TRUSTED_IPC_PACKAGES.contains(p)
    }

    val MAINLAND_CANDIDATE_POOL = listOf(
        "upos-sz-mirrorcos.bilivideo.com",
        "upos-sz-mirrorcoso1.bilivideo.com",
        "upos-sz-mirrorali.bilivideo.com",
        "upos-sz-mirrorhw.bilivideo.com",
        "upos-sz-mirrorbos.bilivideo.com",
        "upos-sz-mirror08c.bilivideo.com",
        "upos-sz-mirrorbd.bilivideo.com",
        "upos-tf-all-hw.bilivideo.com",
        "upos-tf-all-tx.bilivideo.com",
        "upos-sz-mirrorcosov.bilivideo.com",
        "upos-sz-mirroraliov.bilivideo.com",
        "upos-sz-mirrorhwov.bilivideo.com"
    )

    val OVERSEAS_CANDIDATE_POOL = listOf(
        "upos-sz-mirrorcosov.bilivideo.com",
        "upos-sz-mirroraliov.bilivideo.com",
        "upos-sz-mirrorhwov.bilivideo.com",
        "cn-hk-eq-01-01.bilivideo.com",
        "cn-hk-eq-01-03.bilivideo.com",
        "upos-sz-mirrorcos.bilivideo.com",
        "upos-sz-mirrorali.bilivideo.com",
        "upos-sz-mirrorhw.bilivideo.com",
        "upos-tf-all-hw.bilivideo.com",
        "upos-tf-all-tx.bilivideo.com"
    )

    val CANDIDATE_POOL = MAINLAND_CANDIDATE_POOL
    val DEFAULT_CDN_POOL = CANDIDATE_POOL

    val OFFICIAL_RELAY_HOSTS = listOf(
        "proxy-tf-all-ws.bilivideo.com",
        "proxy-tf-all-tx.bilivideo.com",
        "proxy-tf-all-hw.bilivideo.com"
    )

    /**
     * 按设备时区选择默认节点池，具体媒体优先按 Host 分区
     */
    fun isOverseasEnvironment(): Boolean {
        return try {
            val tzId = java.util.TimeZone.getDefault().id.lowercase()
            val isMainlandTz = tzId.contains("shanghai") || tzId.contains("chongqing") ||
                    tzId.contains("harbin") || tzId.contains("urumqi") || tzId == "prc" || tzId == "cst"
            !isMainlandTz
        } catch (_: Throwable) {
            false
        }
    }

    fun defaultTargetHost(): String {
        return if (isOverseasEnvironment()) OVERSEAS_CANDIDATE_POOL.first() else MAINLAND_CANDIDATE_POOL.first()
    }

    internal fun isLiveHost(host: String): Boolean =
        host.contains("gotcha", ignoreCase = true) || host.contains("live-play", ignoreCase = true) ||
            host.equals("live.bilibili.com", ignoreCase = true) || host.endsWith(".live.bilibili.com", ignoreCase = true)

    internal fun isUnsuitableMirrorHost(host: String, proxyHost: String?): Boolean =
        isLiveHost(host) || isKnownP2pHost(host) || isMcdnHost(host) || host.startsWith("proxy-") ||
            host == proxyHost || host.contains("-bcache-") || host.contains(".bcache.")

    internal fun normalizeCustomCdnPool(hosts: List<String?>?, proxyHost: String?): List<String> =
        hosts.orEmpty().asSequence().mapNotNull { raw ->
            val input = raw?.trim() ?: return@mapNotNull null
            if (input.startsWith("http://", ignoreCase = true) || '@' in input) return@mapNotNull null
            val host = cleanHost(input).lowercase().removeSuffix(":443")
            host.takeIf {
                ':' !in it && isValidHost(it) && isBiliCdnHost(it) && !isAkamaiHost(it) &&
                    !isUnsuitableMirrorHost(it, proxyHost)
            }
        }.distinct().take(32).toList()

    fun getEffectiveCdnPool(config: AcceleratorConfig): List<String> {
        val userList = if (config.customCdnPool.isNullOrEmpty()) emptyList() else {
            normalizeCustomCdnPool(config.customCdnPool, resolveProxyHost(config))
        }
        val basePool = if (userList.isNotEmpty()) userList else {
            if (isOverseasEnvironment()) OVERSEAS_CANDIDATE_POOL else MAINLAND_CANDIDATE_POOL
        }
        val poolSize = config.btrCdnPoolSize.coerceIn(1, 32)
        return basePool.take(poolSize)
    }

    private val HOSTNAME_REGEX = Regex("""^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)+(:[0-9]{1,5})?$""")
    private val MEDIA_PATH_REGEX = Regex("""\.(m4s|mp4|flv|m3u8)(?:$|[?#])""", RegexOption.IGNORE_CASE)
    private val IPV6_GROUP_REGEX = Regex("""^[0-9a-fA-F]{1,4}$""")

    fun isIpAddress(rawHost: String): Boolean {
        var h = cleanHost(rawHost).lowercase()
        if (h.startsWith("[")) {
            val closeBracket = h.indexOf(']')
            if (closeBracket != -1) {
                h = h.substring(1, closeBracket)
            } else {
                return false
            }
        } else if (!h.contains("::") && h.count { it == ':' } == 1) {
            h = h.substringBefore(':')
        }

        val parts = h.split('.')
        if (parts.size == 4 && parts.all { part -> part.isNotEmpty() && part.all { it.isDigit() } && part.toIntOrNull()?.let { it in 0..255 } == true }) {
            return true
        }

        if (h.count { it == ':' } < 2) return false
        if (h.split("::").size > 2) return false
        if (h.startsWith(":") && !h.startsWith("::")) return false
        if (h.endsWith(":") && !h.endsWith("::")) return false

        val groups = h.split(':')
        if (groups.size > 8) return false
        if (!h.contains("::") && groups.size != 8) return false
        val nonEmptyGroups = groups.filter { it.isNotEmpty() }
        return nonEmptyGroups.isNotEmpty() && nonEmptyGroups.all { IPV6_GROUP_REGEX.matches(it) }
    }

    fun isLoopbackHost(raw: String): Boolean {
        val value = cleanHost(raw)
        if (value.isBlank()) return false
        val unwrapped = value.removePrefix("[").substringBefore(']')
        val hostPart = if (unwrapped == value && value.count { it == ':' } == 1) {
            value.substringBefore(':')
        } else {
            unwrapped
        }.lowercase()
        val ipv4Parts = hostPart.split('.')
        val isLoopbackIpv4 = ipv4Parts.size == 4 &&
                ipv4Parts[0] == "127" &&
                ipv4Parts.all { part ->
                    part.isNotEmpty() &&
                        part.all { it.isDigit() } &&
                        part.toIntOrNull()?.let { it in 0..255 } == true
                }
        return hostPart == "localhost" ||
                hostPart == "::1" ||
                isLoopbackIpv4
    }

    fun formatHostForDisplay(raw: String): String {
        val value = cleanHost(raw)
        if (value.isBlank()) return ""
        return if (isLoopbackHost(value)) "本地代理 ($value)" else value
    }

    fun cleanHost(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var cleaned = raw.trim()
        cleaned = cleaned.replace(Regex("""^(?:https?:)?//""", RegexOption.IGNORE_CASE), "")
        val slashIdx = cleaned.indexOf('/')
        if (slashIdx != -1) {
            cleaned = cleaned.substring(0, slashIdx)
        }
        val atIdx = cleaned.indexOf('@')
        if (atIdx != -1) {
            cleaned = cleaned.substring(atIdx + 1)
        }
        val hashIdx = cleaned.indexOf('#')
        if (hashIdx != -1) {
            cleaned = cleaned.substring(0, hashIdx)
        }
        val qIdx = cleaned.indexOf('?')
        if (qIdx != -1) {
            cleaned = cleaned.substring(0, qIdx)
        }
        return cleaned.trim()
    }

    fun isValidHost(host: String): Boolean {
        if (host.isBlank() || host.length > 253) return false
        return HOSTNAME_REGEX.matches(host)
    }

    /**
     * User-supplied CDN/proxy hosts must be public DNS names. Literal IPs,
     * localhost and mDNS names are rejected before they can be inserted into a
     * rewritten URL. DNS results are checked again at connection time by the
     * BTR SafeDns implementation.
     */
    fun isSafePublicHost(raw: String?): Boolean {
        val cleaned = cleanHost(raw).substringBefore(':').lowercase()
        if (!isValidHost(cleaned)) return false
        if (isIpAddress(cleaned)) return false
        return cleaned != "localhost" &&
            !cleaned.endsWith(".localhost") &&
            !cleaned.endsWith(".local") &&
            !cleaned.endsWith(".localdomain") &&
            !cleaned.endsWith(".lan") &&
            !cleaned.endsWith(".home") &&
            !cleaned.endsWith(".home.arpa") &&
            !cleaned.endsWith(".internal")
    }

    fun resolveProxyHost(config: AcceleratorConfig): String {
        val cleaned = cleanHost(config.proxyHost).substringBefore(':').lowercase()
        return if (isVodHost(cleaned)) cleaned else "proxy-tf-all-ws.bilivideo.com"
    }

    private val KNOWN_P2P_SUFFIXES = listOf(
        ".szbdyd.com",
        ".mountaintoys.cn",
        ".nexusedgeio.com",
        ".ahdohpiechei.com",
        ".xycdn.com"
    )

    private val KNOWN_P2P_HOSTS = setOf(
        "upos-sz-mirror14b.bilivideo.com"
    )

    /**
     * 识别版权保护/DRM 加密流（Widevine/ChinaDRM/PSSH/UGC付费等）：
     * 这类流需要客户端底层硬件解密管线直接处理，BTR 本地代理无法解密，必须原生直连放行。
     */
    fun hasDrmSignal(url: String, allowDrmTechTypeOne: Boolean = true): Boolean =
        anyMediaLayer(url) { hasLayerDrm(it, allowDrmTechTypeOne) }

    internal fun hasDrmTechTypeOne(url: String): Boolean = anyMediaLayer(url) { layer ->
        val lower = layer.lowercase()
        if ("drm_tech_type" !in lower && '%' !in lower) return@anyMediaLayer false
        val parsed = layer.toHttpUrlOrNull() ?: return@anyMediaLayer false
        for (i in 0 until parsed.querySize) {
            if (parsed.queryParameterName(i).equals("drm_tech_type", ignoreCase = true) &&
                parsed.queryParameterValue(i)?.trim() == "1"
            ) return@anyMediaLayer true
        }
        false
    }

    private fun hasLayerDrm(url: String, allowDrmTechTypeOne: Boolean): Boolean {
        val lower = url.lowercase()
        if ("bvc-drm" in lower || "pssh" in lower || "widevine" in lower || "/drm/" in lower) return true
        if ("drm" !in lower && '%' !in lower) return false
        val parsed = url.toHttpUrlOrNull() ?: return "drm" in lower
        // Only explicit negatives are safe. An unknown value or a conflicting duplicate wins.
        // Bilibili playershared.DrmTechType: 0=UNKNOWN_DRM, 1=NON, 2=FAIR_PLAY, 3=WIDE_VINE.
        for (i in 0 until parsed.querySize) {
            val value = parsed.queryParameterValue(i)?.trim()?.lowercase()
            when (parsed.queryParameterName(i).lowercase()) {
                "drm_type", "has_drm" -> when (value) {
                    "0", "false", "non", "none" -> continue
                    else -> return true
                }
                "drm_tech_type" -> when (value) {
                    "0", "false", "non", "none" -> continue
                    "1" -> if (allowDrmTechTypeOne) continue else return true
                    else -> return true
                }
            }
        }
        return false
    }

    fun hasMediaSignal(url: String): Boolean {
        val pathPart = url.substringBefore('?').substringBefore('#')
        return url.contains("bilivideo") ||
                url.contains("akamaized.net") ||
                url.contains("bstarstatic") ||
                url.contains("bstar") ||
                url.contains("szbdyd.com") ||
                url.contains("mountaintoys") ||
                url.contains("nexusedgeio") ||
                url.contains("ahdohpiechei") ||
                url.contains("xycdn.com") ||
                url.contains("hdslb.com") ||
                url.contains("mcdn.bili") ||
                url.contains("os=mcdn") ||
                pathPart.contains("/upgcxcode/") ||
                pathPart.contains("/v1/resource/") ||
                MEDIA_PATH_REGEX.containsMatchIn(pathPart)
    }

    internal fun isKnownP2pHost(hostname: String): Boolean {
        if (KNOWN_P2P_HOSTS.contains(hostname)) return true
        for (suffix in KNOWN_P2P_SUFFIXES) {
            if (hostname.endsWith(suffix, ignoreCase = true)) return true
        }
        if (hostname.startsWith("upos-", ignoreCase = true)) {
            val firstLabel = hostname.split(".").firstOrNull() ?: ""
            if (firstLabel.contains("302")) return true
        }
        return false
    }

    internal fun isMcdnHost(hostname: String): Boolean {
        return hostname.endsWith(".mcdn.bilivideo.cn", ignoreCase = true) ||
                hostname.endsWith(".mcdn.bilivideo.com", ignoreCase = true) ||
                hostname.endsWith(".mcdn.bilivideo.net", ignoreCase = true)
    }

    /**
     * 识别中继/MCDN/P2P资源流（对齐 BTR Issue #47）：
     * 这类流的路径和鉴权签名由边缘中继专享，普通 UPOS 镜像无法解析，换 Host 必报 403。
     */
    fun isRelayUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val parsed = parseUri(url) ?: return false
        val host = cleanHost(parsed.host).lowercase().substringBefore(':')
        val path = parsed.path.lowercase()
        return isMcdnHost(host) ||
                isRelayWrapper(url) ||
                host == "proxy-tf-all-ws.bilivideo.com" ||
                host.startsWith("proxy-tf-all-") ||
                path.startsWith("/v1/resource/") ||
                parsed.queryParam("os")?.equals("mcdn", ignoreCase = true) == true
    }

    private val edgeBoundOsValues = setOf("bcache", "ppio", "xy", "p2p", "pcdn", "ks3", "08cbv")
    private val mcdnSignatureParams = listOf("deadline", "sign", "signature", "token", "auth_key", "wsSecret", "wssecret")

    internal fun hasHostBoundSignature(url: ParsedUri): Boolean {
        val host = url.host.lowercase()
        val os = url.queryParam("os")?.trim()?.lowercase()
        // The os=mcdn marker alone can be present on ordinary MCDN URLs handled by existing explicit modes.
        return host.contains("-bcache-") || host.contains(".bcache.") ||
            os in edgeBoundOsValues ||
            (os == "mcdn" && mcdnSignatureParams.any { !url.queryParam(it).isNullOrBlank() }) ||
            (isAkamaiHost(host) && (url.queryParam("hdnts") != null || url.queryParam("hdnea") != null))
    }

    fun isAkamaiHost(hostname: String): Boolean {
        val h = cleanHost(hostname).lowercase().substringBefore(':')
        return h.endsWith(".akamaized.net")
    }

    fun isBiliAkamaiHost(hostname: String): Boolean {
        val h = cleanHost(hostname).lowercase().substringBefore(':')
        return h.endsWith(".akamaized.net") && (h.startsWith("upos-") || h.contains("bili"))
    }

    fun isBiliCdnHost(hostname: String): Boolean {
        val h = cleanHost(hostname).lowercase().substringBefore(':')
        return h.endsWith(".bilivideo.com") ||
                h.endsWith(".bilivideo.cn") ||
                h.endsWith(".bilivideo.net") ||
                isBiliAkamaiHost(h)
    }

    internal fun isVodHost(host: String): Boolean = isOfficialBiliHost(host) && !isLiveHost(host)

    fun isOfficialBiliHost(raw: String?): Boolean {
        val h = cleanHost(raw).lowercase().substringBefore(':')
        return isValidHost(h) && (
            isBiliCdnHost(h) ||
                h.endsWith(".bstarstatic.com") ||
                h.endsWith(".hdslb.com")
        )
    }

    fun isBiliFamilyHost(hostname: String): Boolean {
        val h = cleanHost(hostname).lowercase().substringBefore(':')
        return isBiliCdnHost(h) ||
                isKnownP2pHost(h) ||
                isMcdnHost(h) ||
                h.endsWith(".bilibili.com") ||
                h.endsWith(".bstarstatic.com")
    }

    data class ParsedUri(
        val scheme: String,
        val host: String,
        val port: Int,
        val path: String,
        val queryParam: (String) -> String?,
        val replaceAuthority: (String) -> String,
        val proxyWrap: (String) -> String
    )

    fun parseUri(original: String): ParsedUri? {
        try {
            val u = Uri.parse(original)
            val host = u.host
            if (!host.isNullOrBlank()) {
                val scheme = u.scheme?.lowercase() ?: "https"
                if (scheme == "http" || scheme == "https") {
                    return ParsedUri(
                        scheme = scheme,
                        host = host,
                        port = u.port,
                        path = u.path ?: "",
                        queryParam = { key -> u.getQueryParameter(key) },
                        replaceAuthority = { newAuth ->
                            val cleanAuth = cleanHost(newAuth)
                            u.buildUpon().scheme("https").encodedAuthority(cleanAuth).build().toString()
                        },
                        proxyWrap = { proxyHost ->
                            val cleanProxy = cleanHost(proxyHost).substringBefore(':')
                            Uri.Builder()
                                .scheme("https")
                                .encodedAuthority(cleanProxy)
                                .path("/")
                                .appendQueryParameter("url", original)
                                .build().toString()
                        }
                    )
                }
            }
        } catch (_: Throwable) {}

        // JVM 单元测试回退（当 android.net.Uri 在非 Android 环境未被模拟时）
        return try {
            val trimmed = original.trim()
            if (trimmed.isEmpty()) return null
            val normalized = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
            val javaUri = URI(normalized)
            val scheme = javaUri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = javaUri.host ?: return null
            if (host.isBlank()) return null

            val rawQuery = javaUri.rawQuery
            ParsedUri(
                scheme = scheme,
                host = host,
                port = javaUri.port,
                path = javaUri.rawPath ?: "",
                queryParam = { key ->
                    if (rawQuery.isNullOrEmpty()) {
                        null
                    } else {
                        rawQuery.split("&").firstNotNullOfOrNull { pair ->
                            val eqIdx = pair.indexOf('=')
                            val k = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
                            if (k == key) {
                                val rawVal = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
                                runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
                            } else {
                                null
                            }
                        }
                    }
                },
                replaceAuthority = { newAuth ->
                    val cleanAuth = cleanHost(newAuth)
                    val rawPath = javaUri.rawPath?.takeIf { it.isNotEmpty() } ?: ""
                    val q = if (!rawQuery.isNullOrEmpty()) "?$rawQuery" else ""
                    val f = if (!javaUri.rawFragment.isNullOrEmpty()) "#${javaUri.rawFragment}" else ""
                    "https://$cleanAuth$rawPath$q$f"
                },
                proxyWrap = { proxyHost ->
                    val cleanProxy = cleanHost(proxyHost).substringBefore(':')
                    val encoded = URLEncoder.encode(normalized, "UTF-8").replace("+", "%20")
                    "https://$cleanProxy/?url=$encoded"
                }
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun isLiveMediaUrl(path: String, fullUrl: String = ""): Boolean {
        val media = if (fullUrl.isEmpty()) fullUrl else unwrapRelayUrl(fullUrl) ?: fullUrl
        val lowerPath = if (media != fullUrl || path.isBlank()) {
            parseUri(media)?.path.orEmpty().lowercase()
        } else path.lowercase()
        val lowerUrl = media.lowercase()
        return lowerPath.endsWith(".flv") || lowerPath.endsWith(".m3u8") ||
                lowerPath.contains("/live-bvc/") ||
                lowerPath.contains("/live-stream/") ||
                lowerPath.contains("/live-flv/") ||
                lowerUrl.contains("gotcha") ||
                lowerUrl.contains("live.bilibili.com") ||
                lowerUrl.contains("live-play") ||
                lowerUrl.contains("live_id=")
    }

    /**
     * Recognizes Bilibili PGC/OGV episode media URLs without treating ordinary
     * UGC playback IDs as episodes.
     */
    fun isEpisodeMediaUrl(url: String, path: String = ""): Boolean {
        if (url.isBlank() && path.isBlank()) return false
        val lowerUrl = url.lowercase()
        val lowerPath = (path.ifBlank { parseUri(url)?.path ?: "" }).lowercase()
        return lowerPath.contains("/bangumi/") ||
                lowerPath.contains("/ogv/") ||
                lowerPath.contains("/pgc/") ||
                lowerUrl.contains("ep_id=") ||
                lowerUrl.contains("epid=") ||
                lowerUrl.contains("season_id=") ||
                lowerUrl.contains("season_type=") ||
                lowerUrl.contains("scene=ogv") ||
                lowerUrl.contains("scene=pgc") ||
                lowerUrl.contains("business=pgc") ||
                lowerUrl.contains("biz=pgc") ||
                lowerUrl.contains("is_pgc=1")
    }

    /**
     * Preview/trial streams can depend on player-side entitlement handling and
     * must stay on the native player path rather than entering BTR.
     */
    private val previewFlag = Regex("""[?&](?:is_preview|preview|is_trial|trial)=1(?:&|$)""", RegexOption.IGNORE_CASE)

    fun isEpisodePreview(url: String): Boolean = anyMediaLayer(url) {
        previewFlag.containsMatchIn(it.substringBefore('#'))
    }

    private inline fun anyMediaLayer(url: String, matches: (String) -> Boolean): Boolean {
        if (matches(url)) return true
        if (!url.contains("?url=") && !url.contains("&url=") && '%' !in url) return false
        // A wrapper may carry its own entitlement flags. Reject ambiguous nesting.
        return unwrapRelayUrl(url) { if (matches(it)) return true } == null
    }

    private val AUDIO_REP_REGEX = Regex("""-(302\d{2}|3025\d)\.(m4s|mp4)""", RegexOption.IGNORE_CASE)

    fun isAudioTrack(url: String): Boolean {
        if (url.isBlank()) return false
        val mediaUrl = unwrapRelayUrl(url) ?: url
        val lowerUrl = mediaUrl.lowercase()
        val pathPart = lowerUrl.substringBefore('?').substringBefore('#')
        if (pathPart.contains("audio") || pathPart.contains("sound") || pathPart.contains("dolby") || pathPart.contains("flac") || pathPart.contains("hires")) return true
        if (AUDIO_REP_REGEX.containsMatchIn(pathPart)) return true
        val parsed = parseUri(mediaUrl)
        val idParam = parsed?.queryParam("id") ?: parsed?.queryParam("rep_id")
        if (idParam != null && (idParam.matches(Regex("""^30(2\d\d|25\d)$""")) || idParam.contains("audio") || idParam.contains("flac"))) return true
        val codecs = parsed?.queryParam("codecs")?.lowercase()
        if (codecs != null && (codecs.startsWith("mp4a") || codecs.startsWith("flac") || codecs.startsWith("ec-3") || codecs.startsWith("ac-4"))) return true
        return false
    }

    fun normalizeMcdnStrategy(raw: String?): String {
        return when (raw?.trim()?.lowercase()) {
            "proxy-v1" -> "proxy-v1"
            else -> "proxy-all"
        }
    }

    fun shouldProxyMcdn(isMcdn: Boolean, path: String, config: AcceleratorConfig): Boolean {
        if (!isMcdn || !config.proxyMcdn) return false
        return when (normalizeMcdnStrategy(config.mcdnStrategy)) {
            "proxy-v1" -> path.startsWith("/v1/resource/", ignoreCase = true)
            else -> true
        }
    }

    fun resolveTargetHost(config: AcceleratorConfig): String {
        val cleanedTarget = cleanHost(config.targetHost)
        val targetHostOnly = cleanedTarget.substringBefore(':')
        val effectivePool = getEffectiveCdnPool(config)
        return if (isValidHost(cleanedTarget) && !isLiveHost(targetHostOnly) &&
            (isBiliCdnHost(targetHostOnly) || targetHostOnly in effectivePool || targetHostOnly in CANDIDATE_POOL) &&
            !isAkamaiHost(targetHostOnly)
        ) {
            targetHostOnly
        } else {
            effectivePool.firstOrNull() ?: CANDIDATE_POOL[0]
        }
    }

    fun resolveTargetHost(rawTarget: String): String {
        return resolveTargetHost(AcceleratorConfig(targetHost = rawTarget))
    }

    fun extractSegmentKey(path: String): String {
        if (path.isBlank()) return ""
        val fileName = path.substringAfterLast('/').trim()
        return fileName.take(96)
    }

    internal fun isRelayWrapper(url: String): Boolean {
        val parsed = parseUri(url) ?: return false
        return isOfficialBiliHost(parsed.host) &&
            (parsed.path == "/" || parsed.path.isEmpty()) &&
            !parsed.queryParam("url").isNullOrBlank()
    }

    internal fun unwrapRelayUrl(url: String): String? = unwrapRelayUrl(url) {}

    private inline fun unwrapRelayUrl(url: String, visit: (String) -> Unit): String? {
        var current = url
        repeat(3) {
            if (!isRelayWrapper(current)) return current
            current = parseUri(current)?.queryParam?.invoke("url") ?: return null
            visit(current)
        }
        return current.takeUnless(::isRelayWrapper)
    }

    internal data class MediaIdentity(val path: String, val representation: List<String?>)

    internal fun mediaIdentity(url: String): MediaIdentity? {
        val media = unwrapRelayUrl(url)?.toHttpUrlOrNull() ?: return null
        val path = media.encodedPath
        if (path.isBlank() || path == "/") return null
        val representation = listOf("id", "rep_id", "quality", "qn", "codecs", "mimeType")
            .map(media::queryParameter)
        return MediaIdentity(path, representation)
    }

    fun playbackSessionKey(rawUrl: String): String {
        val path = mediaIdentity(rawUrl)?.path ?: return ""
        val stem = path.substringAfterLast('/').substringBeforeLast('.')
        return path.substringBeforeLast('/', "") + "/" +
            stem.replace(Regex("""-\d+-\d+$"""), "")
    }

    internal fun usesRelay(url: String, config: AcceleratorConfig): Boolean {
        if (isRelayWrapper(url)) return true
        if (!config.proxyMcdn || hasDrmSignal(url, config.allowDrmTechTypeOne)) return false
        val parsed = parseUri(url) ?: return false
        val isMcdn = isMcdnHost(parsed.host) || parsed.queryParam("os").equals("mcdn", ignoreCase = true)
        if (!shouldProxyMcdn(isMcdn, parsed.path, config)) return false
        val hostBound = hasHostBoundSignature(parsed)
        return !(hostBound && isAkamaiHost(parsed.host)) && schedulerSourceHost(parsed, hostBound, config.blockPcdn) == null
    }

    private fun isSchedulerHost(hostname: String): Boolean {
        val host = hostname.lowercase()
        return host == "szbdyd.com" || host.endsWith(".szbdyd.com") ||
            host == "mountaintoys.cn" || host.endsWith(".mountaintoys.cn")
    }

    private fun schedulerSourceHost(parsed: ParsedUri, hostBound: Boolean, blockPcdn: Boolean): String? {
        if (!blockPcdn || hostBound || !isSchedulerHost(parsed.host)) return null
        if (parsed.queryParam("os").equals("mcdn", ignoreCase = true) ||
            parsed.path.startsWith("/v1/resource/", ignoreCase = true)
        ) return null
        val source = cleanHost(parsed.queryParam("xy_usource"))
        val host = source.substringBefore(':')
        return host.takeIf { isValidHost(source) && isBiliCdnHost(it) && !isLiveHost(it) }
    }

    fun safeDirectFallbackUrl(rawUrl: String, allowDrmTechTypeOne: Boolean = true): String? {
        if (hasDrmSignal(rawUrl, allowDrmTechTypeOne) || isEpisodePreview(rawUrl)) return null
        val direct = unwrapRelayUrl(rawUrl) ?: return null
        val url = direct.toHttpUrlOrNull() ?: return null
        if (!direct.startsWith("https://", ignoreCase = true) || !url.isHttps || url.port != 443 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() ||
            !isOfficialBiliHost(url.host) || isKnownP2pHost(url.host) ||
            isRelayUrl(direct) || isLiveMediaUrl(url.encodedPath, direct) ||
            !hasMediaSignal(url.encodedPath)
        ) return null
        return direct
    }

    fun rewriteUrl(original: String, config: AcceleratorConfig): RewriteResult {
        if (!config.enabled || !hasMediaSignal(original)) {
            return noChange(original, "ignored")
        }

        val parsed = parseUri(original) ?: return noChange(original, "parse-failed")
        val hostname = parsed.host.lowercase()
        val segKey = extractSegmentKey(parsed.path)
        if (isLoopbackHost(hostname)) {
            return noChange(original, "loopback-pass", segmentKey = segKey)
        }
        val relayWrapper = (parsed.path.isEmpty() || parsed.path == "/") && isRelayWrapper(original)
        val drmBlocked = hasDrmSignal(original, config.allowDrmTechTypeOne)
        if (DebugEventBuffer.isEnabled && hasDrmTechTypeOne(original)) {
            val outcome = when {
                !drmBlocked -> "allowed_non_drm"
                !config.allowDrmTechTypeOne -> "blocked_by_setting"
                else -> "blocked_other_drm_signal"
            }
            DebugEventBuffer.recordLazy("DRM") {
                "drm_tech_type=1 outcome=$outcome allowDrmTechTypeOne=${config.allowDrmTechTypeOne} host=$hostname"
            }
        }
        if (drmBlocked) {
            return noChange(original, "drm-protected", isPcdn = false, isMcdn = false, segmentKey = segKey)
        }
        if (isEpisodePreview(original)) {
            return noChange(original, "episode-preview-pass", segmentKey = segKey)
        }

        val cleanProxyHost = resolveProxyHost(config)
        val isLive = isLiveMediaUrl(parsed.path, original)

        // Live streams are passed through unchanged. Their paths and
        // signatures may be bound to the original CDN or a local proxy, so
        // filtering or authority substitution can make playback fail.
        if (isLive) {
            return noChange(original, "live-ok", isPcdn = false, isMcdn = false, segmentKey = segKey)
        }

        if (relayWrapper) {
            if (!config.proxyMcdn || hostname == cleanProxyHost) {
                return noChange(original, "already-proxied", isMcdn = true)
            }
            return RewriteResult(
                changed = true,
                originalUrl = original,
                finalUrl = parsed.replaceAuthority(cleanProxyHost),
                originalHost = hostname,
                targetHost = cleanProxyHost,
                reason = "mcdn-proxy",
                isPcdn = false,
                isMcdn = true,
                segmentKey = segKey
            )
        }

        val port = parsed.port
        val isBiliFamily = isBiliFamilyHost(hostname)
        val hasBiliMediaSignature = parsed.path.contains("/upgcxcode/") ||
                parsed.path.contains("/v1/resource/") ||
                parsed.queryParam("xy_usource") != null ||
                parsed.queryParam("os")?.equals("mcdn", ignoreCase = true) == true

        val isIp = isIpAddress(hostname)
        val hasNonDefaultPort = config.portHeuristic && port != -1 && port != 80 && port != 443
        val queryMcdn = parsed.queryParam("os")?.equals("mcdn", ignoreCase = true) == true
        val isMcdn = isMcdnHost(hostname) || queryMcdn
        val isPcdn = (isIp && (hasBiliMediaSignature || isKnownP2pHost(hostname))) ||
                isKnownP2pHost(hostname) ||
                (hasNonDefaultPort && (isBiliFamily || hasBiliMediaSignature))

        val hostBound = hasHostBoundSignature(parsed)
        if (hostBound && isAkamaiHost(hostname)) {
            return noChange(original, "akamai-pass", segmentKey = segKey)
        }
        if (hostBound && !isMcdn) {
            return noChange(original, "edge-bound-pass", isPcdn = isPcdn, segmentKey = segKey)
        }

        // 1. szbdyd / mountaintoys 调度器：直接恢复 xy_usource 参数所携带的真实原生 CDN 域名
        val sourceHost = schedulerSourceHost(parsed, hostBound, config.blockPcdn)
        if (sourceHost != null) {
            val rewritten = parsed.replaceAuthority(sourceHost)
            val reason = if (hostname == "mountaintoys.cn" || hostname.endsWith(".mountaintoys.cn")) "mountaintoys-source" else "szbdyd-source"
            if (rewritten != original) {
                return RewriteResult(
                    changed = true,
                    originalUrl = original,
                    finalUrl = rewritten,
                    originalHost = hostname,
                    targetHost = sourceHost,
                    reason = reason,
                    isPcdn = true,
                    isMcdn = false,
                    segmentKey = segKey
                )
            }
            return noChange(original, "ok", isPcdn = true, segmentKey = segKey)
        }

        // 2. MCDN 节点处理：支持 proxy-all / proxy-v1 策略（旧值 replace 自动归一化为 proxy-all）
        if (isMcdn && config.proxyMcdn) {
            val strategy = normalizeMcdnStrategy(config.mcdnStrategy)
            val shouldProxy = shouldProxyMcdn(isMcdn, parsed.path, config)
            if (shouldProxy) {
                val rewritten = parsed.proxyWrap(cleanProxyHost)
                if (rewritten != original) {
                    return RewriteResult(
                        changed = true,
                        originalUrl = original,
                        finalUrl = rewritten,
                        originalHost = hostname,
                        targetHost = cleanProxyHost,
                        reason = "mcdn-proxy",
                        isPcdn = false,
                        isMcdn = true,
                        segmentKey = segKey
                    )
                } else {
                    return noChange(original, "ok", isMcdn = true, segmentKey = segKey)
                }
            } else if (config.forceUpos ||
                (strategy == "proxy-v1" && parsed.path.startsWith("/upgcxcode/"))
            ) {
                // 关键防护（对齐 BTR Issue #47）：
                // 若 MCDN 路径以 /v1/resource/ 开头，普通 UPOS 节点没有中继资源，直接换 Host 必报 HTTP 403！
                // 遇到此类地址必须强制降级走官方 CDN 中继代理 (proxyWrap)，杜绝 403 熔断。
                if (parsed.path.startsWith("/v1/resource/")) {
                    val rewritten = parsed.proxyWrap(cleanProxyHost)
                    return RewriteResult(
                        changed = true,
                        originalUrl = original,
                        finalUrl = rewritten,
                        originalHost = hostname,
                        targetHost = cleanProxyHost,
                        reason = "mcdn-proxy",
                        isPcdn = false,
                        isMcdn = true,
                        segmentKey = segKey
                    )
                }
                if (hostBound) {
                    return noChange(original, "edge-bound-pass", isMcdn = true, segmentKey = segKey)
                }
                val target = resolveTargetHost(config)
                val rewritten = parsed.replaceAuthority(target)
                if (rewritten != original) {
                    return RewriteResult(
                        changed = true,
                        originalUrl = original,
                        finalUrl = rewritten,
                        originalHost = hostname,
                        targetHost = target,
                        reason = "mcdn-host",
                        isPcdn = false,
                        isMcdn = true,
                        segmentKey = segKey
                    )
                } else {
                    return noChange(original, "ok", isMcdn = true, segmentKey = segKey)
                }
            }
        }

        // /v1/resource/ 依赖边缘中继鉴权，普通 UPOS 节点不支持并会直接 403；即使非 MCDN 或已关闭中继也禁止替换为普通 UPOS
        if (parsed.path.startsWith("/v1/resource/", ignoreCase = true)) {
            return noChange(original, "mcdn-v1-pass", isPcdn = isPcdn, isMcdn = isMcdn, segmentKey = segKey)
        }

        // 3. Akamai 节点处理：默认放行官方 Akamai 鉴权线路；仅在 rewriteAkamai 开启时重定向至首选 UPOS
        val isAkamai = isAkamaiHost(hostname)
        val isBstar = hostname.endsWith(".bstarstatic.com", ignoreCase = true)
        val isUposAkamai = isBiliAkamaiHost(hostname)

        if (isAkamai && !config.rewriteAkamai && !config.forceUpos) {
            return noChange(original, "akamai-pass", isPcdn = false, isMcdn = false, segmentKey = segKey)
        }

        // 4. PCDN 拦截 / Force 模式 / Akamai 改写
        if (hostBound) {
            return noChange(original, "edge-bound-pass", isPcdn = isPcdn, isMcdn = isMcdn, segmentKey = segKey)
        }
        val shouldRewrite = (isPcdn && config.blockPcdn) ||
                (isAkamai && (config.rewriteAkamai || config.forceUpos)) ||
                (config.forceUpos && (isBiliCdnHost(hostname) || isUposAkamai) && !isBstar)

        if (shouldRewrite) {
            val target = resolveTargetHost(config)
            val rewritten = parsed.replaceAuthority(target)
            if (rewritten != original) {
                val reason = when {
                    isAkamai -> "akamai-redirect"
                    isPcdn -> "pcdn-host"
                    isMcdn -> "mcdn-host"
                    else -> "force-upos"
                }
                return RewriteResult(
                    changed = true,
                    originalUrl = original,
                    finalUrl = rewritten,
                    originalHost = hostname,
                    targetHost = target,
                    reason = reason,
                    isPcdn = isPcdn,
                    isMcdn = isMcdn,
                    segmentKey = segKey
                )
            } else {
                return noChange(original, "ok", isPcdn = isPcdn, isMcdn = isMcdn, segmentKey = segKey)
            }
        }

        return noChange(original, "ok", isPcdn = isPcdn, isMcdn = isMcdn, segmentKey = segKey)
    }

    fun filterAndFillBackupUrls(
        rawList: List<String>,
        config: AcceleratorConfig,
        onRewrite: ((RewriteResult) -> Unit)? = null
    ): List<String> {
        if (rawList.any(::isEpisodePreview)) return rawList
        if (!config.enabled) return rawList.distinct()
        // Live candidates are passed through unchanged. Filtering live
        // backups can remove the only URL that still has a valid signature.
        if (rawList.any { isLiveMediaUrl("", it) }) {
            return rawList.distinct()
        }

        val target = config.targetHost
        val filtered = mutableListOf<String>()
        var hasCleanOfficial = false

        // VOD 点播流候选过滤与补全
        for (url in rawList) {
            val res = rewriteUrl(url, config)
            if (res.changed) {
                if (isEpisodePreview(res.finalUrl)) return rawList
                onRewrite?.invoke(res)
                filtered.add(res.finalUrl)
            } else if (!res.isPcdn || !config.blockPcdn || res.reason == "edge-bound-pass") {
                filtered.add(url)
                if (isOfficialBiliHost(parseUri(url)?.host)) {
                    hasCleanOfficial = true
                }
            }
        }

        val sampleUrl = rawList.firstOrNull()
        val sample = sampleUrl?.let(::parseUri)
        if (!hasCleanOfficial && sampleUrl != null && sample != null &&
            !isLoopbackHost(sample.host) && !hasHostBoundSignature(sample) &&
            (config.blockPcdn || !isSchedulerHost(sample.host))
        ) {
            // 对齐 BTR Issue #47：中继/MCDN 地址、DRM 加密地址与 Akamai 地址严禁作为 Donor 生成普通 UPOS 镜像
            if (!isRelayUrl(sampleUrl) && !isAkamaiHost(sampleUrl) && !hasDrmSignal(sampleUrl, config.allowDrmTechTypeOne)) {
                val candidates = CANDIDATE_POOL.filter { it != target }
                for (candidate in candidates.take(3)) {
                    val backupRes = rewriteUrl(
                        sampleUrl,
                        config.copy(targetHost = candidate, forceUpos = true)
                    )
                    if (backupRes.changed) {
                        filtered.add(backupRes.finalUrl)
                    }
                }
            }
        }

        return filtered.distinct()
    }

    fun noChange(
        url: String,
        reason: String,
        isPcdn: Boolean = false,
        isMcdn: Boolean = false,
        host: String? = null,
        segmentKey: String = ""
    ): RewriteResult {
        val resolvedHost = host ?: (parseUri(url)?.host?.lowercase() ?: "")
        return RewriteResult(
            changed = false,
            originalUrl = url,
            finalUrl = url,
            originalHost = resolvedHost,
            targetHost = resolvedHost,
            reason = reason,
            isPcdn = isPcdn,
            isMcdn = isMcdn,
            segmentKey = segmentKey
        )
    }
}
