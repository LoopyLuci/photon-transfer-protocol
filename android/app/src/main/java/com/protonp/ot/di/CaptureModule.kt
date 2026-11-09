package com.protonp.ot.di

import com.protonp.ot.capture.FrameAnalyzer
import com.protonp.ot.capture.ProtonpFrameAnalyzer
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Binds the frame analyzer. The controller, converter, and rolling-shutter
 * estimator are all `@Inject`-constructed singletons and need no explicit
 * provider.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class CaptureModule {

    @Binds @Singleton
    abstract fun bindFrameAnalyzer(impl: ProtonpFrameAnalyzer): FrameAnalyzer
}
