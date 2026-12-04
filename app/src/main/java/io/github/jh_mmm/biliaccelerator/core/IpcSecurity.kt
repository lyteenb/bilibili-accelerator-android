package io.github.jh_mmm.biliaccelerator.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.UserHandle
import java.security.MessageDigest
import java.util.Base64

/**
 * Shared cross-process trust rules.
 *
 * Injection scope and IPC trust are intentionally separate: the hook may still
 * support known package families selected by the user, while IPC is limited to
 * the exact packages that are part of the supported Bilibili family.
 */
object IpcSecurity {
    const val MAX_IPC_JSON_CHARS = 512 * 1024
    const val MAX_HOOK_JSON_CHARS = 128 * 1024
    private const val SIGNER_PREFS = "ipc_signer_identity"
    private val signerLock = Any()

    /**
     * Resolve a caller by UID. This also supports Android work profiles and
     * OEM app clones, because the same package may run under another user ID.
     */
    fun resolveTrustedPackage(
        context: Context,
        uid: Int,
        expectedPackage: String? = null,
        allowEnrollment: Boolean = true
    ): String? {
        if (uid == Process.myUid()) return context.packageName
        val packages: Array<String> = runCatching {
            context.packageManager.getPackagesForUid(uid) ?: emptyArray()
        }.getOrDefault(emptyArray())
        return packages.firstOrNull { name ->
            (expectedPackage == null || name == expectedPackage) &&
                BiliAcceleratorCore.isTrustedIpcPackage(name) &&
                matchesInstalledSigner(context, uid, name, allowEnrollment)
        }
    }

    /** Bind an OS-attributed package to its signer without excluding already installed variants. */
    internal fun matchesInstalledSigner(
        context: Context,
        uid: Int,
        packageName: String,
        allowEnrollment: Boolean = true
    ): Boolean = runCatching {
        val manager = context.packageManager
        @Suppress("DEPRECATION")
        val info = manager.getPackageInfo(
            packageName,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        )
        val current = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            info.signatures.orEmpty()
        }
        val hashes = current.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()) }
        if (hashes.isEmpty()) return@runCatching false
        // Work profiles may have a different UID for the same package and signer.
        if (info.applicationInfo?.uid != uid &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
                hashes.any { !manager.hasSigningCertificate(uid, it, PackageManager.CERT_INPUT_SHA256) })
        ) return@runCatching false

        val encoder = Base64.getEncoder()
        val identity = hashes.map(encoder::encodeToString).sorted().joinToString(",")
        val user = UserHandle.getUserHandleForUid(uid).hashCode()
        val key = "$user:$packageName"
        synchronized(signerLock) {
            val preferences = context.getSharedPreferences(SIGNER_PREFS, Context.MODE_PRIVATE)
            val previous = preferences.getString(key, null)
            if (previous == identity) return@synchronized true
            val rotated = previous != null && hashes.size == 1 && ',' !in previous &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                manager.hasSigningCertificate(uid, Base64.getDecoder().decode(previous), PackageManager.CERT_INPUT_SHA256)
            if (rotated || (previous == null && allowEnrollment)) {
                preferences.edit().putString(key, identity).apply()
                return@synchronized true
            }
            false
        }
    }.getOrDefault(false)

    fun isTrustedUid(context: Context, uid: Int): Boolean {
        return resolveTrustedPackage(context, uid) != null
    }

    fun isDirectedToPackage(intent: Intent, context: Context): Boolean {
        return intent.`package` == context.packageName ||
            intent.component?.packageName == context.packageName
    }

    fun sanitizeSingleLine(raw: String?, maxLength: Int): String? {
        if (raw == null) return null
        return raw
            .filter { it == '\t' || !it.isISOControl() }
            .trim()
            .take(maxLength)
            .takeIf { it.isNotEmpty() }
    }

    fun isJsonSizeAllowed(json: String?, limit: Int = MAX_IPC_JSON_CHARS): Boolean {
        return json == null || json.length <= limit
    }
}
