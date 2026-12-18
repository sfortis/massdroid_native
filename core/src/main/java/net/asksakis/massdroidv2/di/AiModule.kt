package net.asksakis.massdroidv2.di

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import net.asksakis.massdroidv2.data.ai.AesGcmCipher
import net.asksakis.massdroidv2.data.ai.AiMixSettingsStore
import net.asksakis.massdroidv2.data.ai.androidKeystoreAesKey
import net.asksakis.massdroidv2.data.ai.deleteAndroidKeystoreKey
import net.asksakis.massdroidv2.data.ai.db.AiCacheDao
import net.asksakis.massdroidv2.data.ai.db.AiCacheDatabase
import net.asksakis.massdroidv2.domain.recommendation.ai.AiTrackResolver
import java.io.File
import javax.inject.Named
import javax.inject.Singleton

/** Wiring of the AI Smart Mix storage. Nothing here is backed up; see the two providers. */
@Module
@InstallIn(SingletonComponent::class)
object AiModule {

    /**
     * The settings live in a DataStore file of their own. The backup rules name the files they
     * copy, and this one is not among them. One instance per process, as DataStore requires.
     */
    @Provides
    @Singleton
    fun provideAiMixSettingsStore(@ApplicationContext context: Context): AiMixSettingsStore = AiMixSettingsStore(
        dataStore = PreferenceDataStoreFactory.create {
            context.preferencesDataStoreFile(AiMixSettingsStore.DATASTORE_NAME)
        },
        cipher = AesGcmCipher(
            key = { androidKeystoreAesKey(AiMixSettingsStore.KEYSTORE_ALIAS) },
            resetKey = { deleteAndroidKeystoreKey(AiMixSettingsStore.KEYSTORE_ALIAS) },
        ),
    )

    /**
     * The file sits in noBackupFilesDir, because the backup rules copy the whole databases
     * directory. Any schema change rebuilds the database empty; it holds only caches.
     */
    @Provides
    @Singleton
    fun provideAiCacheDatabase(@ApplicationContext context: Context): AiCacheDatabase = Room.databaseBuilder(
        context,
        AiCacheDatabase::class.java,
        File(context.noBackupFilesDir, AiCacheDatabase.FILE_NAME).absolutePath,
    ).fallbackToDestructiveMigration().build()

    @Provides
    fun provideAiCacheDao(db: AiCacheDatabase): AiCacheDao = db.aiCacheDao()

    /** The versionCode of the running app, or 0 when the platform does not answer. */
    @Provides
    @Named(AiTrackResolver.APP_VERSION_CODE)
    fun provideAppVersionCode(@ApplicationContext context: Context): Long = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: PackageManager.NameNotFoundException) {
        0L
    }
}
