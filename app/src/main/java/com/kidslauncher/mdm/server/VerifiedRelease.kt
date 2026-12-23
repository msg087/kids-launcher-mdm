package com.kidslauncher.mdm.server

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

private const val SHA256_HEX_LENGTH = 64

/** Immutable release data required before bytes may be offered to PackageInstaller. */
data class VerifiedRelease(
    val releaseId: String,
    val packageName: String,
    val versionCode: Long,
    val signerSha256: String,
    val minSdk: Int,
    val supportedAbis: Set<String>,
    val files: List<VerifiedReleaseFile>,
    val vpsReplacementAuthorized: Boolean = false,
) {
    fun isComplete(): Boolean =
        releaseId.isNotBlank() &&
            packageName.isNotBlank() &&
            versionCode >= 0 &&
            signerSha256.isSha256() &&
            files.isNotEmpty() &&
            files.size <= MAX_RELEASE_FILES &&
            files.all { it.size in 1..MAX_RELEASE_BYTES } &&
            files.sumOf { it.size } in 1..MAX_RELEASE_BYTES &&
            files.firstOrNull()?.role == "base" &&
            files.drop(1).all { it.role == "split" } &&
            files.map { it.name }.distinct().size == files.size &&
            files.all { it.name.isNotBlank() && it.sha256.isSha256() }
}

data class VerifiedReleaseFile(
    val role: String,
    val name: String,
    val size: Long,
    val sha256: String,
)

internal const val MAX_RELEASE_FILES = 32
internal const val MAX_RELEASE_BYTES = 2L * 1024 * 1024 * 1024

internal fun String.isSha256() =
    length == SHA256_HEX_LENGTH && all { it.digitToIntOrNull(16) != null }

internal fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/**
 * Uses PackageManager's supported archive parser rather than attempting to parse APK signing
 * blocks ourselves. Android still performs its final validation at commit time.
 */
internal fun verifyApkSet(
    packageManager: PackageManager,
    files: List<File>,
    release: VerifiedRelease,
): String? {
    // Each attempt downloads into a private directory containing only this manifest's bytes.
    val apk = if (files.size == 1) files.single() else {
        val directory = files.first().parentFile ?: return "Missing split directory"
        if (directory.listFiles()?.toSet() != files.toSet()) return "Unexpected files in split directory"
        directory
    }
    val info = packageManager.getPackageArchiveInfo(
        apk.absolutePath,
        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
    ) ?: return "Android could not parse APK archive"
    if (info.splitNames.orEmpty().size != release.files.size - 1) return "APK split count does not match release"
    if (info.packageName != release.packageName) return "APK package does not match release"
    if (info.longVersionCode != release.versionCode) return "APK version does not match release"
    if (!hasAcceptedSigner(info, release.signerSha256)) return "APK signer does not match release"
    if (release.minSdk > Build.VERSION.SDK_INT) return "Release requires a newer Android SDK"
    if (release.supportedAbis.isNotEmpty() &&
        Build.SUPPORTED_ABIS.none { it in release.supportedAbis }
    ) return "Release does not support this device ABI"
    return null
}

private fun hasAcceptedSigner(info: PackageInfo, expected: String): Boolean {
    val signer = info.signingInfo?.apkContentsSigners?.singleOrNull() ?: return false
    return MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())
        .joinToString("") { "%02x".format(it) }.equals(expected, ignoreCase = true)
}

/** The callback and restart recovery must establish the same installed identity. */
internal fun installedMatches(context: android.content.Context, operation: InstallOperation): Boolean =
    installedMatches(context, operation.packageName, operation.versionCode, operation.signerSha256)

internal fun installedMatches(context: android.content.Context, packageName: String, versionCode: Long, signer: String): Boolean = try {
    val info = context.packageManager.getPackageInfo(
        packageName,
        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
    )
    info.longVersionCode == versionCode && hasAcceptedSigner(info, signer)
} catch (_: PackageManager.NameNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
