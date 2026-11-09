package com.protonp.ot.di

import android.content.Context
import androidx.camera.lifecycle.ProcessCameraProvider
import com.google.common.util.concurrent.ListenableFuture
import com.protonp.ot.capture.CameraController
import com.protonp.ot.capture.CameraControllerImpl
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier @Retention(AnnotationRetention.BINARY) annotation class CameraExecutor

@Module
@InstallIn(SingletonComponent::class)
abstract class CameraModule {

    @Binds @Singleton
    abstract fun bindCameraController(impl: CameraControllerImpl): CameraController

    companion object {

        @Provides @Singleton
        @CameraExecutor
        fun provideCameraExecutor(): ExecutorService =
            Executors.newFixedThreadPool(3) { r ->
                Thread(r, "protonp-camera").apply { priority = Thread.NORM_PRIORITY + 1 }
            }

        /** Process-wide CameraX provider future; the controller awaits it once per bind. */
        @Provides @Singleton
        fun provideCameraProviderFuture(
            @ApplicationContext context: Context,
        ): ListenableFuture<ProcessCameraProvider> = ProcessCameraProvider.getInstance(context)
    }
}
