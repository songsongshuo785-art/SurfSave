package com.myAllVideoBrowser.di.module

import android.app.Application
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import com.myAllVideoBrowser.DLApplication
import com.myAllVideoBrowser.ui.main.home.MainActivity
import com.myAllVideoBrowser.util.*
import dagger.Module
import dagger.Provides
import javax.inject.Singleton

@Module
class UtilModule {

    @Singleton
    @Provides
    fun bindDownloadManager(application: Application): DownloadManager =
        application.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    @Singleton
    @Provides
    fun bindFileUtil() = FileUtil()

    @Singleton
    @Provides
    fun bindSystemUtil() = SystemUtil()

    @Singleton
    @Provides
    fun bindIntentUtil(fileUtil: FileUtil) = IntentUtil(fileUtil)

    @Singleton
    @Provides
    fun bindAppUtil() = AppUtil()

    @Singleton
    @Provides
    fun provideNotificationIntentFactory(): NotificationIntentFactory =
        NotificationIntentFactory { context -> Intent(context, MainActivity::class.java) }

    @Singleton
    @Provides
    fun provideNotificationsHelper(
        dlApplication: DLApplication,
        intents: NotificationIntentFactory
    ): NotificationsHelper = NotificationsHelper(dlApplication.applicationContext, intents)

    @Singleton
    @Provides
    fun provideSharedPrefHelper(dlApplication: DLApplication, appUtil: AppUtil): SharedPrefHelper {
        return SharedPrefHelper(dlApplication.applicationContext, appUtil)
    }
}