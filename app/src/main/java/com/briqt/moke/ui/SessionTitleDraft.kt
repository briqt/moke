package com.briqt.moke.ui

import com.briqt.moke.terminal.SessionTitlePolicy

/** Only user values belong in a draft; automatic values are resolved for display each time. */
internal data class SessionTitleDraft(val prefix: String, val title: String) {
    fun preview(automaticPrefix: String, automaticTitle: String): String =
        SessionTitlePolicy.preview(prefix, title, automaticPrefix, automaticTitle)
}
