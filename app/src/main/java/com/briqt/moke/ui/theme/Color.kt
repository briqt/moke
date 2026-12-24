package com.briqt.moke.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * The neutral colours of one tone in one theme, from the page up to what lies on top of it, and then the text.
 * Nothing that can be tapped is coloured: a choice shows by its fill, and colour is left to what means something,
 * which is green for online, crimson for danger and the seal's cinnabar for a cursor or something new.
 */
class Palette internal constructor(
    page: Int, pane: Int, sheet: Int, menu: Int, dialog: Int, control: Int, lifted: Int, key: Int,
    hairline: Int, outline: Int, muted: Int, text: Int,
) {
    val page = opaque(page)
    /** Beside the page, and under a field. */
    val pane = opaque(pane)
    val sheet = opaque(sheet)
    val menu = opaque(menu)
    val dialog = opaque(dialog)
    /** The current row, a label, a track. */
    val control = opaque(control)
    /** The chosen one of several. */
    val lifted = opaque(lifted)
    val key = opaque(key)
    val hairline = opaque(hairline)
    val outline = opaque(outline)
    val muted = opaque(muted)
    val text = opaque(text)
}

internal fun opaque(rgb: Int) = Color(0xFF000000 or rgb.toLong())

/**
 * The tones to choose from. Each level is as light in all of them and only turns in hue, so that the layers and the
 * contrast stay the same: every text here is at least 4.5:1 on every ground. The larger the area, the fainter the hue.
 */
enum class Tone(val id: String, sample: Int, /** The ground of a light terminal. */ val terminal: String, val dark: Palette, val light: Palette) {
    /** 水墨 */
    INK("ink", 0x8C8C8C, "#FDFDFD",
        dark = Palette(0x111111, 0x171717, 0x1F1F1F, 0x232323, 0x232323, 0x262626, 0x303030, 0x1B1B1B, 0x272727, 0x838383, 0xA0A0A0, 0xEAEAEA),
        light = Palette(0xF7F7F7, 0xFBFBFB, 0xFCFCFC, 0xFEFEFE, 0xFEFEFE, 0xEBEBEB, 0xE0E0E0, 0xEEEEEE, 0xE4E4E4, 0x737373, 0x535353, 0x1A1A1A)),
    /** 宣纸 */
    PAPER("paper", 0xB59B6A, "#FEFDFB",
        dark = Palette(0x12110F, 0x191713, 0x211F1B, 0x25231F, 0x25231F, 0x282622, 0x33302A, 0x1D1B17, 0x292723, 0x86837D, 0xA3A09A, 0xEBEAE8),
        light = Palette(0xF9F7F3, 0xFCFBF9, 0xFDFCFA, 0xFFFEFC, 0xFFFEFC, 0xEFEBE3, 0xE6DFD1, 0xF2EEE6, 0xE8E4DB, 0x787267, 0x585247, 0x1E1A12)),
    /** 竹影 */
    BAMBOO("bamboo", 0x5E9E8A, "#FBFEFD",
        dark = Palette(0x0E1211, 0x141817, 0x1A211F, 0x1E2523, 0x1E2523, 0x212826, 0x283330, 0x171D1B, 0x222927, 0x7C8683, 0x9AA3A0, 0xE8EBEA),
        light = Palette(0xF3F9F7, 0xF9FCFB, 0xFAFDFC, 0xFCFFFE, 0xFCFFFE, 0xE4EEEB, 0xD4E4DF, 0xE8F1EE, 0xDDE7E4, 0x6A7773, 0x4A5652, 0x141C1A)),
    /** 远山 */
    HILLS("hills", 0x6B8FBE, "#FCFDFE",
        dark = Palette(0x0E1115, 0x14171B, 0x1B1F25, 0x1F2329, 0x1F2329, 0x21262D, 0x2A313B, 0x171B20, 0x22272E, 0x7D848D, 0x9BA1A9, 0xE7EAEE),
        light = Palette(0xF4F7FB, 0xF9FBFE, 0xFAFCFF, 0xFDFEFF, 0xFDFEFF, 0xE7ECF3, 0xD9E1EC, 0xEAEFF6, 0xE0E5EC, 0x6D747D, 0x4D545D, 0x161A20)),
    /** 暮色 */
    DUSK("dusk", 0x9680BA, "#FDFCFF",
        dark = Palette(0x121015, 0x18161B, 0x201E24, 0x242229, 0x242229, 0x27242C, 0x322E39, 0x1C1A20, 0x28252D, 0x85818C, 0xA19EA7, 0xEBE9EE),
        light = Palette(0xF8F6FB, 0xFBFAFD, 0xFCFBFE, 0xFEFDFF, 0xFEFDFF, 0xECE9F1, 0xE2DDEB, 0xEFECF4, 0xE5E2EB, 0x75717C, 0x55515C, 0x1B1920));

    /** Shown beside its name. */
    val sample = opaque(sample)

    companion object {
        /** Takes the colours of the system, from Android 12. */
        const val WALLPAPER = "wallpaper"
        fun of(id: String): Tone = entries.firstOrNull { it.id == id } ?: INK
    }
}

val InkSeal = Color(0xFFD9532C)
val InkOk = Color(0xFF6EC28C)
val InkDanger = Color(0xFFEB7697)
val InkOnDanger = Color(0xFF2A0A12)
val InkDangerContainer = Color(0xFF3D1620)
val InkOnDangerContainer = Color(0xFFFFD9E0)

val PaperSeal = Color(0xFFBC3D17)
val PaperOk = Color(0xFF206A40)
val PaperDanger = Color(0xFFA6244A)
val PaperOnDanger = Color(0xFFFFFFFF)
val PaperDangerContainer = Color(0xFFF8DDE3)
val PaperOnDangerContainer = Color(0xFF3E0718)

/** 朱砂实心块（角标、小印）：两套主题同一个值，其上白字对比 5.5。也是启动图标的印色。 */
val SealFill = Color(0xFFBC3D17)
val OnSealFill = Color(0xFFFFFFFF)
