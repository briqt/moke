package com.briqt.moke.diag

import java.security.MessageDigest
import java.util.Locale

/**
 * 崩溃文本与诊断字段的确定性脱敏器（零 Android / 外部库依赖，可在主进程与 `:crash` 进程直接安全调用）。
 *
 * 目标：在任何堆栈、异常消息、Native Tombstone 或 ANR 文本落盘/展示/上传之前，自动剥离私钥块、URL、
 * 凭据键值、Cookie/Mosh/Tailscale 密钥、邮箱或 `user@host`、主机名、IPv4/IPv6 地址、用户/存储目录路径
 * 与不可见/双向控制字符；全部路径为线性时间，防恶意超长输入触发正则回溯。
 */
object CrashSanitizer {

    private const val MAX_PRECAP_CHARS = 256 * 1024

    private val CODE_PACKAGE_PREFIXES = listOf(
        "com.briqt.",
        "com.termux.",
        "java.",
        "javax.",
        "kotlin.",
        "kotlinx.",
        "android.",
        "androidx.",
        "org.bouncycastle.",
        "net.schmizz.",
        "okhttp3.",
        "okio.",
        "dalvik.",
        "sun.",
        "libcore.",
    )

    private val PUTTY_KEY_HEADER = Regex("""(?i)PuTTY-User-Key-File-[23]:""")
    private val URL_PATTERN = Regex(
        """(?i)\b(?:https?|wss?|ssh|sftp|ftps?|socks[45]?h?|telnet|davs?|content|file)://(?:\[[0-9A-Fa-f:.]{2,45}(?:%[A-Za-z0-9_.-]{1,32})?\]|[^\s'"<>)\]]+)[^\s'"<>)\]]*""",
    )
    private val COOKIE_HEADER = Regex(
        """(?i)\b(set-cookie|cookie)\b(\s*[:=]\s*)[^\n]+""",
    )
    private val AUTH_HEADER_SCHEME = Regex(
        """(?i)\b(authorization)\b(\s*[:=]\s*)(?:bearer|basic|token)\s+[^\s,;)}\]]+""",
    )
    private val SECRET_KV = Regex(
        """(?i)\b(password|passphrase|passwd|secret|token|authorization|bearer|auth[_-]?key|api[_-]?key|private[_-]?key|mosh[_-]?key)\b(["']?\s*[:=]\s*|\s+)(?:"[^"\n]*"|'[^'\n]*'|[^\s,;)}\]]+)""",
    )
    private val MOSH_CONNECT = Regex("""\bMOSH CONNECT \d{1,5} [A-Za-z0-9+/=]{16,64}\b""")
    private val TS_AUTH_KEY = Regex("""(?i)\btskey-[a-z]+-[A-Za-z0-9_-]{8,}\b""")
    // 匹配带域名后缀的邮箱 / SSH user@host（避开 Java 对象哈希 `ClassName@1a2b3c4`）
    private val USER_AT_HOST_FQDN = Regex(
        """(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]{1,64}@(?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,24}(?::\d{1,5})?(?![A-Za-z0-9.-])""",
    )
    private val USER_AT_REDACTED_OR_PORT = Regex(
        """(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]{1,64}@(?:<REDACTED_IP>|[A-Za-z0-9-]+:\d{1,5})""",
    )
    private val TAILNET_DOMAIN = Regex(
        """(?i)(?<![A-Za-z0-9.-])[a-z0-9-]+(?:\.[a-z0-9-]+){0,8}\.ts\.net(?::\d{1,5})?(?![A-Za-z0-9.-])""",
    )
    private val FQDN_WITH_PORT = Regex(
        """(?i)(?<![A-Za-z0-9.-])(?:[a-z0-9-]+\.){1,8}(?!kt\b|java\b|rs\b|go\b|cc\b|cpp\b|h\b|py\b|js\b|ts\b)[a-z]{2,24}:\d{1,5}(?![A-Za-z0-9.-])""",
    )
    private val CONTEXTUAL_HOST = Regex(
        """(?i)\b(host(?:name)?|resolve host|connect(?:ing)? to|lookup|server|endpoint|proxy)\b(["']?[ \t]*[:=][ \t]*["']?|[ \t]+["']?)([A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+)(["']?)""",
    )
    private val IPV4_PATTERN = Regex(
        """(?<![\d.])(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?::\d{1,5})?(?![\d.])""",
    )
    private val BRACKETED_IPV6 = Regex(
        """\[[0-9A-Fa-f:.]{2,45}(?:%[A-Za-z0-9_.-]{1,32})?\](?::\d{1,5})?""",
    )
    // 至少 2 个冒号且包含十六进制段（避免误伤时间戳 12:34:56，同时覆盖 `host:2001:db8::1` 与 `fe80::1: connection refused`）
    private val BARE_IPV6 = Regex(
        """(?<![A-Za-z0-9])(?<![0-9A-Fa-f]:)(?:(?:[0-9A-Fa-f]{1,4}:){2,7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,6}:(?:[0-9A-Fa-f]{1,4}(?::[0-9A-Fa-f]{1,4})*)?|::(?:[0-9A-Fa-f]{1,4}(?::[0-9A-Fa-f]{1,4})*))(?:%[A-Za-z0-9_.-]{1,32})?(?![A-Za-z0-9]|:[0-9A-Fa-f:])""",
    )
    private val APP_INSTALL_HASH_DIR = Regex("""/data/app/~~[^/\s]+/[^/\s]+/""")
    private val SENSITIVE_PATH = Regex(
        """(?:/data/user(?:_de)?/\d+/|/data/data/|/data/media/\d+/|/storage/[0-9A-Za-z_-]+/|/mnt/(?:sdcard|user/\d+)/|/sdcard/|/home/|/Users/|/root/|[A-Za-z]:\\Users\\)[^\s:,'"<>)\]]+""",
    )
    private val SO_BASENAME = Regex("""(lib[A-Za-z0-9_.-]+\.so)$""")
    private val WHITESPACE_RUN = Regex("""\s+""")
    private val TIMESTAMP_LIKE = Regex("""^\d{2}:\d{2}:\d{2}$""")
    private val LINE_NUM_SUFFIX = Regex(""":\d+\)""")
    private val HEX_OFFSET = Regex("""0x[0-9a-fA-F]+""")
    private val NATIVE_PC = Regex("""\bpc\s+[0-9a-fA-F]{6,16}\b""")

    val ALLOWED_BREADCRUMBS: Set<String> = Breadcrumb.entries.map { it.wire }.toSet()

    fun sanitize(input: String, maxChars: Int = Int.MAX_VALUE): String {
        if (input.isEmpty()) return ""
        val preCap = if (maxChars < MAX_PRECAP_CHARS / 2) maxChars * 2 else MAX_PRECAP_CHARS
        val preBounded = if (input.length > preCap) input.substring(0, preCap) else input
        var text = stripControlChars(preBounded)
        text = redactPemLinear(text)
        text = redactPuttyKey(text)
        text = URL_PATTERN.replace(text, "<REDACTED_URL>")
        text = COOKIE_HEADER.replace(text) { m -> "${m.groupValues[1]}${m.groupValues[2]}<REDACTED_SECRET>" }
        text = AUTH_HEADER_SCHEME.replace(text) { m -> "${m.groupValues[1]}${m.groupValues[2]}<REDACTED_SECRET>" }
        text = SECRET_KV.replace(text) { m -> "${m.groupValues[1]}${m.groupValues[2]}<REDACTED_SECRET>" }
        text = MOSH_CONNECT.replace(text, "<REDACTED_SECRET>")
        text = TS_AUTH_KEY.replace(text, "<REDACTED_SECRET>")
        text = BRACKETED_IPV6.replace(text, "<REDACTED_IP>")
        text = IPV4_PATTERN.replace(text, "<REDACTED_IP>")
        text = BARE_IPV6.replace(text) { m ->
            val v = m.value
            if (TIMESTAMP_LIKE.matches(v)) v else "<REDACTED_IP>"
        }
        text = USER_AT_HOST_FQDN.replace(text, "<REDACTED_ADDR>")
        text = USER_AT_REDACTED_OR_PORT.replace(text, "<REDACTED_ADDR>")
        text = TAILNET_DOMAIN.replace(text, "<REDACTED_HOST>")
        text = FQDN_WITH_PORT.replace(text, "<REDACTED_HOST>")
        text = CONTEXTUAL_HOST.replace(text) { m ->
            val host = m.groupValues[3]
            val lower = host.lowercase(Locale.US)
            if (CODE_PACKAGE_PREFIXES.any { lower.startsWith(it) }) {
                m.value
            } else {
                "${m.groupValues[1]}${m.groupValues[2]}<REDACTED_HOST>${m.groupValues[4]}"
            }
        }
        text = APP_INSTALL_HASH_DIR.replace(text, "<APP_DIR>/")
        text = SENSITIVE_PATH.replace(text) { m ->
            val raw = m.value
            // 仅在 /data/ 下保留应用原生库文件名以便定位 native 崩溃，其余路径一律脱敏
            if (raw.startsWith("/data/")) {
                val soMatch = SO_BASENAME.find(raw)
                if (soMatch != null) return@replace "<REDACTED_PATH>/${soMatch.groupValues[1]}"
            }
            "<REDACTED_PATH>"
        }
        if (text.length > maxChars) {
            text = text.take((maxChars - 16).coerceAtLeast(0)) + "\n...(truncated)"
        }
        return text
    }

    fun sanitizeSummary(input: String): String =
        sanitize(input, maxChars = 240)
            .replace('\n', ' ')
            .replace('\t', ' ')
            .let { WHITESPACE_RUN.replace(it, " ") }
            .trim()
            .take(240)

    fun sanitizeBreadcrumbs(raw: List<String>): List<String> =
        raw.filter { it in ALLOWED_BREADCRUMBS }.takeLast(16)

    /**
     * 计算稳定聚合指纹（16 位十六进制 SHA-256）：
     * 同类异常在不同行号或内存偏移下归入同一分组，便于服务端去重统计。
     */
    fun computeFingerprint(kind: CrashKind, primaryClass: String, stackTrace: String): String {
        val frames = stackTrace.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("at ") || it.startsWith("#") }
            .map(::normalizeFrame)
            .toList()
        val appFrames = frames.filter {
            "com.briqt.moke." in it || "com.termux." in it || "libmoke_core.so" in it || "libgojni.so" in it || "libmosh-client.so" in it
        }
        val selected = (if (appFrames.isNotEmpty()) appFrames else frames).take(5)
        val payload = buildString {
            append(kind.wire)
            append('|')
            append(primaryClass.trim().take(128))
            for (frame in selected) {
                append('|')
                append(frame)
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    /** 严格 O(N) 线性扫描 PEM 块与截断 PEM 私钥头，免疫正则回溯与重复无闭合头重扫。 */
    private fun redactPemLinear(input: String): String {
        val beginMarker = "-----BEGIN "
        if (!input.contains(beginMarker)) return input
        val lastEndPos = input.lastIndexOf("-----END ")
        val missingEndLabels = HashSet<String>()
        val sb = StringBuilder(input.length)
        var pos = 0
        while (pos < input.length) {
            val start = input.indexOf(beginMarker, pos)
            if (start < 0) {
                sb.append(input, pos, input.length)
                break
            }
            val labelStart = start + beginMarker.length
            val headerEnd = input.indexOf("-----", labelStart)
            if (headerEnd < 0 || headerEnd - labelStart !in 1..64) {
                sb.append(input, pos, labelStart)
                pos = labelStart
                continue
            }
            val label = input.substring(labelStart, headerEnd)
            if (!isValidPemLabel(label)) {
                sb.append(input, pos, labelStart)
                pos = labelStart
                continue
            }
            val bodyStart = headerEnd + 5
            val endMarker = "-----END $label-----"
            val endPos = if (lastEndPos < bodyStart || label in missingEndLabels) {
                -1
            } else {
                input.indexOf(endMarker, bodyStart).also { if (it < 0) missingEndLabels.add(label) }
            }
            if (endPos >= 0) {
                sb.append(input, pos, start)
                sb.append("<REDACTED_PEM>")
                pos = endPos + endMarker.length
            } else if (isSensitivePemLabel(label)) {
                sb.append(input, pos, start)
                sb.append("<REDACTED_PEM>")
                pos = input.length
                break
            } else {
                sb.append(input, pos, bodyStart)
                pos = bodyStart
            }
        }
        return sb.toString()
    }

    private fun isValidPemLabel(label: String): Boolean =
        label.all { it in 'A'..'Z' || it in '0'..'9' || it == ' ' }

    private fun isSensitivePemLabel(label: String): Boolean =
        "PRIVATE KEY" in label ||
            "CERTIFICATE" in label ||
            "OPENSSH" in label ||
            "RSA" in label ||
            "EC" in label ||
            "DSA" in label

    private fun redactPuttyKey(input: String): String {
        val match = PUTTY_KEY_HEADER.find(input) ?: return input
        return input.substring(0, match.range.first) + "<REDACTED_PEM>"
    }

    private fun normalizeFrame(line: String): String =
        line.let { LINE_NUM_SUFFIX.replace(it, ")") }
            .let { NATIVE_PC.replace(it, "pc <addr>") }
            .let { HEX_OFFSET.replace(it, "<hex>") }
            .take(160)

    private fun stripControlChars(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val code = ch.code
            val allowed = ch == '\n' || ch == '\t' || (
                code >= 0x20 &&
                    code !in 0x7F..0x9F &&
                    code !in 0x202A..0x202E &&
                    code !in 0x2066..0x2069
                )
            if (allowed) sb.append(ch)
        }
        return sb.toString()
    }
}
