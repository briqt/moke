package com.briqt.moke.sync

import com.briqt.moke.core.uniffi.backupNameBuild
import com.briqt.moke.core.uniffi.backupNameIsBackup
import com.briqt.moke.core.uniffi.backupNameParse
import com.briqt.moke.core.uniffi.backupNameSanitize
import java.time.LocalDateTime

/**
 * 远端备份文件名：`moke-terminal_<yyyyMMdd-HHmmss>[-n]_<设备名>_<平台>_<版本>.mokesync`（由 Rust `moke-sync` 实现）；以前以 `moke_` 开头的照样认。
 *
 * 时间排第一：任何 WebDAV 网页或文件管理器按名称排序就等于按时间排序；列表只靠解析文件名展示，
 * 不必下载解密。文件名里的这几项是明文（服务商看得到），配置内容全部在加密正文里。
 */
object BackupName {
    const val EXTENSION = ".mokesync"
    const val PLATFORM_ANDROID = "android"

    /** [suffix] > 1 时追加在秒之后，只在同一秒内重名时使用。 */
    fun build(
        time: LocalDateTime,
        device: String,
        version: String,
        platform: String = PLATFORM_ANDROID,
        suffix: Int = 1,
    ): String = backupNameBuild(
        year = time.year,
        month = time.monthValue.toUByte(),
        day = time.dayOfMonth.toUByte(),
        hour = time.hour.toUByte(),
        minute = time.minute.toUByte(),
        second = time.second.toUByte(),
        device = device,
        version = version,
        platform = platform,
        suffix = suffix,
    )

    /** 去掉分隔符、路径字符和控制字符；空值记为 unknown。 */
    fun sanitize(raw: String): String = backupNameSanitize(raw)

    fun isBackup(name: String): Boolean = backupNameIsBackup(name)

    /** 解析不出约定格式时返回 null；调用方仍可按原文件名展示。 */
    fun parse(name: String): Parsed? {
        val p = backupNameParse(name) ?: return null
        val dt = runCatching {
            LocalDateTime.of(
                p.year,
                p.month.toInt(),
                p.day.toInt(),
                p.hour.toInt(),
                p.minute.toInt(),
                p.second.toInt(),
            )
        }.getOrNull() ?: return null
        return Parsed(dt, p.device, p.platform, p.version)
    }

    data class Parsed(val time: LocalDateTime, val device: String, val platform: String, val version: String)
}
