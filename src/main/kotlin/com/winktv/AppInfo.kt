package com.winktv

/**
 * 應用程式基本資訊與版本號（優先讀取 JAR Manifest 的 Implementation-Version，與 build.gradle.kts 保持一致）。
 */
object AppInfo {
    const val DEFAULT_VERSION = "1.2.0"

    val version: String
        get() = AppInfo::class.java.`package`?.implementationVersion
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_VERSION

    val displayVersion: String
        get() = "v$version"
}
