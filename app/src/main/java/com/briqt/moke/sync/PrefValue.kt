package com.briqt.moke.sync

/** 一个偏好值（只支持 DataStore 里实际用到的几种类型）。 */
sealed interface PrefValue {
    data class S(val v: String) : PrefValue
    data class B(val v: Boolean) : PrefValue
    data class F(val v: Float) : PrefValue
    data class I(val v: Int) : PrefValue
}
