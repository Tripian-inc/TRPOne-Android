package com.tripian.one.network

/**
 * Builds the User-Agent string, mirroring the iOS SDK:
 *   TRPCoreKit-Android (<packageName>/<appVersion>; Build/<build>; Android/<osVersion>; <device>[; SDK/<sdkVersion>])
 */
internal object TUserAgent {

    private val unsafeVersionCharacters = Regex("[^A-Za-z0-9._-]")

    /**
     * The `SDK/` segment is added only when [sdkVersion] is not blank; it is trimmed and every
     * character outside `[A-Za-z0-9._-]` becomes `_`, so it can never make the header value invalid.
     */
    fun format(
        packageName: String,
        appVersion: String,
        buildNumber: String,
        osVersion: String,
        deviceModel: String,
        sdkVersion: String?,
    ): String {
        val details = "$packageName/$appVersion; Build/$buildNumber; Android/$osVersion; $deviceModel"
        val version = sdkVersion?.trim().orEmpty()
        val sdkSegment = if (version.isEmpty()) "" else "; SDK/${version.replace(unsafeVersionCharacters, "_")}"
        return "TRPCoreKit-Android ($details$sdkSegment)"
    }
}
