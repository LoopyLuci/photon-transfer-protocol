package com.protonp.ot.di

import com.protonp.ot.motor.MotorController
import com.protonp.ot.motor.MotorControllerImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class MotorModule {

    @Binds @Singleton
    abstract fun bindMotorController(impl: MotorControllerImpl): MotorController
}
