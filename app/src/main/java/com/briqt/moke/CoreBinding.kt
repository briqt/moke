package com.briqt.moke

import com.briqt.moke.core.uniffi.RustBuffer

/**
 * Sets up the native binding's shared JNA state on one thread before the process uses the
 * binding from several threads.
 *
 * JNA builds its native type descriptors in a class initializer that itself creates structures,
 * and it checks each structure class under a process-wide cache lock. The binding's two kinds of
 * first call take these in opposite orders: starting the kernel loads the library, which begins
 * the type descriptors and then waits for the cache lock; a plain call first builds its call
 * status, a structure holding a buffer structure, which takes the cache lock and then needs the
 * type descriptors. When both happen for the first time on two threads at once, each waits for
 * the other forever. Building one structure here, before any other thread starts, finishes the
 * type descriptors so neither order can block on them.
 *
 * This only loads JNA's own dispatch library, not the binding library.
 */
internal object CoreBinding {
    fun prepare() {
        RustBuffer.ByValue()
    }
}
