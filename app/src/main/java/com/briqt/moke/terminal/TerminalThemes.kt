package com.briqt.moke.terminal

import com.briqt.moke.ui.theme.Tone
import kotlin.math.sqrt

/**
 * 259-entry terminal color palette:
 * - indices 0..15: 16 ANSI colors from the active theme
 * - indices 16..231: 6x6x6 xterm RGB color cube with channel levels 00/5f/87/af/d7/ff
 * - indices 232..255: 24-step grayscale ramp (8 + 10 * i)
 * - index 256: default foreground
 * - index 257: default background
 * - index 258: cursor color chosen from background HSP brightness (< 130 -> white, else black)
 */
object TerminalPalette {
    const val SIZE = 259
    const val FOREGROUND_INDEX = 256
    const val BACKGROUND_INDEX = 257
    const val CURSOR_INDEX = 258

    private const val BLACK = 0xFF000000.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val BRIGHTNESS_THRESHOLD = 130.0
    private val CUBE_LEVELS = intArrayOf(0x00, 0x5F, 0x87, 0xAF, 0xD7, 0xFF)

    private val defaultTable: IntArray = build(TerminalThemes.all.first())

    @Volatile
    private var active: IntArray = defaultTable

    /** Returns a fresh copy of the built-in default 259-color palette. */
    @JvmStatic
    fun defaultColors(): IntArray = defaultTable.copyOf()

    /** Returns a fresh copy of the currently active 259-color palette. */
    @JvmStatic
    fun current(): IntArray = active.copyOf()

    /** Returns an immutable snapshot of the currently active 259-color palette. */
    fun snapshot(): List<Int> = active.toList()

    /** Computes the 259-color ARGB table for [scheme]. */
    fun build(scheme: TermColorScheme): IntArray {
        require(scheme.ansi.size == 16) { "Expected 16 ANSI colors, got ${scheme.ansi.size}" }
        val table = IntArray(SIZE)
        for (i in 0 until 16) {
            table[i] = parseHexColor(scheme.ansi[i])
        }
        var index = 16
        for (r in CUBE_LEVELS) {
            for (g in CUBE_LEVELS) {
                for (b in CUBE_LEVELS) {
                    table[index++] = packOpaqueRgb(r, g, b)
                }
            }
        }
        for (step in 0 until 24) {
            val level = 8 + 10 * step
            table[index++] = packOpaqueRgb(level, level, level)
        }
        val foreground = parseHexColor(scheme.fg)
        val background = parseHexColor(scheme.bg)
        table[FOREGROUND_INDEX] = foreground
        table[BACKGROUND_INDEX] = background
        table[CURSOR_INDEX] = cursorForBackground(background)
        return table
    }

    /** Activates [scheme] as the global default palette for new and reset terminals. */
    fun apply(scheme: TermColorScheme) {
        active = build(scheme)
    }

    internal fun cursorForBackground(background: Int): Int {
        val r = (background ushr 16) and 0xFF
        val g = (background ushr 8) and 0xFF
        val b = background and 0xFF
        val brightness = sqrt(0.241 * r * r + 0.691 * g * g + 0.068 * b * b)
        return if (brightness < BRIGHTNESS_THRESHOLD) WHITE else BLACK
    }

    internal fun replaceForTest(colors: IntArray) {
        require(colors.size == SIZE) { "Expected $SIZE colors, got ${colors.size}" }
        active = colors.copyOf()
    }

    private fun packOpaqueRgb(r: Int, g: Int, b: Int): Int =
        BLACK or (r shl 16) or (g shl 8) or b

    private fun parseHexColor(hex: String): Int {
        require(hex.length == 7 && hex[0] == '#') { "Expected #RRGGBB color, got $hex" }
        var rgb = 0
        for (i in 1..6) {
            val digit = Character.digit(hex[i], 16)
            require(digit >= 0) { "Invalid hex digit in $hex" }
            rgb = (rgb shl 4) or digit
        }
        return BLACK or rgb
    }
}

/**
 * 终端配色方案：16 个 ANSI 色 + 前景/背景 + 一个 UI accent（均为 #rrggbb）。
 * 更新默认调色板，影响随后创建或重置配色的会话。
 */
data class TermColorScheme(
    val id: String,
    val name: String,
    val isDark: Boolean,
    val bg: String,
    val fg: String,
    val accent: String,
    val ansi: List<String>,
) {
    /**
     * 把本方案写入全局终端调色板。光标不另设颜色，由内核按背景亮度自动选取，跟着配色走：
     * 终端是长时间盯着看的正文区，彩色光标会一直抢眼（试过朱砂，太突兀）。
     */
    fun applyToTerminal() {
        TerminalPalette.apply(this)
    }
}

object TerminalThemes {
    const val DEFAULT_ID = "default"
    /** 开启「配色随明暗联动」后，浅色模式那一侧的默认方案。 */
    const val DEFAULT_LIGHT_ID = "default_light"

    val all: List<TermColorScheme> = listOf(
        TermColorScheme("default", "Default (xterm)", true, "#000000", "#FFFFFF", "#7FE3C4",
            listOf("#000000", "#CD0000", "#00CD00", "#CDCD00", "#6495ED", "#CD00CD", "#00CDCD", "#E5E5E5", "#7F7F7F", "#FF0000", "#00FF00", "#FFFF00", "#5C5CFF", "#FF00FF", "#00FFFF", "#FFFFFF")),
    TermColorScheme("tokyo_night", "Tokyo Night", true, "#1A1B26", "#C0CAF5", "#7DCFFF",
        listOf("#15161E", "#F7768E", "#9ECE6A", "#E0AF68", "#7AA2F7", "#BB9AF7", "#7DCFFF", "#A9B1D6", "#414868", "#FF899D", "#9FE044", "#FABA4A", "#8DB0FF", "#C7A9FF", "#A4DAFF", "#C0CAF5")),
    TermColorScheme("dracula", "Dracula", true, "#282A36", "#F8F8F2", "#8BE9FD",
        listOf("#21222C", "#FF5555", "#50FA7B", "#F1FA8C", "#BD93F9", "#FF79C6", "#8BE9FD", "#F8F8F2", "#6272A4", "#FF6E6E", "#69FF94", "#FFFFA5", "#D6ACFF", "#FF92DF", "#A4FFFF", "#FFFFFF")),
    TermColorScheme("nord", "Nord", true, "#2E3440", "#f1f6ff", "#88C0D0",
        listOf("#3B4252", "#BF616A", "#A3BE8C", "#EBCB8B", "#81A1C1", "#B48EAD", "#88C0D0", "#E5E9F0", "#4C566A", "#BF616A", "#A3BE8C", "#EBCB8B", "#81A1C1", "#B48EAD", "#8FBCBB", "#ECEFF4")),
    TermColorScheme("one_dark", "One Dark", true, "#282C34", "#ABB2BF", "#56B6C2",
        listOf("#1E2127", "#E06C75", "#98C379", "#D19A66", "#61AFEF", "#C678DD", "#56B6C2", "#ABB2BF", "#5C6370", "#E06C75", "#98C379", "#D19A66", "#61AFEF", "#C678DD", "#56B6C2", "#FFFFFF")),
    TermColorScheme("catppuccin_mocha", "Catppuccin Mocha", true, "#1E1E2E", "#CDD6F4", "#94E2D5",
        listOf("#45475A", "#F38BA8", "#A6E3A1", "#F9E2AF", "#89B4FA", "#F5C2E7", "#94E2D5", "#BAC2DE", "#585B70", "#F38BA8", "#A6E3A1", "#F9E2AF", "#89B4FA", "#F5C2E7", "#94E2D5", "#A6ADC8")),
    TermColorScheme("gruvbox_dark", "Gruvbox Dark", true, "#282828", "#EBDBB2", "#689D6A",
        listOf("#282828", "#CC241D", "#98971A", "#D79921", "#458588", "#B16286", "#689D6A", "#A89984", "#928374", "#FB4934", "#B8BB26", "#FABD2F", "#83A598", "#D3869B", "#8EC07C", "#EBDBB2")),
    TermColorScheme("ayu_dark", "Ayu Dark", true, "#0A0E14", "#B3B1AD", "#90E1C6",
        listOf("#01060E", "#EA6C73", "#91B362", "#F9AF4F", "#53BDFA", "#FAE994", "#90E1C6", "#C7C7C7", "#686868", "#F07178", "#C2D94C", "#FFB454", "#59C2FF", "#FFEE99", "#95E6CB", "#FFFFFF")),
    TermColorScheme("solarized_dark", "Solarized Dark", true, "#002B36", "#839496", "#2AA198",
        listOf("#073642", "#DC322F", "#859900", "#B58900", "#268BD2", "#D33682", "#2AA198", "#EEE8D5", "#002B36", "#CB4B16", "#586E75", "#657B83", "#839496", "#6C71C4", "#93A1A1", "#FDF6E3")),
    TermColorScheme("monokai", "Monokai Classic", true, "#272822", "#FDFFF1", "#66D9EF",
        listOf("#272822", "#F92672", "#A6E22E", "#E6DB74", "#FD971F", "#AE81FF", "#66D9EF", "#FDFFF1", "#6E7066", "#F92672", "#A6E22E", "#E6DB74", "#FD971F", "#AE81FF", "#66D9EF", "#FDFFF1")),
    TermColorScheme("april_dark", "April Dark", true, "#141B18", "#FFFFFF", "#C5E86C",
        listOf("#101513", "#E06C75", "#98C379", "#E5C07B", "#61AFEF", "#B876B8", "#5FB8A0", "#8A9992", "#5C6B64", "#EB8A91", "#C5E86C", "#F0D499", "#82C2F3", "#D098D0", "#85CDB6", "#FFFFFF")),
    TermColorScheme("rose_pine", "Rose Pine", true, "#191724", "#E0DEF4", "#EBBCBA",
        listOf("#26233A", "#EB6F92", "#31748F", "#F6C177", "#9CCFD8", "#C4A7E7", "#EBBCBA", "#E0DEF4", "#6E6A86", "#EB6F92", "#31748F", "#F6C177", "#9CCFD8", "#C4A7E7", "#EBBCBA", "#E0DEF4")),
    TermColorScheme("owl", "Owl", true, "#2F2B2C", "#DEDEDE", "#7F7F7F",
        listOf("#302C2C", "#5A5A5A", "#989898", "#CACACA", "#656565", "#B1B1B1", "#7F7F7F", "#DEDEDE", "#5D595B", "#DA5B2C", "#989898", "#CACACA", "#656565", "#B1B1B1", "#7F7F7F", "#FFFFFF")),
    TermColorScheme("seafoam", "Seafoam Pastel", true, "#243435", "#D4E7D4", "#729494",
        listOf("#757575", "#825D4D", "#728C62", "#ADA16D", "#4D7B82", "#8A7267", "#729494", "#E0E0E0", "#8A8A8A", "#CF937A", "#98D9AA", "#FAE79D", "#7AC3CF", "#D6B2A1", "#ADE0E0", "#E0E0E0")),
    TermColorScheme("night", "Night", true, "#363B40", "#ffffff", "#82AAFF",
        listOf("#1F2226", "#F07178", "#C3E88D", "#FFCB6B", "#82AAFF", "#C792EA", "#89DDFF", "#BFC7D5", "#676E95", "#FF8B92", "#D2EE9F", "#FFD68A", "#9CBEFF", "#D5A8F0", "#A5E5FF", "#FFFFFF")),
    // ---------------- 浅色方案（白天/强光下使用；ANSI 亮色系压暗，保证在浅底上可读）----------------
    TermColorScheme(DEFAULT_LIGHT_ID, "Default Light", false, "#FDFDFD", "#2B2C2E", "#1F6674",
        listOf("#2B2C2E", "#A6244A", "#2F6B3C", "#8A5200", "#2F5FA8", "#6E4A8E", "#1F6674", "#6F6E68", "#5B5B58", "#C22F57", "#2A7A40", "#9A5B00", "#2F6BC4", "#8253AB", "#1C7585", "#2B2C2E")),
    TermColorScheme("solarized_light", "Solarized Light", false, "#FDF6E3", "#657B83", "#2AA198",
        listOf("#EEE8D5", "#DC322F", "#859900", "#B58900", "#268BD2", "#D33682", "#2AA198", "#073642", "#FDF6E3", "#CB4B16", "#93A1A1", "#839496", "#657B83", "#6C71C4", "#586E75", "#002B36")),
    TermColorScheme("github_light", "GitHub Light", false, "#FFFFFF", "#24292F", "#0969DA",
        listOf("#24292F", "#CF222E", "#116329", "#4D2D00", "#0969DA", "#8250DF", "#1B7C83", "#6E7781", "#57606A", "#A40E26", "#1A7F37", "#633C01", "#218BFF", "#A475F9", "#3192AA", "#24292F")),
    TermColorScheme("one_light", "One Light", false, "#FAFAFA", "#383A42", "#0184BC",
        listOf("#383A42", "#E45649", "#50A14F", "#C18401", "#4078F2", "#A626A4", "#0184BC", "#A0A1A7", "#4F525E", "#DF6C75", "#4DB05A", "#B1811B", "#4A85F0", "#A342A0", "#0997B3", "#383A42")),
    TermColorScheme("catppuccin_latte", "Catppuccin Latte", false, "#EFF1F5", "#4C4F69", "#179299",
        listOf("#5C5F77", "#D20F39", "#40A02B", "#DF8E1D", "#1E66F5", "#EA76CB", "#179299", "#ACB0BE", "#6C6F85", "#D20F39", "#40A02B", "#DF8E1D", "#1E66F5", "#EA76CB", "#179299", "#BCC0CC")),
    TermColorScheme("gruvbox_light", "Gruvbox Light", false, "#FBF1C7", "#3C3836", "#427B58",
        listOf("#FBF1C7", "#9D0006", "#79740E", "#B57614", "#076678", "#8F3F71", "#427B58", "#7C6F64", "#928374", "#9D0006", "#79740E", "#B57614", "#076678", "#8F3F71", "#427B58", "#3C3836")),
    )

    /** The default light scheme lies on the ground of the interface's tone, which its id then names after a colon. */
    fun inTone(id: String, tone: String): String = if (id == DEFAULT_LIGHT_ID) "$id:${Tone.of(tone).id}" else id

    fun byId(id: String?): TermColorScheme {
        val scheme = all.firstOrNull { it.id == id?.substringBefore(':') } ?: all.first()
        val tone = id?.substringAfter(':', "").orEmpty()
        return if (tone.isEmpty()) scheme else scheme.copy(bg = Tone.of(tone).terminal)
    }
}
