package com.protonp.ot.di

import com.protonp.ot.session.AutoModeDetector
import com.protonp.ot.session.SessionFactory
import com.protonp.ot.session.SessionResultDeliverer
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Session components are singletons only where they hold no per‑screen
 * state. The sessions themselves are constructed by [SessionFactory] and
 * are not part of the Hilt graph.
 */
@Module
@InstallIn(SingletonComponent::class)
object SessionModule {

    @Provides @Singleton
    fun provideAutoModeDetector(
        mlBridge: com.protonp.ot.ml.MlBridge,
        logger: com.protonp.ot.core.ProtonpLogger,
    ): AutoModeDetector = AutoModeDetector(mlBridge, logger)
}
