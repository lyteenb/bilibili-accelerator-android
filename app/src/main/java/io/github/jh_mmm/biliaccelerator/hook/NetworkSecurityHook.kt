package io.github.jh_mmm.biliaccelerator.hook

import android.util.Log
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Modifier

object NetworkSecurityHook {

    private const val TAG = "BiliAccelerator-NetSec"
    private val policyClassNames = listOf(
        "android.security.NetworkSecurityPolicy",
        "android.security.net.config.FrameworkNetworkSecurityPolicy",
        "libcore.net.NetworkSecurityPolicy\$DefaultNetworkSecurityPolicy"
    )

    @Volatile
    var isHooked: Boolean = false
        internal set

    internal fun allowsBtrCleartext(host: String?, activeProxyPort: Int): Boolean =
        activeProxyPort > 0 && (host == "127.0.0.1" || host == "127.0.0.1:$activeProxyPort")

    @Synchronized
    fun init(module: XposedModule, classLoader: ClassLoader, activeProxyPort: () -> Int) {
        if (isHooked) return
        val hostMethods = policyClassNames
            .mapNotNull { runCatching { classLoader.loadClass(it) }.getOrNull() }
            .flatMap { policy ->
                runCatching { policy.declaredMethods.toList() }.getOrDefault(emptyList())
            }
            .filter { method ->
                method.name == "isCleartextTrafficPermitted" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.contentEquals(arrayOf(String::class.java))
            }
        for (method in hostMethods) {
            try {
                module.hook(method).intercept { chain ->
                    val host = chain.args.firstOrNull() as? String
                    if (allowsBtrCleartext(host, activeProxyPort())) true else chain.proceed()
                }
                isHooked = true
            } catch (error: Throwable) {
                Log.d(TAG, "Failed to hook ${method.declaringClass.name}: ${error.message}")
            }
        }
        if (isHooked) {
            HookStatusTracker.recordStatus("network_security", "NetworkSecurityPolicy (BTR loopback only)")
            Log.i(TAG, "NetworkSecurityPolicy loopback-only cleartext hook installed")
        }
    }
}
