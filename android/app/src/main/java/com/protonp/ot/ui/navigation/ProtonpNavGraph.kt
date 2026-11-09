package com.protonp.ot.ui.navigation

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
import com.protonp.ot.ui.screens.home.HomeScreen
import com.protonp.ot.ui.screens.kinetic.KineticScanScreen
import com.protonp.ot.ui.screens.result.ResultDetailScreen
import com.protonp.ot.ui.screens.settings.SettingsScreen
import com.protonp.ot.ui.screens.staticscan.StaticScanScreen

/**
 * Top-level navigation graph.
 *
 * The scanning screens are full-screen camera destinations with no bottom
 * bar; Home and Settings share the standard scaffold. Transitions are
 * horizontal for forward navigation and fade for returning to Home, which
 * matches the user's mental model of "entering" and "leaving" a scanner.
 */
@Composable
fun ProtonpNavGraph(
    navController: NavHostController = rememberNavController(),
) {
    NavHost(
        navController = navController,
        startDestination = ProtonpRoute.Home,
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
        composable<ProtonpRoute.Home> {
            HomeScreen(
                onScanStatic = { navController.navigate(ProtonpRoute.StaticScan) },
                onScanKinetic = { navController.navigate(ProtonpRoute.KineticScan) },
                onOpenSettings = { navController.navigate(ProtonpRoute.Settings) },
                onOpenResult = { id ->
                    navController.navigate(ProtonpRoute.ResultDetail(id))
                },
            )
        }

        composable<ProtonpRoute.StaticScan> {
            StaticScanScreen(
                onFinished = { resultId ->
                    navController.popBackStack()
                    if (resultId != null) {
                        navController.navigate(ProtonpRoute.ResultDetail(resultId))
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable<ProtonpRoute.KineticScan> {
            KineticScanScreen(
                onFinished = { resultId ->
                    navController.popBackStack()
                    if (resultId != null) {
                        navController.navigate(ProtonpRoute.ResultDetail(resultId))
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable<ProtonpRoute.Settings> {
            SettingsScreen(onBack = { navController.popBackStack() })
        }

        composable<ProtonpRoute.ResultDetail> { backStackEntry ->
            val route: ProtonpRoute.ResultDetail = backStackEntry.toRoute()
            ResultDetailScreen(
                sessionResultId = route.sessionResultId,
                onBack = { navController.popBackStack() },
            )
        }
    }
}
