package com.photonp.ot.ui.navigation

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.photonp.ot.ui.screens.home.HomeScreen
import com.photonp.ot.ui.screens.result.ResultDetailScreen
import com.photonp.ot.ui.screens.scanner.ScannerScreen
import com.photonp.ot.ui.screens.settings.SettingsScreen

/**
 * Top-level navigation graph.
 *
 * The scanner is a full-screen camera destination with no bottom bar; Home
 * and Settings share the standard scaffold. Transitions are horizontal for
 * forward navigation and fade for returning to Home, which matches the
 * user's mental model of "entering" and "leaving" a scanner.
 */
@Composable
fun PhotonpNavGraph(
    navController: NavHostController = rememberNavController(),
) {
    NavHost(
        navController = navController,
        startDestination = PhotonpRoute.Home,
        enterTransition = {
            slideInHorizontally(
                initialOffsetX = { it / 6 },
                animationSpec = tween(220),
            ) + fadeIn(tween(220))
        },
        exitTransition = {
            slideOutHorizontally(
                targetOffsetX = { -it / 6 },
                animationSpec = tween(220),
            ) + fadeOut(tween(180))
        },
        popEnterTransition = {
            slideInHorizontally(
                initialOffsetX = { -it / 6 },
                animationSpec = tween(220),
            ) + fadeIn(tween(220))
        },
        popExitTransition = {
            slideOutHorizontally(
                targetOffsetX = { it / 6 },
                animationSpec = tween(220),
            ) + fadeOut(tween(180))
        },
    ) {
        composable<PhotonpRoute.Home> {
            HomeScreen(
                onScan = { navController.navigate(PhotonpRoute.Scanner) },
                onOpenSettings = { navController.navigate(PhotonpRoute.Settings) },
                onOpenResult = { id ->
                    navController.navigate(PhotonpRoute.ResultDetail(id))
                },
            )
        }

        composable<PhotonpRoute.Scanner> {
            ScannerScreen(
                onFinished = { resultId ->
                    navController.popBackStack()
                    if (resultId != null) {
                        navController.navigate(PhotonpRoute.ResultDetail(resultId))
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable<PhotonpRoute.Settings> {
            SettingsScreen(onBack = { navController.popBackStack() })
        }

        composable<PhotonpRoute.ResultDetail> { backStackEntry ->
            val route: PhotonpRoute.ResultDetail = backStackEntry.toRoute()
            ResultDetailScreen(
                sessionResultId = route.sessionResultId,
                onBack = { navController.popBackStack() },
            )
        }
    }
}
