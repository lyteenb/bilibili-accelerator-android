package io.github.jh_mmm.biliaccelerator.hook

import android.util.Log
import android.security.NetworkSecurityPolicy
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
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

    internal fun permitsLoopback(): Boolean = runCatching {
        NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1")
    }.getOrDefault(false)

    internal fun collectHostPolicyMethods(policy: Class<*>): List<Method> =
        generateSequence(policy) { it.superclass }
            .takeWhile { it != Any::class.java }
            .flatMap { runCatching { it.declaredMethods.asSequence() }.getOrDefault(emptySequence()) }
            .filter { method ->
                method.name == "isCleartextTrafficPermitted" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    !Modifier.isStatic(method.modifiers) &&
                    method.returnType == Boolean::class.javaPrimitiveType &&
                    method.parameterTypes.contentEquals(arrayOf(String::class.java))
            }
            .toList()

    @Synchronized
    fun init(module: XposedModule, classLoader: ClassLoader, activeProxyPort: () -> Int) {
        if (isHooked) return
        val knownPolicies = policyClassNames.mapNotNull {
            runCatching { classLoader.loadClass(it) }.getOrNull()
        }
        val activePolicy = runCatching {
            knownPolicies.firstOrNull { it.name == policyClassNames.first() }
                ?.getMethod("getInstance")?.invoke(null)?.javaClass
        }.getOrNull()
        val hostMethods = (listOfNotNull(activePolicy) + knownPolicies)
            .flatMap(::collectHostPolicyMethods)
            .distinct()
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
