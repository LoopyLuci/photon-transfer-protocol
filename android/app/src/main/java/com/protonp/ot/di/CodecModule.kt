package com.protonp.ot.di

import com.protonp.ot.codec.CodecBridge
import com.protonp.ot.codec.CodecBridgeImpl
import com.protonp.ot.codec.ProtonpCodec
import com.protonp.ot.codec.ProtonpCodecImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Provides the codec façade. [CodecBridge] is the pure JNI wrapper around
 * the Rust core; [ProtonpCodec] is the Kotlin-level encoder/decoder that
 * orchestrates alphabet, LDPC, and fountain layers on top of the bridge.
 * Both are defined in Batch 4.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class CodecModule {

    @Binds @Singleton
    abstract fun bindCodecBridge(impl: CodecBridgeImpl): CodecBridge

    @Binds @Singleton
    abstract fun bindProtonpCodec(impl: ProtonpCodecImpl): ProtonpCodec
}
