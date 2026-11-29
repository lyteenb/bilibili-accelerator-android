package io.github.jh_mmm.biliaccelerator.btr

import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugExpiry
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Test

class BtrSignatureExpiryTest {
    private val now = 1_800_000_000L
    private val media = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/1/2/test.m4s"

    @Test
    fun acceptsEpochSecondsAndAkamaiExpiry() {
        assertEquals(PlaybackDebugExpiry.EXPIRED, classify("$media?deadline=${now - 1}"))
        assertEquals(PlaybackDebugExpiry.EXPIRING, classify("$media?e=${now + 30}"))
        assertEquals(PlaybackDebugExpiry.VALID, classify("$media?expires=${now + 1_000}"))
        assertEquals(PlaybackDebugExpiry.EXPIRING, classify("$media?hdnts=st=1~exp=${now + 10}~hmac=opaque"))
        assertEquals(PlaybackDebugExpiry.UNKNOWN, classify("$media?expires=${now * 1_000}&e=17"))
        assertEquals(PlaybackDebugExpiry.UNKNOWN, classify("$media?hdnts=exp=${now + 10}suffix"))
    }

    @Test
    fun unwrapsOnlyRecognizedRelaysAndReportsTheEarlierDeadline() {
        val inner = "$media?deadline=${now - 1}"
        val relay = "https://proxy-tf-all-ws.bilivideo.com/".toHttpUrl().newBuilder()
            .addQueryParameter("url", inner)
            .addQueryParameter("deadline", (now + 100).toString())
            .build().toString()
        assertEquals(PlaybackDebugExpiry.EXPIRED, classify(relay))
        assertEquals(PlaybackDebugExpiry.VALID, classify(relay.replace("proxy-tf-all-ws.bilivideo.com", "example.net")))
    }

    private fun classify(url: String) = BtrSignatureExpiry.classify(url.toHttpUrl(), now)
}
