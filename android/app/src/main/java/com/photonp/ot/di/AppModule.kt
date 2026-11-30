package com.photonp.ot.di

import android.content.Context
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.photonp.ot.core.LogcatLogger
import com.photonp.ot.core.PhotonpLogger
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier @Retention(AnnotationRetention.BINARY) annotation class IoDispatcher
@Qualifier @Retention(AnnotationRetention.BINARY) annotation class DefaultDispatcher
@Qualifier @Retention(AnnotationRetention.BINARY) annotation class MainDispatcher
@Qualifier @Retention(AnnotationRetention.BINARY) annotation class CodecDispatcher
@Qualifier @Retention(AnnotationRetention.BINARY) annotation class AppScope

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides @Singleton
    fun providePowerManager(@ApplicationContext ctx: Context): PowerManager =
        // Context.getSystemService(Class) needs API 23; ContextCompat works on API 22.
        checkNotNull(ContextCompat.getSystemService(ctx, PowerManager::class.java))

    @Provides @Singleton
    fun providePhotonpLogger(impl: LogcatLogger): PhotonpLogger = impl

    @Provides @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides @DefaultDispatcher
    fun provideDefaultDispatcher(): CoroutineDispatcher = Dispatchers.Default

    @Provides @MainDispatcher
    fun provideMainDispatcher(): CoroutineDispatcher = Dispatchers.Main.immediate

    @Provides @CodecDispatcher @Singleton
    fun provideCodecDispatcher(): CoroutineDispatcher = Dispatchers.Default.limitedParallelism(2)

    @Provides @AppScope @Singleton
    fun provideAppScope(
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ): CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher)
}
