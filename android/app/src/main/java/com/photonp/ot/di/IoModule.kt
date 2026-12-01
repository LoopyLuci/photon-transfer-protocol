package com.photonp.ot.di

import com.photonp.ot.io.FileHandler
import com.photonp.ot.io.FileHandlerImpl
import com.photonp.ot.io.ReceivedFileStore
import com.photonp.ot.io.ReceivedFileStoreImpl
import com.photonp.ot.io.Sha256Verifier
import com.photonp.ot.io.Sha256VerifierImpl
import com.photonp.ot.transfer.TransferSession
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class IoModule {

    @Binds @Singleton
    abstract fun bindFileHandler(impl: FileHandlerImpl): FileHandler

    @Binds @Singleton
    abstract fun bindSha256Verifier(impl: Sha256VerifierImpl): Sha256Verifier

    @Binds @Singleton
    abstract fun bindReceivedFileStore(impl: ReceivedFileStoreImpl): ReceivedFileStore
}
