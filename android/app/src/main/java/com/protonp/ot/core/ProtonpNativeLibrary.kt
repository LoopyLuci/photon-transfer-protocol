package com.protonp.ot.core

/**
 * Loads `libprotonp_core.so` once per process.
 *
 * A missing library is recorded instead of thrown. Loading in an `init` block
 * made a missing `.so` surface as an `UnsatisfiedLinkError` during dependency
 * injection, which crashed the app before any screen could report the problem.
 * Callers check [isAvailable] or call [requireAvailable] before the first JNI
 * call, so the failure reaches the user as a normal result.
 */
object ProtonpNativeLibrary {

    private const val NAME = "protonp_core"

    private val loadFailure: Throwable? = runCatching { System.loadLibrary(NAME) }.exceptionOrNull()

    /** True when the native core is loaded and its JNI methods can be called. */
    val isAvailable: Boolean
        get() = loadFailure == null

    /** Why the native core could not load, or null when it loaded. */
    val failureMessage: String?
        get() = loadFailure?.message

    /** Throws [IllegalStateException] with the load failure when the native core is missing. */
    fun requireAvailable() {
        check(isAvailable) { "native core unavailable: ${failureMessage ?: "library not loaded"}" }
    }
}
