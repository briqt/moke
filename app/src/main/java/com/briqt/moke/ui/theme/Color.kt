package com.briqt.moke.ui.theme

import androidx.compose.ui.graphics.Color

// 墨客配色「墨分五色」：一锭墨分浓淡管层次，唯一的彩色是朱砂印。
// 深处是墨（略偏冷），浅处是纸（略偏暖），中间的灰由两头混出来。
// 品牌色不进可点元素：主色就是正文墨色，强调靠字重；彩色只留给状态（绿）、危险（胭脂）和朱砂。
// 命名保持稳定，供 Theme.kt 映射到 Material3 全量角色，避免未定义角色回退默认紫。

// ---------------- 深色 ----------------

val InkBg = Color(0xFF0C0D0E)            // 页面底（surfaceContainerLowest）
val InkSurface = Color(0xFF161718)       // 栏、分段卡片、静态输入框底（surface）
val InkSurfaceLow = Color(0xFF1F2023)    // 底部抽屉（surfaceContainerLow，高于静态卡片）
val InkMenu = Color(0xFF212225)          // 弹出菜单（surfaceContainer）
val InkDialog = Color(0xFF222326)        // 对话框、拖拽浮起行、悬浮条（surfaceContainerHigh）
val InkControl = Color(0xFF2A2B2F)       // 控件槽底、未选中开关轨道、按键（surfaceContainerHighest）
val InkLifted = Color(0xFF333438)        // 选中胶囊、导航指示条
val InkHairline = Color(0xFF2E2F33)      // 细线、菜单微护边、未聚焦输入框描边
val InkOutline = Color(0xFF73726C)       // 强描边（单次修饰键等）
val InkMuted = Color(0xFFA6A59F)         // 说明字
val InkText = Color(0xFFECEAE4)          // 正文，也是主色

val InkSeal = Color(0xFFD9532C)          // 朱砂：光标
val InkOk = Color(0xFF72C48F)            // 状态绿
val InkDanger = Color(0xFFF07892)        // 胭脂：危险操作与报错
val InkOnDanger = Color(0xFF2A0A12)
val InkDangerContainer = Color(0xFF3D1620)
val InkOnDangerContainer = Color(0xFFFFD9E0)

// ---------------- 浅色 ----------------

val PaperBg = Color(0xFFF2F1EC)          // 宣纸页面底（background / surfaceContainerLowest）
val PaperSurface = Color(0xFFFAF9F5)     // 栏、分段卡片、静态输入框底（surface）
val PaperSurfaceLow = Color(0xFFFFFFFF)  // 底部抽屉（surfaceContainerLow，纯白浮层）
val PaperDialog = Color(0xFFFFFFFF)      // 弹出菜单、对话框、悬浮条（纯白浮层，与卡片拉开阶梯）
val PaperControl = Color(0xFFE6E4DD)     // 控件槽底、未选中开关轨道、按键
val PaperLifted = Color(0xFFDAD8D0)      // 选中胶囊、导航指示条
val PaperHairline = Color(0xFFDFDDD5)    // 细线、菜单微护边、未聚焦输入框描边
val PaperOutline = Color(0xFF86857F)     // 强描边
val PaperMuted = Color(0xFF55544E)       // 说明字
val PaperText = Color(0xFF17181A)        // 正文，也是主色

val PaperSeal = Color(0xFFBC3D17)
val PaperOk = Color(0xFF2A7449)
val PaperDanger = Color(0xFFA8244D)
val PaperOnDanger = Color(0xFFFFFFFF)
val PaperDangerContainer = Color(0xFFF8DDE3)
val PaperOnDangerContainer = Color(0xFF3E0718)

// ---------------- 两套共用 ----------------

/** 朱砂实心块（角标、小印）：两套主题同一个值，其上白字对比 5.5。也是启动图标的印色。 */
val SealFill = Color(0xFFBC3D17)
val OnSealFill = Color(0xFFFFFFFF)
