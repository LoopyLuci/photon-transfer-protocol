package com.protonp.ot.ui.navigation

import kotlinx.serialization.Serializable

/**
 * Type-safe navigation routes.
 *
 * Each destination is a `@Serializable` object (no arguments) or data
 * class (with arguments), which gives compile-time safety for both the
 * route itself and its arguments. The compiler rejects navigation to a
 * route that does not exist and rejects calls with the wrong argument
 * types.
 */
sealed interface ProtonpRoute {

    @Serializable
    data object Home : ProtonpRoute

    /** The one scanner: reads still, live and rotating codes, with the optional motor panel. */
    @Serializable
    data object Scanner : ProtonpRoute

    @Serializable
    data object Settings : ProtonpRoute

    @Serializable
    data class ResultDetail(val sessionResultId: String) : ProtonpRoute
}
