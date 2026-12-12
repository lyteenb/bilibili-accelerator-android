package io.github.jh_mmm.biliaccelerator.btr

import io.github.jh_mmm.biliaccelerator.core.BiliAcceleratorCore
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugExpiry
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object BtrSignatureExpiry {
    private val namedDeadlines = listOf("deadline", "e", "expires")
    private val akamaiExpiry = Regex("""(?:^|[~&])exp=([0-9]+)(?=[~&]|$)""", RegexOption.IGNORE_CASE)
    // Accept epoch seconds only. Dates far outside media URL lifetimes and opaque values are ambiguous.
    private val plausibleEpochSeconds = 946_684_800L..4_102_444_800L
    private const val EXPIRING_SECONDS = 60L

    fun classify(url: HttpUrl, nowSeconds: Long): PlaybackDebugExpiry {
        val expires = expiresAt(url) ?: return PlaybackDebugExpiry.UNKNOWN
        return when {
            expires <= nowSeconds -> PlaybackDebugExpiry.EXPIRED
            expires - nowSeconds <= EXPIRING_SECONDS -> PlaybackDebugExpiry.EXPIRING
            else -> PlaybackDebugExpiry.VALID
        }
    }

    fun expiresAt(url: HttpUrl): Long? {
        val outer = deadline(url)
        val inner = if (url.queryParameter("url") != null) {
            BiliAcceleratorCore.unwrapRelayUrl(url.toString())?.toHttpUrlOrNull()
                ?.takeUnless { it == url }?.let(::deadline)
        } else null
        return if (outer != null && inner != null) minOf(outer, inner) else outer ?: inner
    }

    private fun deadline(url: HttpUrl): Long? {
        for (key in namedDeadlines) {
            parseSeconds(url.queryParameter(key))?.let { return it }
        }
        val akamai = url.queryParameter("hdnts") ?: return null
        return parseSeconds(akamaiExpiry.find(akamai)?.groupValues?.get(1))
    }

    private fun parseSeconds(value: String?): Long? =
        value?.toLongOrNull()?.takeIf { it in plausibleEpochSeconds }
}
