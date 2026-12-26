package com.briqt.moke.update

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

/** The other package name a release of this app may carry. */
internal const val TERMINAL_PACKAGE = "com.mokelabs.terminal"

/** Parsed package identity of an APK archive. */
internal data class ApkIdentity(
    val packageName: String,
    val versionName: String,
    /** SHA-256 digests (lowercase hex) of the signing certificates on the APK. */
    val signerDigests: List<String>,
    val hasMultipleSigners: Boolean,
)

/**
 * Whether a downloaded APK may be installed: this app or [TERMINAL_PACKAGE], or only [target] if one is given, in the
 * version of the chosen release, signed solely by the same certificate as this app.
 */
internal fun isInstallableUpdate(
    apk: ApkIdentity?,
    ownPackage: String,
    expectedVersion: String,
    ownSigners: List<String>,
    target: String? = null,
): Boolean {
    if (apk == null || expectedVersion.isBlank()) return false
    if (ownSigners.size != 1 || ownSigners[0].isBlank()) return false
    val wanted = if (target != null) apk.packageName == target else apk.packageName == ownPackage || apk.packageName == TERMINAL_PACKAGE
    if (!wanted) return false
    if (apk.versionName != expectedVersion) return false
    if (apk.hasMultipleSigners || apk.signerDigests.size != 1) return false
    return apk.signerDigests[0] == ownSigners[0]
}

private data class SignerSet(val digests: List<String>, val hasMultipleSigners: Boolean)

private fun extractSigners(info: PackageInfo): SignerSet? {
    val signing = info.signingInfo ?: return null
    val certs = signing.apkContentsSigners.orEmpty().map { sha256Hex(it.toByteArray()) }
    if (certs.isEmpty()) return null
    return SignerSet(certs, hasMultipleSigners = signing.hasMultipleSigners())
}

internal fun readApkIdentity(pm: PackageManager, apkFile: File): ApkIdentity? {
    if (!apkFile.isFile) return null
    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageArchiveInfo(
            apkFile.path,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
        )
    } else {
        @Suppress("DEPRECATION")
        pm.getPackageArchiveInfo(apkFile.path, PackageManager.GET_SIGNING_CERTIFICATES)
    } ?: return null
    val pkg = info.packageName.takeIf { it.isNotBlank() } ?: return null
    val ver = info.versionName?.takeIf { it.isNotBlank() } ?: return null
    val signers = extractSigners(info) ?: return null
    return ApkIdentity(pkg, ver, signers.digests, signers.hasMultipleSigners)
}

internal fun isOtherInstalled(pm: PackageManager, ownPackage: String): Boolean = runCatching {
    ownPackage != TERMINAL_PACKAGE && pm.checkSignatures(ownPackage, TERMINAL_PACKAGE) == PackageManager.SIGNATURE_MATCH
}.getOrDefault(false)

internal fun readOwnSignerDigests(pm: PackageManager, ownPackage: String): List<String> {
    val info = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(ownPackage, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(ownPackage, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }.getOrNull() ?: return emptyList()
    val signers = extractSigners(info) ?: return emptyList()
    return if (signers.hasMultipleSigners) emptyList() else signers.digests
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
