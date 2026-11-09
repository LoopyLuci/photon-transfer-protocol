package com.protonp.ot.core

/**
 * Minimal typed Result to avoid the checked-exception ceremony of Kotlin and
 * to make transfer outcomes explicit in the type system.
 *
 * Kotlin's built-in `Result<T>` is a good choice for fine-grained control
 * flow, but transfer operations span hours and need to be serialisable and
 * observed across coroutines, hence a sealed class.
 */
sealed class ProtonpResult<out T> {

    data class Success<out T>(val value: T) : ProtonpResult<T>()

    data class Failure(val error: ProtonpError, val cause: Throwable? = null) :
        ProtonpResult<Nothing>()

    inline fun onSuccess(block: (T) -> Unit): ProtonpResult<T> {
        if (this is Success) block(value)
        return this
    }

    inline fun onFailure(block: (ProtonpError, Throwable?) -> Unit): ProtonpResult<T> {
        if (this is Failure) block(error, cause)
        return this
    }

    inline fun <R> fold(
        onSuccess: (T) -> R,
        onFailure: (ProtonpError, Throwable?) -> R,
    ): R = when (this) {
        is Success -> onSuccess(value)
        is Failure -> onFailure(error, cause)
    }

    fun getOrNull(): T? = (this as? Success)?.value

    fun getOrThrow(): T = when (this) {
        is Success -> value
        is Failure -> throw ProtonpException(error, cause)
    }
}

class ProtonpException(
    val error: ProtonpError,
    cause: Throwable? = null
) : Exception(error.userMessage, cause)
