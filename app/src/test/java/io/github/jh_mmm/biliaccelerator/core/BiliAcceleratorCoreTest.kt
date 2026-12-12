package io.github.jh_mmm.biliaccelerator.core

import io.github.jh_mmm.biliaccelerator.hook.RemoteClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiliAcceleratorCoreTest {

    @Test
    fun customCdnPoolNormalizesOfficialHostsAndFiltersUnsuitableNodes() {
        val cdn = "upos-sz-mirrorcos.bilivideo.com"
        val configuredRelay = "upos-sz-mirrorali.bilivideo.com"
        val hosts = listOf(
            null, " HTTPS://${cdn.uppercase()}:443/ ", cdn,
            "http://$cdn", "$cdn:8443", "relay-user@$cdn",
            configuredRelay, "proxy-other.bilivideo.com", "upos-sz-mirror14b.bilivideo.com",
            "edge.mcdn.bilivideo.cn", "node-bcache-a.bilivideo.com", "a.szbdyd.com",
            "upos-test.akamaized.net"
        )

        assertEquals(listOf(cdn), BiliAcceleratorCore.normalizeCustomCdnPool(hosts, configuredRelay))
    }

    private val defaultConfig = AcceleratorConfig(
        enabled = true,
        targetHost = "upos-sz-mirrorcos.bilivideo.com",
        proxyHost = "proxy-tf-all-ws.bilivideo.com",
        blockPcdn = true,
        proxyMcdn = true,
        forceUpos = false,
        portHeuristic = true
    )

    @Test
    fun schedulerRecoveryRespectsPcdnToggleWithoutDisablingMcdn() {
        val disabled = defaultConfig.copy(blockPcdn = false)
        for (host in listOf("xy123.szbdyd.com", "xy.mountaintoys.cn")) {
            val url = "https://$host/upgcxcode/test.m4s?xy_usource=upos-sz-mirrorali.bilivideo.com"
            assertFalse(BiliAcceleratorCore.rewriteUrl(url, disabled).changed)
            assertEquals(listOf(url), BiliAcceleratorCore.filterAndFillBackupUrls(listOf(url), disabled))
            assertFalse(BiliAcceleratorCore.usesRelay(url, disabled))
            val mcdn = "$url&os=mcdn"
            assertTrue(BiliAcceleratorCore.usesRelay(mcdn, disabled))
            assertEquals("mcdn-proxy", BiliAcceleratorCore.rewriteUrl(mcdn, disabled).reason)
            assertFalse(BiliAcceleratorCore.rewriteUrl(mcdn, disabled.copy(proxyMcdn = false)).changed)
        }
    }

    @Test
    fun liveHostsCannotBeSelectedForVod() {
        for (host in listOf("live-play.bilivideo.com", "A-GOTCHA01.bilivideo.cn", "live.bilibili.com")) {
            val config = defaultConfig.copy(targetHost = host, proxyHost = host, customCdnPool = listOf(host))
            assertTrue(BiliAcceleratorCore.normalizeCustomCdnPool(config.customCdnPool, null).isEmpty())
            assertFalse(BiliAcceleratorCore.isLiveHost(BiliAcceleratorCore.resolveTargetHost(config)))
            assertFalse(BiliAcceleratorCore.isLiveHost(BiliAcceleratorCore.resolveProxyHost(config)))
            val live = "https://$host/upgcxcode/test.m4s"
            assertFalse(BiliAcceleratorCore.rewriteUrl(live, config.copy(forceUpos = true)).changed)
        }
    }

    @Test
    fun drmNegativesNeverOverrideAProtectedSignal() {
        val base = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/test.m4s?"
        for (flag in listOf("drm_tech_type=0", "drm_tech_type=1", "drm_tech_type=NONE", "has_drm=false", "other_drm_type=1")) {
            assertFalse(flag, BiliAcceleratorCore.hasDrmSignal(base + flag, allowDrmTechTypeOne = true))
        }
        assertTrue("drm_tech_type=1 blocked when toggle off", BiliAcceleratorCore.hasDrmSignal(base + "drm_tech_type=1", allowDrmTechTypeOne = false))
        for (flag in listOf("drm_type=1", "drm_type=01", "drm_type=0&DRM_TYPE=1", "drm_type=2&drm_type=0",
            "drm_tech_type=1&drm_tech_type=3", "drm_tech_type=1&drm_type=1", "drm_tech_type=1&pssh=abc",
            "drm_tech_type=2", "drm_tech_type=", "has_drm=1", "has_drm=true", "drm%5Ftype=2", "has_drm=0&pssh=abc")) {
            assertTrue(flag, BiliAcceleratorCore.hasDrmSignal(base + flag, allowDrmTechTypeOne = true))
        }
    }

    @Test
    fun drmTechTypeOneToggleControlsRewriteAndRecordsDebugEvents() {
        DebugEventBuffer.setEnabled(true)
        try {
            val pcdnNonDrm = "https://xy123.pcdn.bilivideo.com:4480/upgcxcode/10/20/test.m4s?drm_tech_type=1"
            val pcdnMixedDrm = "$pcdnNonDrm&drm_tech_type=3"

            val allowed = BiliAcceleratorCore.rewriteUrl(pcdnNonDrm, defaultConfig.copy(allowDrmTechTypeOne = true))
            assertTrue(allowed.changed)
            assertEquals("pcdn-host", allowed.reason)

            val blockedByToggle = BiliAcceleratorCore.rewriteUrl(pcdnNonDrm, defaultConfig.copy(allowDrmTechTypeOne = false))
            assertFalse(blockedByToggle.changed)
            assertEquals("drm-protected", blockedByToggle.reason)

            val blockedByConflict = BiliAcceleratorCore.rewriteUrl(pcdnMixedDrm, defaultConfig.copy(allowDrmTechTypeOne = true))
            assertFalse(blockedByConflict.changed)
            assertEquals("drm-protected", blockedByConflict.reason)

            val drmLogs = DebugEventBuffer.snapshot().events.filter { it.category == "DRM" }.map { it.message }
            assertTrue(drmLogs.any { it.contains("drm_tech_type=1") && it.contains("outcome=allowed_non_drm") && it.contains("allowDrmTechTypeOne=true") })
            assertTrue(drmLogs.any { it.contains("drm_tech_type=1") && it.contains("outcome=blocked_by_setting") && it.contains("allowDrmTechTypeOne=false") })
            assertTrue(drmLogs.any { it.contains("drm_tech_type=1") && it.contains("outcome=blocked_other_drm_signal") && it.contains("allowDrmTechTypeOne=true") })
        } finally {
            DebugEventBuffer.setEnabled(false)
        }
    }

    @Test
    fun legacyCachedConfigJsonDefaultsAllowDrmTechTypeOneToTrue() {
        val legacyJson = """{"enabled":true,"targetHost":"upos-sz-mirrorcos.bilivideo.com"}"""
        val parsed = io.github.jh_mmm.biliaccelerator.hook.RemoteClient.parseConfigJson(legacyJson)
        assertTrue(requireNotNull(parsed).allowDrmTechTypeOne)
        val explicitFalse = """{"enabled":true,"allowDrmTechTypeOne":false}"""
        val parsedFalse = io.github.jh_mmm.biliaccelerator.hook.RemoteClient.parseConfigJson(explicitFalse)
        assertFalse(requireNotNull(parsedFalse).allowDrmTechTypeOne)
    }

    @Test
    fun protectedFlagsOnEveryRelayLayerBypassRewriteAndFallback() {
        val media = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/test.m4s"
        fun wrap(url: String) = "https://proxy-tf-all-tx.bilivideo.com/?url=" +
            java.net.URLEncoder.encode(url, "UTF-8")
        for (flag in listOf("preview=1", "IS_TRIAL=1", "has_drm=1")) {
            for (url in listOf(wrap(wrap("$media?$flag")), wrap(wrap(media) + "&$flag"), wrap(wrap(media)) + "&$flag")) {
                val result = BiliAcceleratorCore.rewriteUrl(url, defaultConfig)
                assertEquals(if (flag == "has_drm=1") "drm-protected" else "episode-preview-pass", result.reason)
                assertFalse(result.changed)
                assertNull(BiliAcceleratorCore.safeDirectFallbackUrl(url))
                assertEquals(listOf(url), BiliAcceleratorCore.filterAndFillBackupUrls(listOf(url), defaultConfig))
            }
        }
    }

    @Test
    fun testSzbdydSchedulerSourceRecovery() {
        val original = "http://xy123.szbdyd.com:8080/upgcxcode/54/12/34567.m4s?e=123&deadline=456&xy_usource=upos-sz-mirrorali.bilivideo.com"
        val result = BiliAcceleratorCore.rewriteUrl(original, defaultConfig)

        assertTrue("Should be marked as changed", result.changed)
        assertTrue("Scheme should be upgraded to HTTPS", result.finalUrl.startsWith("https://upos-sz-mirrorali.bilivideo.com/upgcxcode/54/12/34567.m4s"))
        assertEquals("szbdyd-source", result.reason)
        assertEquals("upos-sz-mirrorali.bilivideo.com", result.targetHost)
    }

    @Test
    fun testMountaintoysSchedulerSourceRecovery() {
        val original = "http://edge.mountaintoys.cn:8080/upgcxcode/54/12/34567.m4s?e=123&deadline=456&xy_usource=upos-tf-all-hw.bilivideo.com"
        val result = BiliAcceleratorCore.rewriteUrl(original, defaultConfig)

        assertTrue("Should be marked as changed", result.changed)
        assertTrue("Scheme should be HTTPS", result.finalUrl.startsWith("https://upos-tf-all-hw.bilivideo.com/upgcxcode/54/12/34567.m4s"))
        assertEquals("mountaintoys-source", result.reason)
        assertEquals("upos-tf-all-hw.bilivideo.com", result.targetHost)
    }

    @Test
    fun pgcPreviewKeepsPrimaryAndBackupsUnmodifiedWithEpisodeAccelerationOnOrOff() {
        val mcdn = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/54/12/34567.m4s?os=mcdn"
        val preview = "$mcdn&ep_id=10&is_preview=1"
        val wrapped = requireNotNull(BiliAcceleratorCore.parseUri(preview))
            .proxyWrap("proxy-tf-all-hw.bilivideo.com")
        val backups = listOf(mcdn, wrapped, wrapped)
        for (enabled in listOf(true, false)) {
            val config = defaultConfig.copy(enableEpisodeAcceleration = enabled, forceUpos = true)
            for (url in listOf(preview, wrapped)) {
                val result = BiliAcceleratorCore.rewriteUrl(url, config)
                assertFalse(result.changed)
                assertEquals("episode-preview-pass", result.reason)
                assertEquals(url, result.finalUrl)
            }
            assertEquals(backups, BiliAcceleratorCore.filterAndFillBackupUrls(backups, config))
            assertTrue(BiliAcceleratorCore.rewriteUrl("$mcdn&preview=10", config).changed)
        }
    }

    @Test
    fun testMcdnProxyRelay() {
        val original = "https://xy1x2x3x4xy.mcdn.bilivideo.cn/upgcxcode/54/12/34567.m4s?os=mcdn"
        val result = BiliAcceleratorCore.rewriteUrl(original, defaultConfig)

        assertTrue("MCDN should be changed", result.changed)
        assertTrue("Should route through proxy-tf-all-ws", result.finalUrl.startsWith("https://proxy-tf-all-ws.bilivideo.com/?url="))
        assertEquals("mcdn-proxy", result.reason)
        assertTrue("isMcdn should be true", result.isMcdn)
    }

    @Test
    fun testIsRelayUrl() {
        assertTrue(BiliAcceleratorCore.isRelayUrl("http://xy123.mcdn.bilivideo.cn/test.m4s"))
        assertTrue(BiliAcceleratorCore.isRelayUrl("https://proxy-tf-all-ws.bilivideo.com/?url=http%3A%2F%2Ftest.com"))
        assertTrue(BiliAcceleratorCore.isRelayUrl("http://somehost.com/v1/resource/12345.m4s"))
        assertTrue(BiliAcceleratorCore.isRelayUrl("https://upos-sz-mirrorali.bilivideo.com/test.m4s?os=mcdn"))
        assertFalse(BiliAcceleratorCore.isRelayUrl("https://upos-sz-mirrorali.bilivideo.com/upgcxcode/54/12/34567.m4s"))
    }

    @Test
    fun testMcdnV1ResourceProtectedFromOrdinaryHostSwap() {
        // 关键防护测试（对齐 BTR Issue #47）：
        // 即使配置了 replace 策略或 forceUpos=true，若资源路径为 /v1/resource/，绝不直接替换为普通 UPOS 域名，强制走 proxy-tf-all-ws 代理
        val v1Mcdn = "http://xy123.mcdn.bilivideo.cn/v1/resource/upgcxcode/54/12/34567.m4s"
        val replaceConfig = defaultConfig.copy(mcdnStrategy = "replace", forceUpos = true)
        val result = BiliAcceleratorCore.rewriteUrl(v1Mcdn, replaceConfig)

        assertTrue(result.changed)
        assertEquals("mcdn-proxy", result.reason)
        assertTrue("Must wrap with proxy-tf-all-ws", result.finalUrl.startsWith("https://proxy-tf-all-ws.bilivideo.com/?url="))
        assertFalse("Must NOT replace authority with ordinary UPOS", result.finalUrl.contains("upos-sz-mirrorcos.bilivideo.com/v1/resource/"))
    }

    @Test
    fun testFilterAndFillBackupUrlsExcludesRelayFromSynthesis() {
        // 若流本身为中继流，backupUrls 不得强行合成普通 UPOS 镜像
        val relayList = listOf("http://xy123.mcdn.bilivideo.cn/v1/resource/upgcxcode/123.m4s")
        val backups = BiliAcceleratorCore.filterAndFillBackupUrls(relayList, defaultConfig)

        for (b in backups) {
            assertFalse("Must not synthesize ordinary UPOS for relay streams", b.contains("upos-sz-mirrorali.bilivideo.com"))
            assertFalse("Must not synthesize ordinary UPOS for relay streams", b.contains("upos-sz-mirrorhw.bilivideo.com"))
        }
    }

    @Test
    fun testHasDrmSignal() {
        assertTrue(BiliAcceleratorCore.hasDrmSignal("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/123.m4s?drm_tech_type=2"))
        assertTrue(BiliAcceleratorCore.hasDrmSignal("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/123.m4s?drm_type=1"))
        assertTrue(BiliAcceleratorCore.hasDrmSignal("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/123.m4s?has_drm=1"))
        assertTrue(BiliAcceleratorCore.hasDrmSignal("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/123.m4s?pssh=AAAA"))
        assertTrue(BiliAcceleratorCore.hasDrmSignal("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/123.m4s?widevine=1"))
        assertTrue(BiliAcceleratorCore.hasDrmSignal("https://upos-sz-mirrorcos.bilivideo.com/drm/123.m4s"))
        // 常规流不应误判为 DRM
        assertFalse(BiliAcceleratorCore.hasDrmSignal("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/123.m4s?drm_type=0"))
        assertFalse(BiliAcceleratorCore.hasDrmSignal("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/123.m4s?deadline=12345"))
    }

    @Test
    fun testDrmStreamProtectedFromRewrite() {
        val drmUrl = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/123.m4s?drm_tech_type=2&widevine=1"
        val forceConfig = defaultConfig.copy(forceUpos = true, targetHost = "upos-sz-mirrorali.bilivideo.com")
        val result = BiliAcceleratorCore.rewriteUrl(drmUrl, forceConfig)

        assertFalse("DRM stream must NEVER be rewritten", result.changed)
        assertEquals("drm-protected", result.reason)
        assertEquals(drmUrl, result.finalUrl)
    }

    @Test
    fun encodedDrmFlagsInOfficialRelayPreventRewriting() {
        val relay = "https://proxy-tf-all-tx.bilivideo.com/?url=" +
            "https%3A%2F%2Fupos-sz-mirrorcos.bilivideo.com%2Fupgcxcode%2F123.m4s%3F"
        for (flag in listOf("has_drm%3D1", "drm_type%3D1")) {
            val original = relay + flag
            val result = BiliAcceleratorCore.rewriteUrl(original, defaultConfig)
            assertFalse(result.changed)
            assertEquals("drm-protected", result.reason)
            assertEquals(original, result.finalUrl)
        }
        assertTrue(BiliAcceleratorCore.rewriteUrl(relay + "drm_type%3D0", defaultConfig).changed)
    }

    @Test
    fun testIsAudioTrackDolbyAndFlac() {
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://host.com/upgcxcode/123-1-30280.m4s"))
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://host.com/upgcxcode/123-1-30250.m4s")) // Dolby
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://host.com/upgcxcode/123-1-30255.m4s")) // FLAC
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://host.com/upgcxcode/audio_track.m4s"))
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://host.com/upgcxcode/track.m4s?codecs=flac"))
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://host.com/upgcxcode/track.m4s?codecs=ec-3"))
        assertFalse(BiliAcceleratorCore.isAudioTrack("https://host.com/upgcxcode/123-1-30080.m4s")) // Video
    }

    @Test
    fun testXycdnPcdnDetection() {
        val xyUrl = "http://node1.xycdn.com/upgcxcode/54/12/34567.m4s"
        val result = BiliAcceleratorCore.rewriteUrl(xyUrl, defaultConfig)
        assertTrue("xycdn.com should be recognized and rewritten", result.changed)
        assertTrue("isPcdn must be true for xycdn", result.isPcdn)
    }

    @Test
    fun testOverseasPoolPriority() {
        val overseasPool = BiliAcceleratorCore.OVERSEAS_CANDIDATE_POOL
        assertTrue("Overseas pool must prioritize ov nodes", overseasPool[0].contains("ov.bilivideo.com"))
        assertTrue("Overseas pool must prioritize ov nodes", overseasPool[1].contains("ov.bilivideo.com"))
        assertTrue("Overseas pool must prioritize ov nodes", overseasPool[2].contains("ov.bilivideo.com"))

        val mainlandPool = BiliAcceleratorCore.MAINLAND_CANDIDATE_POOL
        assertFalse("Mainland pool must prioritize mainland nodes", mainlandPool[0].contains("ov.bilivideo.com"))
    }

    @Test
    fun testPcdnIpIntercept() {
        val original = "http://112.34.56.78:8080/upgcxcode/54/12/34567.m4s?sign=abc"
        val result = BiliAcceleratorCore.rewriteUrl(original, defaultConfig)

        assertTrue("IP PCDN should be changed", result.changed)
        assertEquals("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/54/12/34567.m4s?sign=abc", result.finalUrl)
        assertEquals("pcdn-host", result.reason)
        assertTrue("isPcdn should be true", result.isPcdn)
    }

    @Test
    fun testKnownP2pHosts() {
        val p2p1 = "http://upos-sz-mirror14b.bilivideo.com/upgcxcode/54/12/34567.m4s"
        val res1 = BiliAcceleratorCore.rewriteUrl(p2p1, defaultConfig)
        assertTrue("mirror14b is p2p", res1.changed)
        assertEquals("pcdn-host", res1.reason)

        val p2p2 = "http://upos-sz-302ppio.bilivideo.com/upgcxcode/54/12/34567.m4s"
        val res2 = BiliAcceleratorCore.rewriteUrl(p2p2, defaultConfig)
        assertTrue("302ppio is p2p", res2.changed)
        assertEquals("pcdn-host", res2.reason)

        val p2p3 = "http://node.nexusedgeio.com/upgcxcode/54/12/34567.m4s"
        val res3 = BiliAcceleratorCore.rewriteUrl(p2p3, defaultConfig)
        assertTrue("nexusedgeio is p2p", res3.changed)
        assertEquals("pcdn-host", res3.reason)
    }

    @Test
    fun testForceUposSameHostReturnsNotChanged() {
        // 当视频流本来就已经是目标镜像时，即使 forceUpos=true，也必须返回 changed=false，避免统计虚高和日志死循环
        val url = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/54/12/34567.m4s?deadline=123"
        val forceConfig = defaultConfig.copy(forceUpos = true, targetHost = "upos-sz-mirrorcos.bilivideo.com")
        val result = BiliAcceleratorCore.rewriteUrl(url, forceConfig)

        assertFalse("Same host rewrite MUST NOT be marked as changed", result.changed)
        assertEquals(url, result.finalUrl)
        assertEquals("ok", result.reason)
    }

    @Test
    fun testLiveMediaIgnored() {
        val liveUrl = "https://d1--cn-gotcha01.bilivideo.com/live-bvc/12345/live_123.flv?sign=abc"
        val result = BiliAcceleratorCore.rewriteUrl(liveUrl, defaultConfig)

        assertFalse("Live media should not be rewritten", result.changed)
        assertEquals("live-ok", result.reason)
    }

    @Test
    fun testDisabledModuleIgnored() {
        val url = "http://112.34.56.78:8080/upgcxcode/54/12/34567.m4s"
        val result = BiliAcceleratorCore.rewriteUrl(url, defaultConfig.copy(enabled = false))

        assertFalse("Disabled module should ignore all URLs", result.changed)
        assertEquals("ignored", result.reason)
    }

    @Test
    fun testPortHeuristicToggle() {
        val urlWithPort = "http://upos-sz-mirrorali.bilivideo.com:8080/upgcxcode/test.m4s"

        // 当开启端口启发式时，非标端口视作 PCDN 节点被拦截重写
        val resWithHeuristic = BiliAcceleratorCore.rewriteUrl(urlWithPort, defaultConfig.copy(portHeuristic = true))
        assertTrue(resWithHeuristic.changed)
        assertEquals("pcdn-host", resWithHeuristic.reason)

        // 当关闭端口启发式时，合法的 bilivideo CDN 即使有端口也不视作 PCDN
        val resWithoutHeuristic = BiliAcceleratorCore.rewriteUrl(urlWithPort, defaultConfig.copy(portHeuristic = false))
        assertFalse(resWithoutHeuristic.changed)
        assertEquals("ok", resWithoutHeuristic.reason)
    }

    @Test
    fun testHasMediaSignal() {
        assertTrue(BiliAcceleratorCore.hasMediaSignal("http://example.com/video.m4s"))
        assertTrue(BiliAcceleratorCore.hasMediaSignal("http://example.com/audio.mp4?param=1"))
        assertTrue(BiliAcceleratorCore.hasMediaSignal("http://test.bilivideo.com/data"))
        assertTrue(BiliAcceleratorCore.hasMediaSignal("http://unknown.com/upgcxcode/123"))
        assertFalse(BiliAcceleratorCore.hasMediaSignal("http://api.bilibili.com/x/v2/reply"))
    }

    @Test
    fun testBstarOverseasNotRewrittenInForceMode() {
        val bstarUrl = "https://video-sea.bstarstatic.com/upgcxcode/54/12/34567.m4s?sign=abc"
        val forceConfig = defaultConfig.copy(forceUpos = true)
        val result = BiliAcceleratorCore.rewriteUrl(bstarUrl, forceConfig)
        assertFalse("Bstar overseas stream should not be rewritten to mainland UPOS in force mode", result.changed)
        assertEquals("ok", result.reason)
    }

    @Test
    fun testThirdPartyVideoWithPortNotRewritten() {
        // 第三方广告或外部视频即使走非标端口，只要不属于 B 站域名族且无 B 站路径签名，绝不误拦截
        val externalAd = "http://ad-server.example.com:8080/commercial/intro.mp4"
        val result = BiliAcceleratorCore.rewriteUrl(externalAd, defaultConfig)
        assertFalse("External third-party media should not be rewritten", result.changed)
        assertFalse("Should not be recognized as PCDN", result.isPcdn)
        assertEquals("ok", result.reason)
    }

    @Test
    fun testIpv6Detection() {
        assertTrue("IPv4 detection", BiliAcceleratorCore.isIpAddress("192.168.1.1"))
        assertTrue("IPv6 bracketed detection", BiliAcceleratorCore.isIpAddress("[2001:db8::1]"))
        assertTrue("IPv6 raw detection", BiliAcceleratorCore.isIpAddress("2001:db8::1"))
        assertFalse("Standard domain detection", BiliAcceleratorCore.isIpAddress("upos-sz-mirrorcos.bilivideo.com"))
    }

    @Test
    fun testAdditionalLiveMediaPatterns() {
        val livePatterns = listOf(
            "https://d1--cn-gotcha01.bilivideo.com/live-bvc/123/live.flv",
            "https://live.bilibili.com/live-stream/456/index.m3u8",
            "https://d1--cn-gotcha02.bilivideo.com/live-flv/789/stream.flv",
            "https://live-play.bilivideo.com/live/101/stream.m4s"
        )
        for (url in livePatterns) {
            val result = BiliAcceleratorCore.rewriteUrl(url, defaultConfig)
            assertFalse("Live URL must be skipped: $url", result.changed)
            assertEquals("live-ok", result.reason)
        }
    }

    @Test
    fun testIsTargetPackageGeneralization() {
        assertTrue(BiliAcceleratorCore.isTargetPackage("tv.danmaku.bili"))
        assertTrue(BiliAcceleratorCore.isTargetPackage("com.bilibili.app.in"))
        assertTrue(BiliAcceleratorCore.isTargetPackage("com.bstar.intl"))
        assertTrue(BiliAcceleratorCore.isTargetPackage("com.bilibili.app.blue"))
        assertTrue(BiliAcceleratorCore.isTargetPackage("tv.danmaku.bilibilihd"))
        assertTrue(BiliAcceleratorCore.isTargetPackage("tv.danmaku.bilipr"))
        assertTrue(BiliAcceleratorCore.isTargetPackage("com.bilibili.studio"))
        assertTrue(BiliAcceleratorCore.isTargetPackage("com.bilibili.comic"))
        assertTrue(BiliAcceleratorCore.isTargetPackage("tv.danmaku.bili.pad"))
        assertTrue(BiliAcceleratorCore.isTargetPackage("com.bstar.intl.play"))
        assertFalse(BiliAcceleratorCore.isTargetPackage("com.example.other"))
        assertFalse("Substring .bilibili. spoofing must be rejected", BiliAcceleratorCore.isTargetPackage("com.evil.bilibili.spoof"))
        assertFalse("Substring biliaccelerator spoofing must be rejected", BiliAcceleratorCore.isTargetPackage("com.fake.bilibiliaccelerator"))
        assertFalse("Module package itself is not a target host package", BiliAcceleratorCore.isTargetPackage("io.github.jh_mmm.biliaccelerator"))
    }

    @Test
    fun testSanitizeForIpcStripsSensitiveUrls() {
        val original = "http://112.34.56.78:8080/upgcxcode/54/12/34567.m4s?mid=99999&upsig=secret"
        val rewritten = BiliAcceleratorCore.rewriteUrl(original, defaultConfig)
        val sanitized = RemoteClient.sanitizeForIpc(rewritten)

        assertEquals("", sanitized.originalUrl)
        assertEquals("", sanitized.finalUrl)
        assertEquals(rewritten.originalHost, sanitized.originalHost)
        assertEquals(rewritten.targetHost, sanitized.targetHost)
        assertEquals(rewritten.reason, sanitized.reason)
        assertEquals(rewritten.isPcdn, sanitized.isPcdn)
    }

    @Test
    fun testFormatHostForDisplayMarksLoopbackProxy() {
        assertTrue(BiliAcceleratorCore.isLoopbackHost("127.0.0.1"))
        assertTrue(BiliAcceleratorCore.isLoopbackHost("127.0.0.1:34111"))
        assertTrue(BiliAcceleratorCore.isLoopbackHost("localhost:8080"))
        assertFalse(BiliAcceleratorCore.isLoopbackHost("d1--cn-gotcha204b.bilivideo.com"))
        assertFalse("Domain beginning with 127 must not be treated as loopback", BiliAcceleratorCore.isLoopbackHost("127.example.com"))
        assertEquals("本地代理 (127.0.0.1)", BiliAcceleratorCore.formatHostForDisplay("127.0.0.1"))
        assertEquals("本地代理 (127.0.0.1:34111)", BiliAcceleratorCore.formatHostForDisplay("127.0.0.1:34111"))
        assertEquals("本地代理 (localhost:8080)", BiliAcceleratorCore.formatHostForDisplay("localhost:8080"))
        assertEquals("d1--cn-gotcha204b.bilivideo.com", BiliAcceleratorCore.formatHostForDisplay("d1--cn-gotcha204b.bilivideo.com"))
    }

    @Test
    fun testPlaybackSessionKeyAndSafeDirectFallback() {
        val direct = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/54/12/43384242545-1-100029.m4s?deadline=1"
        val wrapped = "https://proxy-tf-all-ws.bilivideo.com/?url=" + java.net.URLEncoder.encode(direct, "UTF-8")
        assertEquals("/upgcxcode/54/12/43384242545", BiliAcceleratorCore.playbackSessionKey(direct))
        assertEquals("/upgcxcode/54/12/43384242545", BiliAcceleratorCore.playbackSessionKey(wrapped))
        assertEquals(direct, BiliAcceleratorCore.safeDirectFallbackUrl(direct))
        assertEquals(direct, BiliAcceleratorCore.safeDirectFallbackUrl(wrapped))
        assertNull(BiliAcceleratorCore.safeDirectFallbackUrl("https://xy123.mcdn.bilivideo.cn/upgcxcode/1.m4s"))
        assertNull(BiliAcceleratorCore.safeDirectFallbackUrl("https://upos-sz-mirrorcos.bilivideo.com:8443/upgcxcode/1.m4s"))
        assertNull(BiliAcceleratorCore.safeDirectFallbackUrl("https://upos-sz-mirrorcos.bilivideo.com/v1/resource/1.m4s"))
        assertFalse(BiliAcceleratorCore.usesRelay(direct, AcceleratorConfig()))
        assertTrue(BiliAcceleratorCore.usesRelay(wrapped, AcceleratorConfig()))
        val audio = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/54/12/43384242545-30280.m4s"
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://proxy-tf-all-ws.bilivideo.com/?url=" + java.net.URLEncoder.encode(audio, "UTF-8")))
        assertNull(BiliAcceleratorCore.safeDirectFallbackUrl("http://xy113x207x104x10xy.mcdn.bilivideo.cn/upgcxcode/1.m4s"))
        assertNull(BiliAcceleratorCore.safeDirectFallbackUrl("https://112.34.56.78:8080/upgcxcode/1.m4s"))
        assertNull(BiliAcceleratorCore.safeDirectFallbackUrl("https://example.com/upgcxcode/1.m4s"))
    }

    @Test
    fun testCleanHostProtocolRelative() {
        assertEquals("upos-sz-mirrorali.bilivideo.com", BiliAcceleratorCore.cleanHost("//upos-sz-mirrorali.bilivideo.com/live/1.m4s"))
        assertEquals("upos-sz-mirrorali.bilivideo.com", BiliAcceleratorCore.cleanHost("https://upos-sz-mirrorali.bilivideo.com/live/1.m4s"))
        assertEquals("upos-sz-mirrorali.bilivideo.com", BiliAcceleratorCore.cleanHost("http://upos-sz-mirrorali.bilivideo.com/live/1.m4s"))
    }

    @Test
    fun testLiveMediaAlwaysPassesThrough() {
        val liveWithSource = "http://xy123.szbdyd.com:8080/live-bvc/123/live.flv?xy_usource=d1--cn-gotcha01.bilivideo.com"
        val resSource = BiliAcceleratorCore.rewriteUrl(liveWithSource, defaultConfig)
        assertFalse("Live stream with scheduler source must remain untouched", resSource.changed)
        assertEquals(liveWithSource, resSource.finalUrl)
        assertEquals("live-ok", resSource.reason)
        assertFalse(resSource.isPcdn)
        assertFalse(resSource.isMcdn)

        val livePcdn = "http://112.34.56.78:8080/live-bvc/123/live.flv?sign=abc"
        val resPcdn = BiliAcceleratorCore.rewriteUrl(livePcdn, defaultConfig)
        assertFalse("Live PCDN must remain untouched", resPcdn.changed)
        assertEquals(livePcdn, resPcdn.finalUrl)
        assertEquals("live-ok", resPcdn.reason)
        assertFalse(resPcdn.isPcdn)
        assertFalse(resPcdn.isMcdn)
    }

    @Test
    fun testLiveFilterAndFillBackupUrlsPassThrough() {
        val candidateBackups = listOf(
            "https://d1--cn-gotcha02.bilivideo.com/live-bvc/123/live.flv",
            "http://xy123.szbdyd.com:8080/live-bvc/123/live.flv",
            "https://xy1.mcdn.bilivideo.cn/live-bvc/123/live.flv"
        )
        var rewriteCallbacks = 0
        val filtered = BiliAcceleratorCore.filterAndFillBackupUrls(candidateBackups, defaultConfig) {
            rewriteCallbacks++
        }
        assertEquals(candidateBackups, filtered)
        assertEquals(0, rewriteCallbacks)
    }

    @Test
    fun testMcdnStrategyVariants() {
        val mcdnUrl = "https://xy1x2x3x4xy.mcdn.bilivideo.cn/upgcxcode/54/12/34567.m4s?os=mcdn"
        val mcdnV1Url = "https://xy1x2x3x4xy.mcdn.bilivideo.cn/v1/resource/upgcxcode/54/12/34567.m4s?os=mcdn"

        // 1. proxy-all 策略
        val resProxyAll = BiliAcceleratorCore.rewriteUrl(mcdnUrl, defaultConfig.copy(mcdnStrategy = "proxy-all"))
        assertTrue(resProxyAll.changed)
        assertTrue(resProxyAll.finalUrl.startsWith("https://proxy-tf-all-ws.bilivideo.com/?url="))
        assertEquals("mcdn-proxy", resProxyAll.reason)

        val proxyV1 = defaultConfig.copy(mcdnStrategy = "proxy-v1")
        val ordinary = BiliAcceleratorCore.rewriteUrl(
            "https://xy1.mcdn.bilivideo.cn/upgcxcode/1.m4s?deadline=123", proxyV1
        )
        assertEquals("mcdn-host", ordinary.reason)
        assertTrue(ordinary.finalUrl.contains("/upgcxcode/1.m4s?deadline=123"))

        // 2. proxy-v1 策略：对 /v1/resource/ 流走 proxy-tf-all-ws 代理
        val resProxyV1 = BiliAcceleratorCore.rewriteUrl(mcdnV1Url, defaultConfig.copy(mcdnStrategy = "proxy-v1"))
        assertTrue(resProxyV1.changed)
        assertTrue(resProxyV1.finalUrl.startsWith("https://proxy-tf-all-ws.bilivideo.com/?url="))
        assertEquals("mcdn-proxy", resProxyV1.reason)

        // 3. 旧值 replace 自动归一化为 proxy-all，避免普通 MCDN 直换 UPOS 触发 403
        assertEquals("proxy-all", BiliAcceleratorCore.normalizeMcdnStrategy("replace"))
        assertEquals("proxy-all", BiliAcceleratorCore.normalizeMcdnStrategy("unknown"))
        assertEquals("proxy-all", BiliAcceleratorCore.normalizeMcdnStrategy(null))
        assertEquals("proxy-v1", BiliAcceleratorCore.normalizeMcdnStrategy(" PROXY-V1 "))

        val resReplace = BiliAcceleratorCore.rewriteUrl(mcdnUrl, defaultConfig.copy(mcdnStrategy = "replace", targetHost = "upos-sz-mirrorcos.bilivideo.com"))
        assertTrue(resReplace.changed)
        assertTrue(resReplace.finalUrl.startsWith("https://proxy-tf-all-ws.bilivideo.com/?url="))
        assertEquals("mcdn-proxy", resReplace.reason)

        val signedMcdn = "$mcdnUrl&deadline=1700000000"
        val signedProxyV1 = BiliAcceleratorCore.rewriteUrl(signedMcdn, proxyV1)
        assertEquals(signedMcdn, signedProxyV1.finalUrl)
        assertFalse(signedProxyV1.changed)
        assertEquals("edge-bound-pass", signedProxyV1.reason)
        val wrappedSigned = BiliAcceleratorCore.rewriteUrl(signedMcdn, defaultConfig.copy(mcdnStrategy = "replace"))
        assertEquals(signedMcdn, BiliAcceleratorCore.unwrapRelayUrl(wrappedSigned.finalUrl))

        // 4. proxyMcdn = false 关闭 MCDN 处理
        val resDisabled = BiliAcceleratorCore.rewriteUrl(mcdnUrl, defaultConfig.copy(proxyMcdn = false))
        assertFalse(resDisabled.changed)
        assertEquals("ok", resDisabled.reason)
    }

    @Test
    fun schedulerSourceSkipsHostSwapForMcdnAndV1Resource() {
        val official = "upos-sz-mirrorcos.bilivideo.com"
        for (scheduler in listOf("edge.szbdyd.com", "edge.mountaintoys.cn")) {
            val plain = "https://$scheduler/upgcxcode/10/20/test.m4s?xy_usource=$official"
            val mcdn = "https://$scheduler/upgcxcode/10/20/test.m4s?os=mcdn&xy_usource=$official"
            val mcdnSigned = "$mcdn&deadline=1700000000"
            val mcdnV1 = "https://$scheduler/v1/resource/10/20/test.m4s?os=mcdn&xy_usource=$official"
            val plainV1 = "https://$scheduler/v1/resource/10/20/test.m4s?xy_usource=$official"

            // 普通调度地址（不带 os=mcdn 且非 /v1/resource/）直接恢复 xy_usource，不走中继
            for (strategy in listOf("replace", "proxy-all", "proxy-v1")) {
                val config = defaultConfig.copy(mcdnStrategy = strategy)
                assertFalse(BiliAcceleratorCore.usesRelay(plain, config))
                val rewritten = BiliAcceleratorCore.rewriteUrl(plain, config)
                assertTrue(rewritten.changed)
                assertEquals(official, rewritten.targetHost)
                assertFalse(BiliAcceleratorCore.isRelayWrapper(rewritten.finalUrl))
            }

            // 带 os=mcdn 的调度地址跳过 xy_usource 换主机，在 proxy-all/replace 下走官方中继
            for (strategy in listOf("replace", "proxy-all")) {
                val config = defaultConfig.copy(mcdnStrategy = strategy)
                for (url in listOf(mcdn, mcdnSigned, mcdnV1)) {
                    assertTrue(BiliAcceleratorCore.usesRelay(url, config))
                    val rewritten = BiliAcceleratorCore.rewriteUrl(url, config)
                    assertEquals("mcdn-proxy", rewritten.reason)
                    assertEquals(url, BiliAcceleratorCore.unwrapRelayUrl(rewritten.finalUrl))
                }
            }

            // proxy-v1 下 /v1/resource/ 仍走中继；带签名的 os=mcdn 放行不换主机
            val proxyV1 = defaultConfig.copy(mcdnStrategy = "proxy-v1")
            assertTrue(BiliAcceleratorCore.usesRelay(mcdnV1, proxyV1))
            assertEquals(mcdnV1, BiliAcceleratorCore.unwrapRelayUrl(BiliAcceleratorCore.rewriteUrl(mcdnV1, proxyV1).finalUrl))
            val signedResult = BiliAcceleratorCore.rewriteUrl(mcdnSigned, proxyV1)
            assertFalse(signedResult.changed)
            assertEquals("edge-bound-pass", signedResult.reason)

            // 不带 os=mcdn 的 /v1/resource/ 调度地址既不走 xy_usource 也不得在 PCDN 拦截阶段换普通 UPOS
            assertFalse(BiliAcceleratorCore.usesRelay(plainV1, defaultConfig))
            val plainV1Result = BiliAcceleratorCore.rewriteUrl(plainV1, defaultConfig.copy(forceUpos = true))
            assertFalse(plainV1Result.changed)
            assertEquals(plainV1, plainV1Result.finalUrl)
            assertEquals("mcdn-v1-pass", plainV1Result.reason)
        }
    }

    @Test
    fun testAkamaiHandling() {
        val akamaiUrl = "https://upos-hz-mirrorakam.akamaized.net/upgcxcode/54/12/34567.m4s?token=xyz"

        // rewriteAkamai = false 默认放行
        val resPass = BiliAcceleratorCore.rewriteUrl(akamaiUrl, defaultConfig.copy(rewriteAkamai = false))
        assertFalse("Akamai should pass through by default", resPass.changed)
        assertEquals("akamai-pass", resPass.reason)

        // rewriteAkamai = true 允许改写为 targetHost
        val resRewrite = BiliAcceleratorCore.rewriteUrl(akamaiUrl, defaultConfig.copy(rewriteAkamai = true, targetHost = "upos-sz-mirrorcos.bilivideo.com"))
        assertTrue("Akamai should be rewritten when enabled", resRewrite.changed)
        assertEquals("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/54/12/34567.m4s?token=xyz", resRewrite.finalUrl)
        assertEquals("akamai-redirect", resRewrite.reason)
    }

    @Test
    fun testAudioTrackDetection() {
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://upos-sz-mirrorali.bilivideo.com/upgcxcode/54/12/34567-30280.m4s"))
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://upos-sz-mirrorali.bilivideo.com/upgcxcode/54/12/34567-30216.m4s"))
        assertTrue(BiliAcceleratorCore.isAudioTrack("https://upos-sz-mirrorali.bilivideo.com/upgcxcode/54/12/34567.m4s?rep_id=30280&mid=123"))
        assertFalse(BiliAcceleratorCore.isAudioTrack("https://upos-sz-mirrorali.bilivideo.com/upgcxcode/54/12/34567-30080.m4s"))
    }

    @Test
    fun testResolveTargetHostAkamaiSafety() {
        // 如果用户配置的是 Akamai 域名或非法域名，resolveTargetHost 必须回退到安全的官方镜像
        val host = BiliAcceleratorCore.resolveTargetHost("upos-hz-mirrorakam.akamaized.net")
        assertFalse("Resolved target host must never be Akamai", BiliAcceleratorCore.isAkamaiHost(host))
        assertTrue("Resolved target host must remain an official Bilibili host", BiliAcceleratorCore.isOfficialBiliHost(host))
        assertTrue("Resolved target host must use a Bilibili video CDN", host.endsWith(".bilivideo.com"))
    }

    @Test
    fun testEffectiveCdnPoolBehavior() {
        val defaultConfig = AcceleratorConfig()
        val defaultPool = BiliAcceleratorCore.getEffectiveCdnPool(defaultConfig)
        assertEquals(defaultConfig.btrCdnPoolSize, defaultPool.size)
        assertTrue(defaultPool.contains("upos-sz-mirrorcos.bilivideo.com"))

        // 用户自定义白名单过滤非法与 Akamai 节点，上限 32
        val custom = listOf(
            "upos-sz-mirrorali.bilivideo.com",
            "upos-tf-all-hw.bilivideo.com",
            "invalid domain name",
            "upos-hz-mirrorakam.akamaized.net"
        )
        val customConfig = AcceleratorConfig(customCdnPool = custom)
        val customEffective = BiliAcceleratorCore.getEffectiveCdnPool(customConfig)
        assertEquals(2, customEffective.size)
        assertTrue(customEffective.contains("upos-sz-mirrorali.bilivideo.com"))
        assertTrue(customEffective.contains("upos-tf-all-hw.bilivideo.com"))
        assertFalse(customEffective.contains("upos-hz-mirrorakam.akamaized.net"))
    }

    @Test
    fun testIpcTrustUsesExactPackageNames() {
        assertTrue(BiliAcceleratorCore.isTrustedIpcPackage("tv.danmaku.bili"))
        assertTrue(BiliAcceleratorCore.isTrustedIpcPackage("com.bilibili.app.in"))
        assertTrue(BiliAcceleratorCore.isTrustedIpcPackage("tv.danmaku.bili.pad"))
        assertTrue(BiliAcceleratorCore.isTrustedIpcPackage("com.bstar.intl.play"))
        assertFalse(BiliAcceleratorCore.isTrustedIpcPackage("com.bilibili.fake"))
        assertFalse(BiliAcceleratorCore.isTrustedIpcPackage("com.evil.bilibili.spoof"))
    }

    @Test
    fun testCustomProxyHostSafetyAndFallback() {
        assertTrue(BiliAcceleratorCore.isSafePublicHost("proxy-tf-all-ws.bilivideo.com"))
        assertFalse(BiliAcceleratorCore.isSafePublicHost("127.0.0.1"))
        assertFalse(BiliAcceleratorCore.isSafePublicHost("localhost"))
        assertFalse(BiliAcceleratorCore.isSafePublicHost("router.local"))

        assertTrue(BiliAcceleratorCore.isOfficialBiliHost("upos-sz-mirrorcos.bilivideo.com"))
        assertTrue(BiliAcceleratorCore.isOfficialBiliHost("upos-hz-mirrorakam.akamaized.net"))
        assertTrue(BiliAcceleratorCore.isOfficialBiliHost("video-sea.bstarstatic.com"))
        assertFalse(BiliAcceleratorCore.isOfficialBiliHost("example.com"))
        assertFalse(BiliAcceleratorCore.isOfficialBiliHost("127.0.0.1"))

        val config = defaultConfig.copy(proxyHost = "127.0.0.1")
        assertEquals("proxy-tf-all-ws.bilivideo.com", BiliAcceleratorCore.resolveProxyHost(config))
        assertEquals(
            "proxy-tf-all-ws.bilivideo.com",
            BiliAcceleratorCore.resolveProxyHost(defaultConfig.copy(proxyHost = "example.com"))
        )

        val mcdnUrl = "https://xy1x2x3x4xy.mcdn.bilivideo.cn/upgcxcode/54/12/34567.m4s?os=mcdn"
        val rewritten = BiliAcceleratorCore.rewriteUrl(mcdnUrl, config)
        assertTrue(rewritten.finalUrl.startsWith("https://proxy-tf-all-ws.bilivideo.com/?url="))
    }

    @Test
    fun testDrmCheckRunsBeforeLiveBranch() {
        val liveDrm = "https://live.bilibili.com/live-stream/123/index.m3u8?widevine=1"
        val result = BiliAcceleratorCore.rewriteUrl(liveDrm, defaultConfig)
        assertFalse(result.changed)
        assertEquals("drm-protected", result.reason)
    }
}
