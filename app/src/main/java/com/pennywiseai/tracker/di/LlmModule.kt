package com.pennywiseai.tracker.di

import com.pennywiseai.tracker.core.Constants
import com.pennywiseai.tracker.data.claude.ClaudeLlmService
import com.pennywiseai.tracker.data.service.LlmServiceImpl
import com.pennywiseai.tracker.domain.service.LlmService
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object LlmModule {

    /** Ask runs on Claude (the user's own key) while the on-device model is off in this build. */
    @Provides
    @Singleton
    fun provideLlmService(
        onDevice: Provider<LlmServiceImpl>,
        claude: Provider<ClaudeLlmService>,
    ): LlmService = if (Constants.Privacy.ON_DEVICE_AI_ENABLED) onDevice.get() else claude.get()
}
