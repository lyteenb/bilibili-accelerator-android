package io.github.jh_mmm.biliaccelerator.btr

import io.github.jh_mmm.biliaccelerator.core.AcceleratorConfig
import io.github.jh_mmm.biliaccelerator.core.DebugEventBuffer
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugExpiry
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugPath
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugResult
import io.github.jh_mmm.biliaccelerator.core.PlaybackDebugStage
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.ResponseBody
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class BtrProxyResponseTest {
    private val primary = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/10/20/test.m4s"
    private val backup = primary.replace("mirrorali", "mirrorcos")

    @Test
    fun sampleVerificationAloneDoesNotReplaceTheWorkingRelay() {
        val original = "https://sample-only.mcdn.bilivideo.com/upgcxcode/10/20/sample-only.m4s"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val secondRelay = wrap("proxy-tf-all-tx.bilivideo.com", original)
        val native = "https://sample-only-backup.bilivideo.com/upgcxcode/10/20/sample-only.m4s"
        val media = session(relay, listOf(native), original, maxNodes = 2)
        val content = ByteArray(240_000) { (it % 251).toByte() }
        val sample = BtrMediaSample(content.size.toLong(), 0, content.copyOfRange(0, 65536))
        media.cacheSample(sample, "video/mp4", relay, BtrVerifiedResource(relay.toHttpUrl()))
            .markVerified(native, BtrVerifiedResource(native.toHttpUrl()))
        val calls = mutableListOf<String>()

        val seek = run(media, "bytes=130000-130099") { request ->
            calls.add(request.url.toString())
            when (request.url.toString()) {
                relay -> rangedResponse(request, content)
                native -> response(request, 403)
                secondRelay -> response(request, 404)
                else -> error("Unexpected upstream source")
            }
        }

        assertArrayEquals(content.copyOfRange(130000, 130100), seek.body)
        assertEquals(listOf(relay), calls)
    }

    @Test
    fun failedPreferredBackupCanFallBackToTheRecoveredRelay() {
        val original = "https://recover-relay.mcdn.bilivideo.com/upgcxcode/10/20/recover-relay.m4s"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val native = "https://recover-relay-backup.bilivideo.com/upgcxcode/10/20/recover-relay.m4s"
        val media = session(relay, listOf(native), original, maxNodes = 2)
        val content = ByteArray(240_000) { (it % 251).toByte() }
        val sample = BtrMediaSample(content.size.toLong(), 0, content.copyOfRange(0, 65536))
        media.cacheSample(sample, "video/mp4", relay, BtrVerifiedResource(relay.toHttpUrl()))
            .markVerified(native, BtrVerifiedResource(native.toHttpUrl()))
        media.recordSuccessfulAuthFallback(native)
        val calls = mutableListOf<String>()

        val seek = run(media, "bytes=130000-130099") { request ->
            calls.add(request.url.toString())
            if (request.url.toString() == native) response(request, 404) else rangedResponse(request, content)
        }

        assertEquals(listOf(native, relay), calls)
        assertArrayEquals(content.copyOfRange(130000, 130100), seek.body)
        assertFalse(media.hasSuccessfulAuthFallback(native))
        run(media, "bytes=140000-140099") { request ->
            assertEquals(relay, request.url.toString())
            rangedResponse(request, content)
        }
    }

    @Test
    fun preferredFallbackFailureStillTriesTheDisplacedRelay() {
        val original = "https://pool-reserve.mcdn.bilivideo.com/upgcxcode/10/20/pool-reserve.m4s"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val secondRelay = wrap("proxy-tf-all-tx.bilivideo.com", original)
        val native = "https://pool-reserve-backup.bilivideo.com/upgcxcode/10/20/pool-reserve.m4s"
        val media = session(relay, listOf(native), original, maxNodes = 2)
        val content = ByteArray(240_000) { (it % 251).toByte() }
        val sample = BtrMediaSample(content.size.toLong(), 0, content.copyOfRange(0, 65536))
        media.cacheSample(sample, "video/mp4", relay, BtrVerifiedResource(relay.toHttpUrl()))
            .markVerified(native, BtrVerifiedResource(native.toHttpUrl()))
        media.recordSuccessfulAuthFallback(native)
        val calls = ConcurrentLinkedQueue<String>()

        val seek = run(media, "bytes=130000-130099") { request ->
            val url = request.url.toString()
            calls.add(url)
            when (url) {
                native -> response(request, 404)
                relay -> response(request, 403)
                secondRelay -> rangedResponse(request, content)
                else -> error("Unexpected upstream source")
            }
        }

        assertEquals("HTTP/1.1 206 Partial Content", seek.status)
        assertArrayEquals(content.copyOfRange(130000, 130100), seek.body)
        assertEquals(listOf(native, relay, secondRelay), calls.distinct())
    }

    @Test(timeout = 5000)
    fun proxyPolicySkipsBlockedCandidateAndUsesDirectBackup() {
        val blocked = primary.replace("test.m4s", "proxy-policy.m4s")
        val allowed = backup.replace("test.m4s", "proxy-policy.m4s")
        val media = session(blocked, listOf(allowed), maxNodes = 2)
        val content = byteArrayOf(42)
        val calls = mutableListOf<String>()

        val result = run(media, "bytes=0-0", canUseDirectRoute = { it != blocked }) { request ->
            calls += request.url.toString()
            rangedResponse(request, content)
        }

        assertEquals(listOf(allowed), calls)
        assertEquals("HTTP/1.1 206 Partial Content", result.status)
        assertArrayEquals(content, result.body)
    }

    @Test(timeout = 5000)
    fun proxyPolicyChecksRedirectPathOnSameHostBeforeOpeningCall() {
        val original = primary.replace("test.m4s", "proxy-redirect.m4s")
        val redirected = "$original?route=proxy"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val media = session(relay, original = original, maxNodes = 1)
        media.armDirectFallback()
        val content = byteArrayOf(42)
        val calls = mutableListOf<String>()
        val checked = mutableListOf<String>()

        val result = run(media, "bytes=0-0", canUseDirectRoute = { url ->
            checked += url
            url != redirected
        }) { request ->
            val url = request.url.toString()
            calls += url
            when (url) {
                original -> response(request, 302, location = redirected)
                relay -> rangedResponse(request, content)
                else -> error("Unexpected upstream source")
            }
        }

        assertEquals(listOf(original, redirected, relay), checked.distinct())
        assertEquals(listOf(original, relay), calls.distinct())
        assertEquals("HTTP/1.1 206 Partial Content", result.status)
        assertArrayEquals(content, result.body)
    }

    @Test(timeout = 5000)
    fun directFallbackTimesOutAcrossRedirectsAndUsesRelay() {
        val original = primary.replace("test.m4s", "direct-deadline.m4s")
        val redirected = backup.replace("test.m4s", "direct-deadline.m4s")
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val media = session(relay, original = original, maxNodes = 1)
        media.armDirectFallback()
        val cancelled = CountDownLatch(1)
        val calls = ConcurrentLinkedQueue<String>()
        val content = byteArrayOf(42)

        val result = run(
            media, "bytes=0-0", probeTimeoutMs = 250, createCall = { request ->
                val url = request.url.toString()
                calls.add(url)
                when (url) {
                    original -> FakeCall(request) { response(it, 302, location = redirected) }
                    redirected -> object : Call by FakeCall(request, {
                        check(cancelled.await(2, TimeUnit.SECONDS))
                        throw EOFException("fixture cancelled before headers")
                    }) {
                        override fun cancel() = cancelled.countDown()
                    }
                    relay -> FakeCall(request) { rangedResponse(it, content) }
                    else -> error("Unexpected upstream source")
                }
            }
        ) { error("Expected custom call") }

        assertEquals(0L, cancelled.count)
        assertEquals(listOf(original, redirected, relay), calls.distinct())
        assertEquals("HTTP/1.1 206 Partial Content", result.status)
        assertArrayEquals(content, result.body)
    }

    @Test(timeout = 5000)
    fun acceptedDirectPartialResponseCanStreamPastHeaderDeadline() {
        val original = primary.replace("test.m4s", "direct-stream.m4s")
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val media = session(relay, original = original, maxNodes = 1)
        media.armDirectFallback()
        val cancelled = CountDownLatch(1)

        val result = run(
            media, "bytes=0-0", probeTimeoutMs = 250, createCall = { request ->
                assertEquals(original, request.url.toString())
                object : Call by FakeCall(request, {
                    response(it, 206, contentRange = "bytes 0-0/1", contentLength = 1)
                        .newBuilder().body(oneByteBody {
                            check(!cancelled.await(700, TimeUnit.MILLISECONDS))
                            42
                        }).build()
                }) {
                    override fun cancel() = cancelled.countDown()
                }
            }
        ) { error("Expected custom call") }

        assertEquals("HTTP/1.1 206 Partial Content", result.status)
        assertArrayEquals(byteArrayOf(42), result.body)
    }

    @Test(timeout = 8500)
    fun waitingFirstChunkSeesNativeFallbackAuthorizedByLaterChunk() {
        val original = "https://parallel-403.mcdn.bilivideo.com/upgcxcode/10/20/parallel-403.m4s"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val backupRelayHost = "proxy-tf-all-tx.bilivideo.com"
        val native = "https://parallel-403-backup.bilivideo.com/upgcxcode/10/20/parallel-403.m4s"
        val media = session(relay, listOf(native), original, maxNodes = 2)
        val content = ByteArray(480_000) { (it % 251).toByte() }
        run(media, "bytes=0-65535") { request -> rangedResponse(request, content) }
        val firstWorker = AtomicReference<Thread>()
        val laterStarted = CountDownLatch(1)
        val observedSlotWait = AtomicBoolean()

        BtrCallRegistry().open("held-parallel-403-relay").use { holder ->
            val leases = List(4) {
                requireNotNull(BtrHttpClient.acquireHost(backupRelayHost, false, holder, wait = false))
            }
            try {
                val seek = run(media, "bytes=175000-410000") { request ->
                    when (request.url.toString()) {
                        relay -> if (request.header("Range")?.startsWith("bytes=175000-") == true) {
                            firstWorker.set(Thread.currentThread())
                            check(laterStarted.await(2, TimeUnit.SECONDS))
                            response(request, 404)
                        } else {
                            laterStarted.countDown()
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                            while (System.nanoTime() - deadline < 0L) {
                                if (firstWorker.get()?.stackTrace?.any {
                                        it.className == "java.util.concurrent.TimeUnit" && it.methodName == "sleep"
                                    } == true
                                ) {
                                    observedSlotWait.set(true)
                                    break
                                }
                                Thread.sleep(5)
                            }
                            response(request, 403)
                        }
                        native -> rangedResponse(request, content)
                        else -> error("Unexpected upstream source")
                    }
                }

                assertTrue("The first chunk must be waiting before the later 403", observedSlotWait.get())
                assertArrayEquals(content.copyOfRange(175000, 410001), seek.body)
            } finally {
                leases.forEach { it.close() }
            }
        }
    }

    @Test
    fun cachedSeekRecoversFirstRelay403WithoutRepeatingTheMediaProbe() {
        val original = "https://native-seek.mcdn.bilivideo.com/upgcxcode/10/20/cached-seek.m4s"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val secondRelay = wrap("proxy-tf-all-tx.bilivideo.com", original)
        val native = "https://native-seek-backup.bilivideo.com/upgcxcode/10/20/cached-seek.m4s?token=native"
        val media = session(relay, listOf(native), original, maxNodes = 2)
        val content = ByteArray(500_000) { (it % 239).toByte() }
        run(media, "bytes=0-65535") { request ->
            assertEquals(relay, request.url.toString())
            rangedResponse(request, content)
        }
        val calls = ConcurrentLinkedQueue<Pair<String, String?>>()

        val seek = run(media, "bytes=175000-495000") { request ->
            val url = request.url.toString()
            calls.add(url to request.header("Range"))
            when (url) {
                relay, secondRelay -> response(request, 403)
                native -> rangedResponse(request, content)
                else -> error("Unexpected upstream source: ${request.url.host}")
            }
        }

        assertEquals("HTTP/1.1 206 Partial Content", seek.status)
        assertArrayEquals(content.copyOfRange(175000, 495001), seek.body)
        assertEquals(1, calls.count { it == (native to "bytes=0-65535") })
        assertTrue(calls.any { it.first == relay && it.second != "bytes=0-65535" })
    }

    @Test
    fun cachedSeekRejectsNativeBackupWhenItsReferenceSampleDiffers() {
        val original = "https://native-seek.mcdn.bilivideo.com/upgcxcode/10/20/cached-seek-mismatch.m4s"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val secondRelay = wrap("proxy-tf-all-tx.bilivideo.com", original)
        val native = "https://native-seek-backup.bilivideo.com/upgcxcode/10/20/cached-seek-mismatch.m4s"
        val media = session(relay, listOf(native), original, maxNodes = 2)
        val content = ByteArray(240_000) { (it % 239).toByte() }
        run(media, "bytes=0-65535") { request -> rangedResponse(request, content) }
        val nativeRanges = mutableListOf<String?>()

        val seek = run(media, "bytes=130000-130100") { request ->
            when (request.url.toString()) {
                relay, secondRelay -> response(request, 403)
                native -> {
                    nativeRanges.add(request.header("Range"))
                    rangedResponse(request, ByteArray(content.size))
                }
                else -> error("Unexpected upstream source: ${request.url.host}")
            }
        }

        assertEquals("HTTP/1.1 502 Bad Gateway", seek.status)
        assertEquals(0, seek.body.size)
        assertEquals(listOf("bytes=0-65535"), nativeRanges)
    }

    @Test
    fun rewrittenRelay403PromotesOnlyTheSameRegionAndTrackNativeBackup() {
        val original = primary.replace("test.m4s", "auth-promote.m4s")
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val secondRelay = wrap("proxy-tf-all-tx.bilivideo.com", original)
        val native = original.replace("mirrorali", "mirrorcos") + "?token=native"
        val media = session(relay, listOf(
            native.replace("mirrorcos", "mirrorcosov"),
            native.replace("auth-promote", "other-track"),
            native
        ), original, maxNodes = 2)
        val calls = ConcurrentLinkedQueue<String>()
        val content = ByteArray(300_000) { (it % 251).toByte() }

        val response = run(media) { request ->
            calls.add(request.url.toString())
            when (request.url.toString()) {
                relay, secondRelay -> response(request, 403)
                native -> rangedResponse(request, content)
                else -> error("Unexpected source before native fallback: ${request.url.host}")
            }
        }
        assertArrayEquals(content, response.body)
        assertEquals(listOf(relay, native), calls.take(2))

        val seek = run(media, "bytes=224000-224010") { request ->
            assertEquals(native, request.url.toString())
            rangedResponse(request, content)
        }
        assertArrayEquals(content.copyOfRange(224000, 224011), seek.body)
    }

    @Test
    fun rewrittenRelayDoesNotPromoteNativeBackupAfterNon403Failure() {
        val original = primary.replace("test.m4s", "auth-no-promote.m4s")
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val secondRelay = wrap("proxy-tf-all-tx.bilivideo.com", original)
        val native = original.replace("mirrorali", "mirrorcos")
        val media = session(relay, listOf(native, secondRelay), original, maxNodes = 2)
        val calls = mutableListOf<String>()

        val response = run(media, "bytes=0-0") { request ->
            calls.add(request.url.toString())
            when (request.url.toString()) {
                relay -> response(request, 401)
                secondRelay -> rangedResponse(request, byteArrayOf(9))
                else -> error("Unexpected use of the native fallback")
            }
        }
        assertArrayEquals(byteArrayOf(9), response.body)
        assertEquals(listOf(relay, secondRelay), calls)
    }

    @Test
    fun playbackDiagnosticsCorrelateAuthFallbackAndPassthrough() {
        val previous = DebugEventBuffer.isEnabled
        DebugEventBuffer.setEnabled(true)
        try {
            val primary = primary.replace("test.m4s", "diagnostics.m4s")
            val backup = primary.replace("mirrorali", "mirrorcos")
            val media = session(primary, listOf(backup))

            run(media, "bytes=0-0", responder = {
                if (it.url.toString() == primary) response(it, 403) else rangedResponse(it, byteArrayOf(1))
            })
            val trace = DebugEventBuffer.snapshot().events.mapNotNull { it.playback }
                .filter { it.playbackId == media.diagnosticPlaybackId() }
            assertEquals(1, trace.map { it.requestId }.distinct().size)
            assertEquals(listOf(403, 206), trace.filter { it.stage == PlaybackDebugStage.UPSTREAM }.map { it.status })
            assertEquals(1L, trace.single { it.stage == PlaybackDebugStage.FIRST_BODY }.bytes)
            val end = trace.single { it.stage == PlaybackDebugStage.END }
            assertEquals(PlaybackDebugResult.COMPLETE, end.result)
            assertEquals(206, end.status)
            assertFalse(DebugEventBuffer.snapshot().events.any { it.playback?.line()?.contains(media.sessionId) == true })

            val direct = session(primary.replace("diagnostics", "passthrough"), maxNodes = 1)
            run(direct, "bytes=0-0", responder = { response(it, 200, byteArrayOf(1, 2), contentLength = 2) })
            run(direct, head = true, responder = { response(it, 200, contentLength = 2) })
            val directTraces = DebugEventBuffer.snapshot().events.mapNotNull { it.playback }
                .filter { it.playbackId == direct.diagnosticPlaybackId() }.groupBy { it.requestId }.values.toList()
            assertEquals(2, directTraces.size)
            assertEquals(PlaybackDebugPath.PASSTHROUGH, directTraces[0].single { it.stage == PlaybackDebugStage.END }.path)
            assertEquals(2L, directTraces[0].single { it.stage == PlaybackDebugStage.END }.bytes)
            assertEquals(0L, directTraces[1].single { it.stage == PlaybackDebugStage.END }.bytes)
            assertFalse(directTraces[1].any { it.stage == PlaybackDebugStage.FIRST_BODY })
        } finally {
            DebugEventBuffer.setEnabled(previous)
        }
    }

    @Test
    fun playbackDiagnosticsReportExhaustedCandidatesAndCancelledRequests() {
        val previous = DebugEventBuffer.isEnabled
        DebugEventBuffer.setEnabled(true)
        try {
            val denied = session(primary.replace("test.m4s", "log-denied.m4s?deadline=1000000000"), maxNodes = 1)
            assertEquals("HTTP/1.1 403 Forbidden", run(denied, responder = { response(it, 403) }).status)
            val auth = DebugEventBuffer.snapshot().events.mapNotNull { it.playback }.single {
                it.playbackId == denied.diagnosticPlaybackId() && it.stage == PlaybackDebugStage.UPSTREAM
            }
            assertEquals(PlaybackDebugExpiry.EXPIRED, auth.expiry)
            assertFalse(auth.line().contains("1000000000"))

            val cancelled = session(primary.replace("test.m4s", "log-cancel.m4s"), maxNodes = 1)
            BtrCallRegistry().open(cancelled.sessionId).use { stream ->
                stream.close()
                BtrChunkEngine.pipeStream(
                    cancelled, BtrRangeRequest.Full, false, ByteArrayOutputStream(), stream,
                    3, 128, false, false, 12345, null, null
                ) { _, _ -> error("A cancelled request must not contact the upstream") }
            }
            val disconnected = session(primary.replace("test.m4s", "log-closed.m4s"), maxNodes = 1)
            val closedOutput = object : OutputStream() {
                override fun write(value: Int) {
                    throw BtrDownstreamWriteException(EOFException("fixture downstream disconnected"))
                }
            }
            BtrCallRegistry().open(disconnected.sessionId).use { stream ->
                val error = runCatching {
                    BtrChunkEngine.pipeStream(
                        disconnected, BtrRangeRequest.Full, false, closedOutput, stream,
                        3, 128, false, false, 12345, null, null
                    ) { _, request -> FakeCall(request) { rangedResponse(it, byteArrayOf(1)) } }
                }.exceptionOrNull()
                assertTrue(error is BtrDownstreamWriteException)
            }
            val ends = DebugEventBuffer.snapshot().events.mapNotNull { it.playback }
                .filter { it.stage == PlaybackDebugStage.END }.associateBy { it.playbackId }
            assertEquals(403, ends.getValue(denied.diagnosticPlaybackId()).status)
            assertEquals(PlaybackDebugResult.FAILED, ends.getValue(denied.diagnosticPlaybackId()).result)
            assertEquals(PlaybackDebugResult.CANCELLED, ends.getValue(cancelled.diagnosticPlaybackId()).result)
            assertEquals(PlaybackDebugResult.DOWNSTREAM_CLOSED, ends.getValue(disconnected.diagnosticPlaybackId()).result)
        } finally {
            DebugEventBuffer.setEnabled(previous)
        }
    }

    @Test
    fun expiredBackupsAreDemotedBeforePoolLimitAndRemainUsableAsLastResort() {
        val expired = "$backup?deadline=1600000000"
        val valid = "$backup?expires=4000000000"
        val unknown = "$backup?e=opaque"
        val config = AcceleratorConfig(btrCdnPoolSize = 2)
        fun plan(vararg urls: String) = BtrSessionManager.buildCandidatePlan(primary, urls.toList(), config)
        assertEquals(listOf(valid), plan(expired, valid).backupUrls)
        assertEquals(listOf(unknown), plan(expired, unknown, valid).backupUrls)
        assertEquals(listOf(expired), plan(expired, "$valid&qn=64").backupUrls)
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", primary)
        val native = BtrSessionManager.buildCandidatePlan(relay, listOf(expired, valid), config, originalUrl = primary)
        assertEquals(valid, native.authFallbackUrl)
        val media = session(primary, listOf(expired), maxNodes = 2)
        val data = ByteArray(64) { it.toByte() }
        val result = run(media) {
            if (it.url.toString() == expired) rangedResponse(it, data) else response(it, 403)
        }
        assertArrayEquals(data, result.body)
    }

    @Test
    fun rotationDoesNotPromoteExpiredBackupsOverWorkingPrimary() {
        val expired = "$backup?deadline=1600000000"
        val media = session(primary, listOf(expired), maxNodes = 2)
        val data = ByteArray(640_000) { (it % 251).toByte() }
        val seen = ConcurrentLinkedQueue<String>()
        val result = run(media) {
            seen.add(it.url.toString())
            rangedResponse(it, data)
        }
        assertArrayEquals(data, result.body)
        assertTrue(seen.size > 2)
        assertFalse(expired in seen)
    }

    @Test
    fun headAndTailSeekKeepLongOffsetsAcrossFourGiB() {
        for (total in listOf(3L shl 30, (4L shl 30) + 17)) {
            val media = session("$primary?size=$total", maxNodes = 1)
            val head = run(media, head = true) {
                assertEquals("HEAD", it.method)
                response(it, 200).newBuilder().header("Content-Length", total.toString()).build()
            }
            assertTrue(head.headers, head.headers.contains("Content-Length: $total"))
            assertEquals(0, head.body.size)
            val tail = run(media, "bytes=-8") { request ->
                val span = requireNotNull(BtrRangeRequest.parse(request.header("Range"))?.resolve(total))
                assertTrue(span.length in 1L..131072L)
                val data = ByteArray(span.length.toInt()) { (span.start + it).toByte() }
                response(request, 206, data, "bytes ${span.start}-${span.end}/$total", data.size)
            }
            assertTrue(tail.headers, tail.headers.contains("Content-Range: bytes ${total - 8}-${total - 1}/$total"))
            assertArrayEquals(ByteArray(8) { (total - 8 + it).toByte() }, tail.body)
        }
    }

    @Test
    fun invalidOrTruncatedProbeCannotCommitHeadersOrContaminateBackupBytes() {
        val data = ByteArray(32) { it.toByte() }
        for (range in listOf("bytes 0-31/*", "bytes 1-31/32", "bytes 0-31/32")) {
            val media = session(primary, listOf(backup), maxNodes = 2)
            val result = run(media) {
                if (it.url.toString() == primary) {
                    val size = if (range == "bytes 0-31/32") 31 else 32
                    response(it, 206, ByteArray(size) { -1 }, range, 32)
                } else rangedResponse(it, data)
            }
            assertTrue(media.isUrlRejected(primary))
            assertEquals("HTTP/1.1 200 OK", result.status)
            assertArrayEquals(data, result.body)
        }
    }

    @Test
    fun changedChunkTotalCannotBeSplicedIntoVerifiedStream() {
        val media = session(primary, listOf(backup), maxNodes = 2)
        val data = ByteArray(180_000) { it.toByte() }
        val sample = BtrMediaSample(data.size.toLong(), 0, data.copyOf(65_536))
        media.cacheSample(sample, "video/mp4", primary, BtrVerifiedResource(primary.toHttpUrl()))
            .markVerified(backup, BtrVerifiedResource(backup.toHttpUrl()))
        val seek = run(media, "bytes=130000-130099") {
            if (it.url.toString() == primary) {
                response(it, 206, ByteArray(100) { -1 }, "bytes 130000-130099/180001", 100)
            } else rangedResponse(it, data)
        }
        assertTrue(media.isUrlRejected(primary))
        assertTrue(seek.headers.contains("Content-Range: bytes 130000-130099/180000"))
        assertArrayEquals(data.copyOfRange(130000, 130100), seek.body)
    }

    @Test
    fun normalSingleByteSuffixAndUnsatisfiableRangesHaveAccurateHeadersAndPayloads() {
        val content = ByteArray(32) { it.toByte() }
        val source: (Request) -> Response = { rangedResponse(it, content) }
        val session = session(primary, listOf(backup))

        val whole = run(session, responder = source)
        assertEquals("HTTP/1.1 200 OK", whole.status)
        assertFalse(whole.headers.contains("Content-Range:"))
        assertArrayEquals(content, whole.body)

        val first = run(session, "bytes=0-0", responder = source)
        assertEquals("HTTP/1.1 206 Partial Content", first.status)
        assertTrue(first.headers.contains("Content-Range: bytes 0-0/32"))
        assertTrue(first.headers.contains("Content-Length: 1"))
        assertArrayEquals(content.copyOf(1), first.body)

        val suffix = run(session, "bytes=-3", responder = source)
        assertTrue(suffix.headers.contains("Content-Range: bytes 29-31/32"))
        assertArrayEquals(content.copyOfRange(29, 32), suffix.body)

        val invalid = run(session, "bytes=32-", responder = { error("Known length must resolve before requesting upstream") })
        assertEquals("HTTP/1.1 416 Range Not Satisfiable", invalid.status)
        assertTrue(invalid.headers.contains("Content-Range: bytes */32"))
        assertEquals(0, invalid.body.size)
        assertNull(BtrRangeRequest.parse("bytes=-0"))
        assertNull(BtrRangeRequest.parse("bytes=999999999999999999999-"))
    }

    @Test
    fun nativeRequestsAvoidSyntheticWebRefererAndKeepValidatedPlayerReferer() {
        val mobileUrl = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/10/20/app.m4s?platform=android_64"
        val stream = session(mobileUrl)
        val requests = mutableListOf<Request>()
        val responder: (Request) -> Response = {
            requests.add(it)
            rangedResponse(it, byteArrayOf(1))
        }

        run(stream, "bytes=0-0", responder = responder)
        assertNull(requests.removeAt(0).header("Referer"))
        run(stream, "bytes=0-0", referer = "https://www.bilibili.com@evil.example/path", responder = responder)
        assertNull(requests.removeAt(0).header("Referer"))
        run(stream, "bytes=0-0", referer = "https://www.bilibili.com/video/BVExample?token=secret#fragment", responder = responder)
        assertEquals("https://www.bilibili.com/video/BVExample", requests.removeAt(0).header("Referer"))
    }

    @Test
    fun webRefererIsRetainedForWebAndDroppedOnNativeRedirect() {
        val mobileUrl = "$backup?platform=ios"
        val requests = mutableListOf<Request>()
        val responder: (Request) -> Response = {
            requests.add(it)
            if (it.url.toString() == primary) response(it, 302, location = mobileUrl)
            else rangedResponse(it, byteArrayOf(1))
        }
        val response = run(session(primary), "bytes=0-0", responder = responder)
        assertEquals("HTTP/1.1 206 Partial Content", response.status)
        assertEquals("https://www.bilibili.com/", requests[0].header("Referer"))
        assertNull(requests[1].header("Referer"))
    }

    @Test
    fun nonRangeFallbackStreamsTheSuccessfulResponseAndHeadSendsNoBody() {
        val content = "backup contents".toByteArray()
        val requests = mutableListOf<Request>()
        val responder: (Request) -> Response = { request ->
            requests.add(request)
            if (request.url.toString() == primary) response(request, 404)
            else response(request, 200, content, contentLength = content.size)
        }

        val session = session(primary, listOf(backup))
        val response = run(session, "bytes=0-", responder = responder)
        assertEquals(listOf(primary, backup), requests.map { it.url.toString() })
        assertEquals("HTTP/1.1 200 OK", response.status)
        assertArrayEquals(content, response.body)

        requests.clear()
        val head = run(session, "bytes=0-0", head = true, responder = responder)
        assertEquals(listOf("HEAD", "HEAD"), requests.map { it.method })
        assertTrue(requests.all { it.header("Range") == null })
        assertTrue(head.headers.contains("Content-Length: " + content.size))
        assertEquals(0, head.body.size)
    }

    @Test
    fun headCanUseMetadataProbeIfUpstreamRejectsHead() {
        val bytes = ByteArray(42)
        val methods = mutableListOf<String>()
        val result = run(session(primary, maxNodes = 1), head = true, responder = {
            methods.add(it.method)
            if (it.method == "HEAD") response(it, 405) else rangedResponse(it, bytes)
        })
        assertEquals(listOf("HEAD", "GET"), methods)
        assertTrue(result.headers.contains("Content-Length: 42"))
        assertEquals(0, result.body.size)
    }

    @Test
    fun relayFailureUsesSafeUnwrappedOriginAndCooldownDoesNotRepeatTheRelay() {
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", primary)
        val session = session(relay, original = relay, maxNodes = 1)
        val requests = mutableListOf<String>()
        val content = ByteArray(32) { it.toByte() }
        try {
            val responder: (Request) -> Response = {
                val url = it.url.toString()
                requests.add(url)
                if (url == relay) response(it, 403) else rangedResponse(it, content)
            }
            val initial = run(session, "bytes=0-0", responder = responder)
            assertEquals(listOf(relay, primary), requests)
            assertArrayEquals(content.copyOf(1), initial.body)
            requests.clear()
            assertEquals("HTTP/1.1 206 Partial Content", run(session, "bytes=1-1", responder = responder).status)
            assertEquals(listOf(primary), requests)
        } finally {
            session.clearDirectFallback()
        }
    }

    @Test
    fun failedDirectCooldownTriesTheRelayWithoutRepeatingTheDirectUrl() {
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", primary)
        val session = session(relay, maxNodes = 1)
        val requests = mutableListOf<String>()
        try {
            session.armDirectFallback()
            val result = run(session, "bytes=0-0", responder = {
                requests.add(it.url.toString())
                response(it, 404)
            })
            assertEquals("HTTP/1.1 502 Bad Gateway", result.status)
            assertEquals(listOf(primary, relay), requests)
            assertFalse(session.isDirectFallbackActive())
        } finally {
            session.clearDirectFallback()
        }
    }

    @Test
    fun alternateRelayWithIdenticalWrappedMediaCanSupplyTheProbe() {
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", primary)
        val requested = mutableListOf<String>()
        val content = "alternate relay".toByteArray()
        val result = run(session(relay), responder = {
            requested.add(it.url.host)
            if (it.url.host == "proxy-tf-all-ws.bilivideo.com") response(it, 404) else rangedResponse(it, content)
        })
        assertEquals(listOf("proxy-tf-all-ws.bilivideo.com", "proxy-tf-all-tx.bilivideo.com"), requested)
        assertArrayEquals(content, result.body)
    }

    @Test
    fun unboundRelayBackupsMatchInnerTrackAndAmbiguousSessionsAreSkipped() {
        val other = primary.replace("test.m4s", "other-30280.m4s")
        val one = session(wrap("proxy-tf-all-ws.bilivideo.com", primary), maxNodes = 2)
        val two = session(wrap("proxy-tf-all-ws.bilivideo.com", other), maxNodes = 2)
        val oneBackups = one.backupUrls
        val intended = wrap("proxy-tf-all-hw.bilivideo.com", other)
        BtrSessionManager.updateBackupsByCandidateUrls(listOf(intended))
        assertEquals(oneBackups, one.backupUrls)
        assertEquals(listOf(intended), two.backupUrls)
        val competing = session(two.primaryUrl, maxNodes = 2)
        val competingBackups = competing.backupUrls
        BtrSessionManager.updateBackupsByCandidateUrls(listOf(wrap("proxy-tf-all-tx.bilivideo.com", other)))
        assertEquals(listOf(intended), two.backupUrls)
        assertEquals(competingBackups, competing.backupUrls)
    }

    @Test
    fun authFailureDoesNotBlockAnotherMediaUsingSameHost() {
        val denied = session(primary, maxNodes = 1)
        val allowed = session(primary.replace("test.m4s", "allowed.m4s"), maxNodes = 1)
        assertEquals("HTTP/1.1 403 Forbidden", run(denied, responder = { response(it, 403) }).status)
        val content = "allowed".toByteArray()
        assertArrayEquals(content, run(allowed, responder = { rangedResponse(it, content) }).body)
    }

    @Test
    fun exhaustedProbeKeepsAuthAndHttpFailureCausesAcrossRoutes() {
        val denied = primary.replace("mirrorali", "auth-a").replace("test.m4s", "auth-mixed.m4s")
        val unavailable = denied.replace("auth-a", "auth-b")
        val previous = DebugEventBuffer.isEnabled
        DebugEventBuffer.setEnabled(true)
        val before = DebugEventBuffer.snapshot().events.size
        try {
            val result = run(session(denied, listOf(unavailable)), responder = {
                response(it, if (it.url.toString() == denied) 403 else 503)
            })
            assertEquals("HTTP/1.1 502 Bad Gateway", result.status)
            val events = DebugEventBuffer.snapshot().events.drop(before)
            assertTrue(events.any { it.message == "probe_failed candidates=2 failure=auth+http" })
        } finally {
            DebugEventBuffer.setEnabled(previous)
        }
    }

    @Test
    fun onlyExplicitForbiddenFromEveryRouteBeforeTheGetResponseTriggersRefresh() {
        val a = primary.replace("mirrorali", "auth-proof-a")
        val b = a.replace("auth-proof-a", "auth-proof-b")
        val both = session(a, listOf(b))
        val requests = mutableListOf<String>()
        val auth = run(both, responder = {
            requests.add(it.url.toString())
            response(it, 403)
        })
        assertEquals(listOf(a, b), requests)
        assertEquals("HTTP/1.1 403 Forbidden", auth.status)
        assertEquals(0, auth.body.size)
        assertEquals("HTTP/1.1 502 Bad Gateway", run(both, responder = {
            error("Previously rejected URLs are not proof for the next request")
        }).status)

        val mixed = session(a, listOf(b))
        assertEquals("HTTP/1.1 502 Bad Gateway", run(mixed, responder = {
            response(it, if (it.url.toString() == a) 403 else 401)
        }).status)
        val head = session(a, maxNodes = 1)
        assertEquals("HTTP/1.1 502 Bad Gateway", run(head, head = true, responder = { response(it, 403) }).status)
    }

    @Test(timeout = 5000)
    fun stalledRangeProbeBodyTimesOutAndTheBackupStillServes() {
        val a = primary.replace("mirrorali", "probe-timeout-a")
        val b = a.replace("probe-timeout-a", "probe-timeout-b")
        val cancelled = CountDownLatch(1)
        val result = run(session(a, listOf(b)), "bytes=0-0", probeTimeoutMs = 500, createCall = { request ->
            if (request.url.toString() == a) {
                object : Call by FakeCall(request, {
                    response(request, 206, contentRange = "bytes 0-0/1", contentLength = 1).newBuilder()
                        .body(oneByteBody {
                            assertTrue("Probe cancellation must interrupt the sampled body", cancelled.await(2, TimeUnit.SECONDS))
                            throw SocketTimeoutException("probe cancelled")
                        }).build()
                }) {
                    override fun cancel() = cancelled.countDown()
                }
            } else FakeCall(request) { rangedResponse(it, byteArrayOf(23)) }
        }, responder = { error("Custom call required") })
        assertEquals("HTTP/1.1 206 Partial Content", result.status)
        assertArrayEquals(byteArrayOf(23), result.body)
        assertEquals(0L, cancelled.count)
    }

    @Test(timeout = 5000)
    fun rangeIgnored200CanOutliveProbeDeadlineWithoutCancellation() {
        val untouched = CountDownLatch(1)
        val media = session(primary.replace("mirrorali", "probe-full-stream"), maxNodes = 1)
        val result = run(media, "bytes=0-0", probeTimeoutMs = 300, createCall = { request ->
            object : Call by FakeCall(request, {
                response(request, 200, contentLength = 1).newBuilder().body(oneByteBody {
                    assertFalse("Full stream must outlive the probe deadline", untouched.await(500, TimeUnit.MILLISECONDS))
                    42
                }).build()
            }) {
                override fun cancel() = untouched.countDown()
            }
        }, responder = { error("Custom call required") })
        assertEquals("HTTP/1.1 200 OK", result.status)
        assertArrayEquals(byteArrayOf(42), result.body)
        assertEquals(1L, untouched.count)
    }

    @Test
    fun unsafeRedirectIsRejectedBeforeCreatingAnotherCall() {
        val calls = mutableListOf<String>()
        val result = run(session(primary, maxNodes = 1), responder = {
            calls.add(it.url.host)
            response(it, 302, location = "https://example.com/untrusted")
        })
        assertEquals("HTTP/1.1 502 Bad Gateway", result.status)
        assertEquals(listOf(primary.toHttpUrl().host), calls)
    }

    @Test
    fun explicitBackupCannotSupplyChunksBeforeMatchingTheOriginalSample() {
        val primaryUrl = primary.replace("mirrorali", "sample-origin")
        val backupUrl = primaryUrl.replace("sample-origin", "sample-alternate")
        val data = ByteArray(300_000) { (it % 251).toByte() }
        val backupRequests = ConcurrentLinkedQueue<String>()
        val result = run(session(primaryUrl, listOf(backupUrl), maxNodes = 2)) { request ->
            val range = request.header("Range").orEmpty()
            when {
                request.url.toString() == backupUrl -> {
                    backupRequests.add(range)
                    rangedResponse(request, ByteArray(data.size))
                }
                range == "bytes=0-131071" -> rangedResponse(request, data)
                else -> response(request, 403)
            }
        }

        assertArrayEquals(data.copyOfRange(0, 131_072), result.body)
        assertEquals(listOf("bytes=0-65535"), backupRequests.toList())
    }

    @Test
    fun matchingExplicitBackupIsVerifiedOnceAndServesRemainingChunks() {
        val primaryUrl = primary.replace("mirrorali", "matching-origin")
        val backupUrl = primaryUrl.replace("matching-origin", "matching-alternate")
        val data = ByteArray(500_000) { (it % 251).toByte() }
        val backupRequests = ConcurrentLinkedQueue<String>()
        val result = run(session(primaryUrl, listOf(backupUrl), maxNodes = 2)) { request ->
            val range = request.header("Range").orEmpty()
            when {
                request.url.toString() == backupUrl -> {
                    backupRequests.add(range)
                    rangedResponse(request, data)
                }
                range == "bytes=0-131071" -> rangedResponse(request, data)
                else -> response(request, 403)
            }
        }

        assertArrayEquals(data, result.body)
        assertEquals(1, backupRequests.count { it == "bytes=0-65535" })
        assertTrue(backupRequests.size > 2)
    }

    @Test
    fun synthesizedMirrorCannotSupplyChunksBeforeMatchingTheOriginalSample() {
        val data = ByteArray(900_000) { (it % 251).toByte() }
        val calls = ConcurrentLinkedQueue<Request>()
        val session = session(primary, maxNodes = 2)
        val result = run(session, responder = {
            calls.add(it)
            if (it.url.toString() == primary) rangedResponse(it, data)
            else rangedResponse(it, ByteArray(data.size))
        })
        assertArrayEquals(data, result.body)
        val mirrorCalls = calls.filter { it.url.toString() != primary }
        assertEquals("bytes=0-131071", calls.peek()?.header("Range"))
        assertEquals(1, mirrorCalls.size)
        assertEquals("bytes=0-65535", mirrorCalls.single().header("Range"))
    }

    @Test(timeout = 4000)
    fun saturatedHostDoesNotBlockAnAvailableBackup() {
        val bytes = ByteArray(65_537) { it.toByte() }
        val session = session(primary, listOf(backup))
        session.totalLength = bytes.size.toLong()
        session.routeMetrics.record(primary, 65_536, 100_000_000L)
        val requests = mutableListOf<String>()
        BtrCallRegistry().open("held-host-slots").use { holder ->
            val leases = List(4) {
                requireNotNull(BtrHttpClient.acquireHost(primary.toHttpUrl().host, false, holder, wait = false))
            }
            try {
                val result = run(session, "bytes=1-", responder = {
                    requests.add(it.url.toString())
                    rangedResponse(it, bytes)
                })
                assertArrayEquals(bytes.copyOfRange(1, bytes.size), result.body)
                assertEquals(listOf(backup), requests)
            } finally {
                leases.forEach { it.close() }
            }
        }
    }

    @Test
    fun probeAndHeadUseAnIdleSignedBackup() {
        val content = ByteArray(65_536) { it.toByte() }
        val calls = mutableListOf<Pair<String, String>>()
        BtrCallRegistry().open("held-probe-host").use { holder ->
            val leases = List(4) {
                requireNotNull(BtrHttpClient.acquireHost(primary.toHttpUrl().host, false, holder, wait = false))
            }
            try {
                val responder: (Request) -> Response = {
                    calls.add(it.method to it.url.toString())
                    if (it.method == "HEAD") response(it, 200, contentLength = content.size)
                    else rangedResponse(it, content)
                }
                val head = run(session(primary, listOf(backup)), head = true, responder = responder)
                assertEquals("HTTP/1.1 200 OK", head.status)
                assertArrayEquals(content, run(session(primary, listOf(backup)), "bytes=0-65535", responder = responder).body)
                assertEquals(listOf("HEAD" to backup, "GET" to backup), calls)
            } finally {
                leases.forEach { it.close() }
            }
        }
    }

    @Test(timeout = 4500)
    fun probeStopsWaitingWhenEveryCandidateIsBusy() {
        BtrCallRegistry().open("held-only-probe-host").use { holder ->
            val leases = List(4) {
                requireNotNull(BtrHttpClient.acquireHost(primary.toHttpUrl().host, false, holder, wait = false))
            }
            try {
                val result = run(session(primary, maxNodes = 1), "bytes=0-15") {
                    error("The upstream slot is occupied")
                }
                assertEquals("HTTP/1.1 502 Bad Gateway", result.status)
            } finally {
                leases.forEach { it.close() }
            }
        }
    }

    @Test
    fun measuredRoutesLeadAndUnknownRoutesGetLimitedTrials() {
        val metrics = BtrRouteMetrics()
        val now = 1_000_000_000L
        val candidates = listOf("slow", "unmeasured", "fast")
        metrics.record("slow", 65_536, 3_000_000_000L, now)
        metrics.record("fast", 65_536, 100_000_000L, now)
        assertEquals(listOf("fast", "unmeasured", "slow"), metrics.order(candidates, 0, now))
        assertEquals("unmeasured", metrics.order(candidates, 1, now).first())
        assertEquals("fast", metrics.order(candidates, 2, now).first())
        metrics.record("fast", 12, 1, now + 59_000_000_000L)
        assertEquals(candidates, metrics.order(candidates, 0, now + 60_000_000_000L))
    }

    @Test
    fun responseTimeoutOnOneMediaLeavesOtherMediaOnSameCdnAvailable() {
        val failed = session(primary, maxNodes = 1)
        val allowed = session(primary.replace("test.m4s", "same-host.m4s"), maxNodes = 1)
        val result = run(failed, responder = { throw SocketTimeoutException("read stalled") })
        assertEquals("HTTP/1.1 502 Bad Gateway", result.status)
        val content = "same CDN is healthy".toByteArray()
        assertArrayEquals(content, run(allowed, responder = { rangedResponse(it, content) }).body)
        failed.clearDirectFallback()
    }

    @Test
    fun alternateCdnFetchesTheWholeChunkEvenWithTheSameStrongTag() {
        val tag = "\"signed-representation\""
        val data = ByteArray(131_080) { (it % 241).toByte() }
        val requests = mutableListOf<Request>()
        val session = session(primary, listOf(backup))
        session.totalLength = data.size.toLong()
        val result = run(session, "bytes=4-131075", responder = { request ->
            requests.add(request)
            if (request.url.toString() == primary) interrupted(request, data, tag)
            else rangedResponse(request, data).newBuilder().header("ETag", tag).build()
        })
        assertArrayEquals(data.copyOfRange(4, 131_076), result.body)
        assertEquals(listOf("bytes=4-131075", "bytes=4-131075"), requests.map { it.header("Range") })
        assertNull(requests.last().header("If-Range"))
    }

    @Test
    fun singleRelayResumesTheTailOnTheSameUrl() {
        val tag = "\"single-relay\""
        val data = ByteArray(131_080) { (it % 241).toByte() }
        val original = "$primary?os=mcdn"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val media = session(relay, original = original, maxNodes = 1)
        media.totalLength = data.size.toLong()
        val requests = mutableListOf<Request>()
        val result = run(media, "bytes=4-131075") { request ->
            requests.add(request)
            if (requests.size == 1) interrupted(request, data, tag)
            else rangedResponse(request, data).newBuilder().header("ETag", tag).build()
        }
        assertEquals("HTTP/1.1 206 Partial Content", result.status)
        assertArrayEquals(data.copyOfRange(4, 131_076), result.body)
        assertEquals(listOf(relay, relay), requests.map { it.url.toString() })
        assertEquals(listOf("bytes=4-131075", "bytes=65540-131075"), requests.map { it.header("Range") })
        assertEquals(tag, requests.last().header("If-Range"))
    }

    @Test
    fun invalidSingleRelayResumeFailsBeforeCommittingHeadersAndAllowsNewRequest() {
        val data = ByteArray(131_080) { it.toByte() }
        val original = "$primary?os=mcdn"
        val media = session(wrap("proxy-tf-all-ws.bilivideo.com", original), original = original, maxNodes = 1)
        media.totalLength = data.size.toLong()
        val requests = mutableListOf<Request>()
        val result = run(media, "bytes=4-131075") { request ->
            requests.add(request)
            if (requests.size == 1) interrupted(request, data, "\"original\"")
            else rangedResponse(request, data).newBuilder().header("ETag", "\"different\"").build()
        }
        assertEquals("HTTP/1.1 502 Bad Gateway", result.status)
        assertEquals(0, result.body.size)
        assertEquals(2, requests.size)
        assertArrayEquals(
            data.copyOfRange(4, 131_076),
            run(media, "bytes=4-131075") { rangedResponse(it, data) }.body
        )
    }

    @Test
    fun partialTransferReportsFailedWithRequestedAndDeliveredBytes() {
        val data = ByteArray(262_144)
        val media = session(primary, maxNodes = 1)
        val previouslyEnabled = DebugEventBuffer.isEnabled
        DebugEventBuffer.setEnabled(true)
        val eventCount = DebugEventBuffer.snapshot().events.size
        try {
            val result = run(media, "bytes=0-262143") {
                if (it.header("Range") == "bytes=0-131071") rangedResponse(it, data)
                else response(it, 403)
            }
            assertTrue(result.headers.contains("Content-Length: 262144"))
            assertEquals(131_072, result.body.size)
            val events = DebugEventBuffer.snapshot().events.drop(eventCount).map { it.message }
            assertTrue(events.any {
                it.startsWith("stream-failed") && it.contains("bytes=131072") && it.contains("requested=262144")
            })
            assertFalse(events.any { it.startsWith("stream-complete") })
        } finally {
            DebugEventBuffer.setEnabled(previouslyEnabled)
        }
    }

    @Test
    fun differentTagOnAlternateCdnAlsoStartsWithTheWholeChunk() {
        val data = ByteArray(131_080) { (it % 241).toByte() }
        val requests = mutableListOf<Request>()
        val session = session(primary, listOf(backup))
        session.totalLength = data.size.toLong()
        val result = run(session, "bytes=4-131075", responder = { request ->
            requests.add(request)
            if (request.url.toString() == primary) interrupted(request, data, "\"original\"")
            else rangedResponse(request, data).newBuilder().header("ETag", "\"other\"").build()
        })
        assertArrayEquals(data.copyOfRange(4, 131_076), result.body)
        assertEquals(listOf("bytes=4-131075", "bytes=4-131075"), requests.map { it.header("Range") })
        assertNull(requests.last().header("If-Range"))
    }

    @Test
    fun foreignChunkWithMatchingTagCannotOverwriteTheSavedPrefix() {
        val primaryUrl = primary.replace("mirrorali", "resume-origin")
        val backupUrl = primaryUrl.replace("resume-origin", "resume-alternate")
        val tag = "\"reused-tag\""
        val original = ByteArray(131_080) { it.toByte() }
        val foreign = ByteArray(original.size) { (original[it] + 1).toByte() }
        val media = session(primaryUrl, listOf(backupUrl))
        media.totalLength = original.size.toLong()
        val calls = mutableListOf<Request>()

        val result = run(media, "bytes=4-131075") {
            calls.add(it)
            when {
                it.url.toString() == backupUrl -> rangedResponse(it, foreign).newBuilder().header("ETag", tag).build()
                it.header("If-Range") == null -> interrupted(it, original, tag)
                else -> rangedResponse(it, original).newBuilder().header("ETag", tag).build()
            }
        }
        assertArrayEquals(original.copyOfRange(4, 131_076), result.body)
        assertEquals(listOf(primaryUrl, backupUrl, primaryUrl), calls.map { it.url.toString() })
        assertEquals(listOf("bytes=4-131075", "bytes=4-131075", "bytes=65540-131075"), calls.map { it.header("Range") })
        assertNull(calls[1].header("If-Range"))
        assertEquals(tag, calls[2].header("If-Range"))
    }

    @Test
    fun cachedSeekPreserves403WhenAllEligibleRoutesAreForbidden() {
        val original = "https://seek-auth.mcdn.bilivideo.com/upgcxcode/10/20/seek-auth.m4s"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val native = "https://seek-auth-backup.bilivideo.com/upgcxcode/10/20/seek-auth.m4s"
        val media = session(relay, listOf(native), original, maxNodes = 2)
        val data = ByteArray(240_000) { it.toByte() }
        val sample = BtrMediaSample(data.size.toLong(), 0, data.copyOf(65_536))
        media.cacheSample(sample, "video/mp4", relay, BtrVerifiedResource(relay.toHttpUrl()))

        val seek = run(media, "bytes=130000-130099") { response(it, 403) }

        assertEquals("HTTP/1.1 403 Forbidden", seek.status)
        assertEquals(0, seek.body.size)
    }

    @Test
    fun repeatedSeekCanUseNativeFallbackWhilePrimaryIsInAuthCooldown() {
        val original = "https://seek-recover.mcdn.bilivideo.com/upgcxcode/10/20/seek-recover.m4s"
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", original)
        val native = "https://seek-recover-backup.bilivideo.com/upgcxcode/10/20/seek-recover.m4s"
        val media = session(relay, listOf(native), original, maxNodes = 2)
        val data = ByteArray(240_000) { it.toByte() }
        val sample = BtrMediaSample(data.size.toLong(), 0, data.copyOf(65_536))
        media.cacheSample(sample, "video/mp4", relay, BtrVerifiedResource(relay.toHttpUrl()))
        val first = run(media, "bytes=130000-130099") {
            response(it, if (it.url.toString() == relay) 403 else 404)
        }
        assertEquals("HTTP/1.1 502 Bad Gateway", first.status)

        val next = run(media, "bytes=130000-130099") {
            if (it.url.toString() == native) rangedResponse(it, data) else response(it, 404)
        }

        assertEquals("HTTP/1.1 206 Partial Content", next.status)
        assertArrayEquals(data.copyOfRange(130000, 130100), next.body)
    }

    @Test
    fun coldSeekTriesRangeCapableBackupBeforeForwardingWholeBody() {
        val initial = primary.replace("test.m4s", "cold-range.m4s")
        val alternate = backup.replace("test.m4s", "cold-range.m4s")
        val media = session(initial, listOf(alternate), maxNodes = 2)
        val bytes = ByteArray(180_000) { it.toByte() }

        val seek = run(media, "bytes=1000-1099") {
            if (it.url.toString() == initial) response(it, 200, bytes) else rangedResponse(it, bytes)
        }

        assertEquals("HTTP/1.1 206 Partial Content", seek.status)
        assertArrayEquals(bytes.copyOfRange(1000, 1100), seek.body)
    }

    @Test
    fun ordinaryChunkCannotUseAnotherFinalResourceAfterSampleVerification() {
        val origin = primary.replace("test.m4s", "verified-redirect.m4s")
        val verified = origin.replace("mirrorali", "verified-edge")
        val unexpected = origin.replace("mirrorali", "changed-edge")
        val media = session(origin, maxNodes = 1)
        val data = ByteArray(180_000) { it.toByte() }
        val sample = BtrMediaSample(data.size.toLong(), 0, data.copyOf(65_536))
        media.cacheSample(sample, "video/mp4", origin, BtrVerifiedResource(verified.toHttpUrl(), "\"sample\""))

        val seek = run(media, "bytes=130000-130099") {
            if (it.url.toString() == origin) response(it, 302, location = unexpected)
            else rangedResponse(it, ByteArray(data.size)).newBuilder().header("ETag", "\"sample\"").build()
        }

        assertEquals("HTTP/1.1 502 Bad Gateway", seek.status)
        assertEquals(0, seek.body.size)
    }

    @Test
    fun changedRedirectTargetCannotFinishAnOldResourceTail() {
        val origin = primary.replace("mirrorali", "resume-redirect")
        val first = origin.replace("resume-redirect", "resume-edge-a")
        val second = origin.replace("resume-redirect", "resume-edge-b")
        val data = ByteArray(131_080) { it.toByte() }
        val tag = "\"redirect-tag\""
        val media = session(origin, maxNodes = 1)
        media.totalLength = data.size.toLong()

        val result = run(media, "bytes=4-131075") {
            when (it.url.toString()) {
                origin -> response(it, 302, location = if (it.header("If-Range") == null) first else second)
                first -> interrupted(it, data, tag)
                else -> rangedResponse(it, data).newBuilder().header("ETag", tag).build()
            }
        }
        assertEquals("HTTP/1.1 502 Bad Gateway", result.status)
        assertEquals(0, result.body.size)
    }

    @Test(timeout = 6500)
    fun cachedRangeRequestStopsWaitingWhenBothCdnSlotsStayOccupied() {
        val a = primary.replace("mirrorali", "chunk-slots-a")
        val b = a.replace("chunk-slots-a", "chunk-slots-b")
        BtrCallRegistry().open("held-cached-range-hosts").use { holder ->
            val leases = listOf(a, b).flatMap { url ->
                List(4) { requireNotNull(BtrHttpClient.acquireHost(url.toHttpUrl().host, false, holder, wait = false)) }
            }
            try {
                val media = session(a, listOf(b))
                media.totalLength = 100
                val result = run(media, "bytes=1-9") { error("All upstream slots are held") }
                assertEquals("HTTP/1.1 502 Bad Gateway", result.status)
                assertNull(BtrSessionManager.activeDirectFallback(media.originalUrl))
            } finally {
                leases.forEach { it.close() }
            }
        }
    }

    @Test(timeout = 4500)
    fun saturatedDirectFallbackReturnsToAnAvailableRelay() {
        val direct = primary.replace("mirrorali", "held-direct-fallback")
        val relay = wrap("proxy-tf-all-ws.bilivideo.com", direct)
        val media = session(relay, original = direct, maxNodes = 1)
        val data = byteArrayOf(9)
        BtrCallRegistry().open("held-direct-fallback-host").use { holder ->
            val leases = List(4) {
                requireNotNull(BtrHttpClient.acquireHost(direct.toHttpUrl().host, false, holder, wait = false))
            }
            try {
                media.armDirectFallback()
                val result = run(media, "bytes=0-0") {
                    assertEquals(relay, it.url.toString())
                    rangedResponse(it, data)
                }
                assertEquals("HTTP/1.1 206 Partial Content", result.status)
                assertArrayEquals(data, result.body)
            } finally {
                media.clearDirectFallback()
                leases.forEach { it.close() }
            }
        }
    }

    private fun interrupted(request: Request, content: ByteArray, tag: String): Response {
        val range = requireNotNull(BtrRangeRequest.parse(request.header("Range"))?.resolve(content.size.toLong()))
        val prefix = Buffer().write(content, range.start.toInt(), 65_536)
        val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (prefix.exhausted()) throw EOFException("fixture disconnected")
                return prefix.read(sink, byteCount)
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        val truncated = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = range.length
            override fun source(): BufferedSource = source
        }
        return rangedResponse(request, content).newBuilder().header("ETag", tag).body(truncated).build()
    }

    @Test
    fun headerDeadlineIsAbsoluteAndDoesNotExpireAnIdleWriter() {
        Socket().use { socket ->
            val client = BtrDownstream(socket, timeoutNanos = 50L, clock = { 100L })
            client.expireIfOverdue(149L)
            assertFalse(socket.isClosed)
            client.expireIfOverdue(150L)
            assertTrue(socket.isClosed)
        }
        Socket().use { socket ->
            val client = BtrDownstream(socket, timeoutNanos = 50L, clock = { 100L })
            client.headersRead()
            client.expireIfOverdue(500L)
            assertFalse(socket.isClosed)
        }
    }

    @Test(timeout = 4000)
    fun blockedWriteIsReleasedWhenDownstreamDeadlineExpires() {
        val writing = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val socket = object : Socket() {
            override fun getOutputStream(): OutputStream = object : OutputStream() {
                override fun write(value: Int) {
                    writing.countDown()
                    closed.await()
                }
            }
            override fun close() {
                closed.countDown()
                super.close()
            }
        }
        BtrDownstream(socket, timeoutNanos = 50L, clock = { 100L }).use { client ->
            client.headersRead()
            Thread {
                try {
                    client.outputStream().write(1)
                } finally {
                    finished.countDown()
                }
            }.apply { isDaemon = true }.start()
            assertTrue(writing.await(1, TimeUnit.SECONDS))
            client.expireIfOverdue(149L)
            assertFalse(socket.isClosed)
            client.expireIfOverdue(150L)
            assertTrue(finished.await(1, TimeUnit.SECONDS))
            assertTrue(socket.isClosed)
        }
    }

    private fun session(
        url: String,
        backups: List<String> = emptyList(),
        original: String = url,
        maxNodes: Int = 3
    ): BtrMediaSession {
        val id = BtrSessionManager.register(url, backups, config = AcceleratorConfig(btrCdnPoolSize = maxNodes), originalUrl = original)
        return requireNotNull(BtrSessionManager.get(id))
    }

    private fun wrap(host: String, url: String) =
        "https://$host/".toHttpUrl().newBuilder().addQueryParameter("url", url).build().toString()

    private data class LocalResponse(val headers: String, val body: ByteArray) {
        val status get() = headers.substringBefore("\r\n")
    }

    @Test
    fun genericPlayerUserAgentReusesTheLastUsableAgentInThisSession() {
        val media = session(primary.replace("test.m4s", "ua-filter.m4s"), maxNodes = 1)
        val content = ByteArray(1024) { (it % 251).toByte() }
        val seenAgents = mutableListOf<String?>()

        fun request(userAgent: String?): String? {
            seenAgents.clear()
            run(media, range = "bytes=0-1023", userAgent = userAgent) { req ->
                seenAgents += req.header("User-Agent")
                rangedResponse(req, content)
            }
            return seenAgents.single()
        }

        assertTrue(request("stagefright/1.2")?.contains("BiliApp/") == true)
        assertNull(media.userAgent)

        val customAgent = "Mozilla/5.0 BiliDroid/8.1.0 (custom)"
        assertEquals(customAgent, request(customAgent))
        assertEquals(customAgent, request("Lavf/58.76.100"))
        assertEquals(customAgent, request(null))
    }

    @Test
    fun validatedPlayerRefererIsReusedAcrossRequestsInSameSession() {
        val nativeUrl = "$primary?platform=android"
        val media = session(nativeUrl, maxNodes = 1)
        val content = byteArrayOf(7)
        val seenReferers = mutableListOf<String?>()
        val responder: (Request) -> Response = { req ->
            seenReferers += req.header("Referer")
            rangedResponse(req, content)
        }

        run(media, "bytes=0-0", referer = null, responder = responder)
        assertNull(seenReferers.removeAt(0))
        assertNull(media.observedPlayerReferer)

        run(media, "bytes=0-0", referer = "https://www.bilibili.com/video/BV1test?secret=1#frag", responder = responder)
        assertEquals("https://www.bilibili.com/video/BV1test", seenReferers.removeAt(0))
        assertEquals("https://www.bilibili.com/video/BV1test", media.observedPlayerReferer)

        run(media, "bytes=0-0", referer = null, responder = responder)
        assertEquals("https://www.bilibili.com/video/BV1test", seenReferers.removeAt(0))

        run(media, "bytes=0-0", referer = "https://evil.example/video/BV1test", responder = responder)
        assertEquals("https://www.bilibili.com/video/BV1test", seenReferers.removeAt(0))
        assertEquals("https://www.bilibili.com/video/BV1test", media.observedPlayerReferer)
    }

    @Test
    fun registerNormalizesAudioTrackWhenFlagIsOmitted() {
        val audioUrl = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/54/12/34567-1-30280.m4s"
        val audioId = requireNotNull(BtrSessionManager.register(audioUrl, isAudio = false))
        assertTrue(requireNotNull(BtrSessionManager.get(audioId)).isAudio)

        val relayAudio = wrap("proxy-tf-all-ws.bilivideo.com", audioUrl)
        val relayAudioId = requireNotNull(BtrSessionManager.register(relayAudio, isAudio = false))
        assertTrue(requireNotNull(BtrSessionManager.get(relayAudioId)).isAudio)

        val videoUrl = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/54/12/34567-1-100024.m4s"
        val videoId = requireNotNull(BtrSessionManager.register(videoUrl, isAudio = false))
        assertFalse(requireNotNull(BtrSessionManager.get(videoId)).isAudio)
    }

    private fun run(
        session: BtrMediaSession,
        range: String? = null,
        head: Boolean = false,
        referer: String? = null,
        probeTimeoutMs: Long = 7_000L,
        userAgent: String? = null,
        createCall: ((Request) -> Call)? = null,
        canUseDirectRoute: (String) -> Boolean = BtrHttpClient::canUseDirectRoute,
        responder: (Request) -> Response
    ): LocalResponse {
        val output = ByteArrayOutputStream()
        BtrCallRegistry().open(session.sessionId).use { stream ->
            BtrChunkEngine.pipeStream(
                session, if (head) BtrRangeRequest.Full else requireNotNull(BtrRangeRequest.parse(range)),
                head, output, stream, 3, 128, false, false, 12345, userAgent, referer, probeTimeoutMs,
                canUseDirectRoute = canUseDirectRoute
            ) { _, request -> createCall?.invoke(request) ?: FakeCall(request, responder) }
        }
        val bytes = output.toByteArray()
        val boundary = bytes.toString(Charsets.ISO_8859_1).indexOf("\r\n\r\n")
        assertTrue("Response must include complete headers", boundary >= 0)
        return LocalResponse(bytes.copyOfRange(0, boundary).toString(Charsets.US_ASCII), bytes.copyOfRange(boundary + 4, bytes.size))
    }

    private fun rangedResponse(request: Request, content: ByteArray): Response {
        val range = BtrRangeRequest.parse(request.header("Range"))?.resolve(content.size.toLong())
            ?: return response(request, 416, contentRange = "bytes */" + content.size)
        val bytes = content.copyOfRange(range.start.toInt(), range.end.toInt() + 1)
        return response(request, 206, bytes, "bytes ${range.start}-${range.end}/${content.size}", bytes.size)
    }

    private fun oneByteBody(readValue: () -> Int): ResponseBody = object : ResponseBody() {
        private val data = object : Source {
            private var consumed = false
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (consumed) return -1L
                sink.writeByte(readValue())
                consumed = true
                return 1L
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()

        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = 1L
        override fun source(): BufferedSource = data
    }

    private fun response(
        request: Request,
        code: Int,
        body: ByteArray = ByteArray(0),
        contentRange: String? = null,
        contentLength: Int? = null,
        location: String? = null
    ): Response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(code).message("fixture").body(body.toResponseBody()).apply {
            if (contentRange != null) header("Content-Range", contentRange)
            if (contentLength != null) header("Content-Length", contentLength.toString())
            if (location != null) header("Location", location)
        }.build()

    private class FakeCall(
        private val request: Request,
        private val responder: (Request) -> Response
    ) : Call {
        @Volatile private var canceled = false
        override fun request(): Request = request
        override fun execute(): Response = responder(request)
        override fun enqueue(responseCallback: Callback) = error("Fixture calls are synchronous")
        override fun cancel() { canceled = true }
        override fun isCanceled(): Boolean = canceled
        override fun isExecuted(): Boolean = false
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = FakeCall(request, responder)
    }
}
