package com.briqt.moke.update

/** Sessions that are connected and transfers under way. */
data class WorkInUse(val sessions: Int, val transfers: Int) {
    val any: Boolean get() = sessions > 0 || transfers > 0
}
