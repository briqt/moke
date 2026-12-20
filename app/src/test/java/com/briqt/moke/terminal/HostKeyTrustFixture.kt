package com.briqt.moke.terminal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Approves first-use host-key prompts for [target] through [HostKeyPrompt] instead of mutating
 * [HostKeyPrompt.autoTrust], which races with [com.briqt.moke.MokeApplication]'s settings mirror.
 */
internal suspend fun <T> withTrustedHostKey(target: String, block: suspend () -> T): T = coroutineScope {
    val approver = launch(Dispatchers.Default) {
        HostKeyPrompt.pending.collect { request ->
            if (request != null && request.target == target) {
                HostKeyPrompt.resolve(request.id, true)
            }
        }
    }
    try {
        block()
    } finally {
        withContext(NonCancellable) {
            approver.cancelAndJoin()
            HostKeyPrompt.pending.value
                ?.takeIf { it.target == target }
                ?.let { HostKeyPrompt.dismiss(it.id) }
        }
    }
}
