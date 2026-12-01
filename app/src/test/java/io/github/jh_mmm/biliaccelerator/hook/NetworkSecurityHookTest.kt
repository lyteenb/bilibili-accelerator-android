package io.github.jh_mmm.biliaccelerator.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkSecurityHookTest {
    private open class BasePolicy {
        @Suppress("UNUSED_PARAMETER")
        fun isCleartextTrafficPermitted(host: String): Boolean = false
        fun isCleartextTrafficPermitted(): Boolean = false
    }

    private class RomPolicy : BasePolicy()

    @Test
    fun findsInheritedHostPolicyOnRomSpecificImplementation() {
        val methods = NetworkSecurityHook.collectHostPolicyMethods(RomPolicy::class.java)

        assertEquals(listOf(BasePolicy::class.java.getDeclaredMethod(
            "isCleartextTrafficPermitted", String::class.java
        )), methods)
    }

    @Test
    fun onlyActiveBtrLoopbackIsAllowed() {
        val port = 12345
        assertTrue(NetworkSecurityHook.allowsBtrCleartext("127.0.0.1", port))
        assertTrue(NetworkSecurityHook.allowsBtrCleartext("127.0.0.1:$port", port))
        assertFalse(NetworkSecurityHook.allowsBtrCleartext(null, port))
        assertFalse(NetworkSecurityHook.allowsBtrCleartext("127.0.0.1", -1))
        assertFalse(NetworkSecurityHook.allowsBtrCleartext("127.0.0.1:9999", port))
        assertFalse(NetworkSecurityHook.allowsBtrCleartext("127.0.0.1.example.com", port))
        assertFalse(NetworkSecurityHook.allowsBtrCleartext("www.bilibili.com", port))
    }
}
