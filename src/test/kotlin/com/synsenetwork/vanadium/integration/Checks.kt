package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.Vanadium

/** Live checks fail the server start with a plain assertion message. */
internal fun check(ok: Boolean, message: () -> String) {
    if (!ok) throw AssertionError(message())
}

internal fun check(ok: Boolean, message: String) = check(ok) { message }

/**
 * [block] with `fastPaths` off, so the calls in it run vanilla's own methods: the reference a fast path's result is
 * compared with. Only on the server thread between waves, where nothing else reads the option.
 */
internal inline fun <T> withVanillaPaths(block: () -> T): T {
    val config = Vanadium.config
    check(config.fastPaths, "fastPaths is already off")
    config.fastPaths = false
    try {
        return block()
    } finally {
        config.fastPaths = true
    }
}
