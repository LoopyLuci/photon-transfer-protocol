package com.photonp.ot.ui.navigation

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
sealed interface PhotonpRoute {

    @Serializable
    data object Home : PhotonpRoute

    /** The one scanner: reads still, live and rotating codes, with the optional motor panel. */
    @Serializable
    data object Scanner : PhotonpRoute

    @Serializable
    data object Settings : PhotonpRoute

    @Serializable
    data class ResultDetail(val sessionResultId: String) : PhotonpRoute
}
