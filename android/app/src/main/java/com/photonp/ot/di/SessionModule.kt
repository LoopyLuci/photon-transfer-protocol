package com.photonp.ot.di

import com.photonp.ot.session.AutoModeDetector
import com.photonp.ot.session.SessionFactory
import com.photonp.ot.session.SessionResultDeliverer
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
        mlBridge: com.photonp.ot.ml.MlBridge,
        logger: com.photonp.ot.core.PhotonpLogger,
    ): AutoModeDetector = AutoModeDetector(mlBridge, logger)
}
