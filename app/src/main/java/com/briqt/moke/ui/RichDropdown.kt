package com.briqt.moke.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.briqt.moke.ui.theme.MokeShapes
import com.briqt.moke.ui.theme.mokeMenuBorder
import com.briqt.moke.ui.theme.mokeTextFieldColors

/** 富下拉项：不止 name，还带副标题 / 标签 / 状态 / 前导（色块或图标）。 */
data class DropdownOption(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val annotatedSubtitle: AnnotatedString? = null,
    val tags: List<BadgeSpec> = emptyList(),
    val status: String? = null,
    val leading: (@Composable () -> Unit)? = null,
)

/**
 * 通用富下拉框（字体 / 配色 / 跳板机 / 网络共用）。收起时锚点显示当前选中项标题；展开后每行含
 * 前导 + 标题 + 标签 + 副标题 + 状态，点击即回调选择/触发动作。可选 [footer]（如"管理字体…"）。
 *
 * [enabled] 为 false 时整体置灰、不能展开（值保留）；[isError] + [supportingText] 用于失效引用等
 * 必须改选的情况；[missingTitle] 是选中项已不在列表里时锚点显示的文字。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RichDropdown(
    label: String,
    options: List<DropdownOption>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isError: Boolean = false,
    supportingText: String? = null,
    missingTitle: String = "—",
    footer: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = options.firstOrNull { it.id == selectedId }

    ExposedDropdownMenuBox(
        expanded = expanded && enabled,
        onExpandedChange = { if (enabled) expanded = it },
        modifier = modifier,
    ) {
        OutlinedTextField(
            colors = mokeTextFieldColors(),
            value = selected?.title ?: missingTitle,
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            isError = isError,
            label = { Text(label) },
            leadingIcon = selected?.leading?.let { lead -> { lead() } },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded && enabled) },
            supportingText = supportingText?.let { { Text(it) } },
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { expanded = false },
            shape = MenuDefaults.shape,
            containerColor = MenuDefaults.containerColor,
            border = mokeMenuBorder(),
        ) {
            options.forEach { opt ->
                val isSelected = opt.id == selectedId
                DropdownMenuItem(
                    text = { OptionRow(opt, selected = isSelected) },
                    trailingIcon = if (isSelected && opt.status == null) {
                        { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                    } else null,
                    onClick = {
                        onSelect(opt.id)
                        expanded = false
                    },
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .clip(MokeShapes.control)
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                            else Color.Transparent,
                        ),
                )
            }
            footer?.invoke { expanded = false }
        }
    }
}

/**
 * 可编辑下拉（combo）：文本框可自由输入（即新建），下拉列出现有候选（点击填入）。
 * 用于"分组"这类**动态枚举**——候选全部来自现有数据，输入即可新建，无独立管理；
 * 某候选无人使用时自然不在 [options] 中出现（调用方从现有数据去重得到 options）。
 * [options] 为空时退化为普通单行文本框（不显示下拉箭头/菜单）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditableDropdownField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    options: List<String>,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    // 建议项：输入为空列出全部候选；否则按输入模糊过滤（不区分大小写）。
    val q = value.trim()
    val suggestions = if (q.isEmpty()) options else options.filter { it.contains(q, ignoreCase = true) }

    ExposedDropdownMenuBox(
        expanded = expanded && suggestions.isNotEmpty(),
        onExpandedChange = { expanded = it },
        modifier = modifier,
    ) {
        OutlinedTextField(
            colors = mokeTextFieldColors(),
            value = value,
            onValueChange = { onValueChange(it); expanded = true },
            singleLine = true,
            label = { Text(label) },
            placeholder = placeholder?.let { { Text(it) } },
            // 有候选才给下拉箭头；无候选（首台主机/无分组）时就是普通文本框。
            trailingIcon = if (options.isNotEmpty()) {
                { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) }
            } else null,
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable)
                .fillMaxWidth(),
        )
        if (suggestions.isNotEmpty()) {
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                shape = MenuDefaults.shape,
                containerColor = MenuDefaults.containerColor,
                border = mokeMenuBorder(),
            ) {
                suggestions.forEach { opt ->
                    DropdownMenuItem(
                        text = { Text(opt) },
                        onClick = { onValueChange(opt); expanded = false },
                    )
                }
            }
        }
    }
}

@Composable
internal fun OptionRow(opt: DropdownOption, selected: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        opt.leading?.invoke()
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    opt.title,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f, fill = false),
                )
                opt.tags.forEach { MokeBadge(it.text, it.color) }
            }
            when {
                opt.annotatedSubtitle != null -> Text(
                    opt.annotatedSubtitle,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                opt.subtitle != null -> Text(
                    opt.subtitle,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (opt.status != null) {
            Text(opt.status, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
