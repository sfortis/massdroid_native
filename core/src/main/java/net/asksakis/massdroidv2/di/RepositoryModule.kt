package net.asksakis.massdroidv2.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.database.AppDatabase
import net.asksakis.massdroidv2.data.database.PlayHistoryDao
import net.asksakis.massdroidv2.data.genre.GenreSpellingResolver
import net.asksakis.massdroidv2.data.musicbrainz.MusicBrainzGenreResolver
import net.asksakis.massdroidv2.data.provider.ProviderManifestCache
import net.asksakis.massdroidv2.data.repository.MaAuthRepositoryImpl
import net.asksakis.massdroidv2.data.repository.MusicRepositoryImpl
import net.asksakis.massdroidv2.data.repository.PlayHistoryRepositoryImpl
import net.asksakis.massdroidv2.data.repository.PlayerRepositoryImpl
import net.asksakis.massdroidv2.data.repository.SettingsRepositoryImpl
import net.asksakis.massdroidv2.data.repository.SmartListeningRepositoryImpl
import net.asksakis.massdroidv2.data.repository.PartyRepositoryImpl
import net.asksakis.massdroidv2.data.repository.SmartPlaylistRepositoryImpl
import net.asksakis.massdroidv2.data.repository.queue.QueueItemsCoordinator
import net.asksakis.massdroidv2.data.websocket.MaAuthProbe
import net.asksakis.massdroidv2.data.websocket.MaWebSocketClient
import net.asksakis.massdroidv2.data.websocket.OAuthCallbackBus
import net.asksakis.massdroidv2.domain.repository.MaAuthRepository
import net.asksakis.massdroidv2.domain.repository.MusicRepository
import net.asksakis.massdroidv2.domain.repository.PlayHistoryRepository
import net.asksakis.massdroidv2.domain.repository.PlayerRepository
import net.asksakis.massdroidv2.domain.repository.SettingsRepository
import net.asksakis.massdroidv2.domain.repository.SmartListeningRepository
import net.asksakis.massdroidv2.domain.repository.PartyRepository
import net.asksakis.massdroidv2.domain.repository.SmartPlaylistRepository
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object RepositoryModule {

    @Provides
    @Singleton
    fun provideSettingsRepository(
        @ApplicationContext context: Context
    ): SettingsRepository = SettingsRepositoryImpl(context)

    @Provides
    @Singleton
    fun providePlayHistoryRepository(
        dao: PlayHistoryDao,
        json: Json,
        appDatabase: AppDatabase,
        genreSpellings: GenreSpellingResolver,
        aiCacheDao: net.asksakis.massdroidv2.data.ai.db.AiCacheDao,
        aiMixSettingsStore: net.asksakis.massdroidv2.data.ai.AiMixSettingsStore
    ): PlayHistoryRepository = PlayHistoryRepositoryImpl(
        dao, json, appDatabase, genreSpellings, aiCacheDao, aiMixSettingsStore::clearRecentRequests
    )

    @Provides
    @Singleton
    fun provideSmartListeningRepository(
        dao: PlayHistoryDao,
        settingsRepository: SettingsRepository,
        transactions: net.asksakis.massdroidv2.data.database.TransactionRunner,
        artistAliases: net.asksakis.massdroidv2.domain.repository.ArtistAliasResolver
    ): SmartListeningRepository =
        SmartListeningRepositoryImpl(dao, settingsRepository, transactions, artistAliases)

    @Provides
    @Singleton
    fun provideArtistAliasResolver(
        musicRepository: MusicRepository,
        providerManifestCache: net.asksakis.massdroidv2.data.provider.ProviderManifestCache
    ): net.asksakis.massdroidv2.domain.repository.ArtistAliasResolver =
        net.asksakis.massdroidv2.data.repository.MaArtistAliasResolver(musicRepository) {
            providerManifestCache.musicProviders
        }

    @Provides
    @Singleton
    fun provideTransactionRunner(
        appDatabase: AppDatabase
    ): net.asksakis.massdroidv2.data.database.TransactionRunner =
        net.asksakis.massdroidv2.data.database.RoomTransactionRunner(appDatabase)

    @Provides
    @Singleton
    fun providePlayerRepository(
        wsClient: MaWebSocketClient,
        imageResolver: net.asksakis.massdroidv2.data.image.ImageUrlResolver,
        json: Json,
        playHistoryRepository: PlayHistoryRepository,
        settingsRepository: SettingsRepository,
        smartListeningRepository: SmartListeningRepository,
        musicBrainzGenreResolver: MusicBrainzGenreResolver,
        sessionEventBus: net.asksakis.massdroidv2.data.websocket.SessionEventBus,
        queueItemsCoordinator: QueueItemsCoordinator,
    ): PlayerRepository = PlayerRepositoryImpl(
        wsClient = wsClient,
        imageResolver = imageResolver,
        json = json,
        playHistoryRepository = playHistoryRepository,
        settingsRepository = settingsRepository,
        smartListeningRepository = smartListeningRepository,
        musicBrainzGenreResolver = musicBrainzGenreResolver,
        sessionEventBus = sessionEventBus,
        queueItemsCoordinator = queueItemsCoordinator,
    )

    @Provides
    @Singleton
    fun provideMusicRepository(
        wsClient: MaWebSocketClient,
        imageResolver: net.asksakis.massdroidv2.data.image.ImageUrlResolver,
        json: Json,
        playerRepository: dagger.Lazy<PlayerRepository>
    ): MusicRepository = MusicRepositoryImpl(wsClient, imageResolver, json, playerRepository)

    @Provides
    @Singleton
    fun provideSmartPlaylistRepository(
        wsClient: MaWebSocketClient,
        providerManifestCache: ProviderManifestCache
    ): SmartPlaylistRepository = SmartPlaylistRepositoryImpl(wsClient, providerManifestCache)

    @Provides
    @Singleton
    fun providePartyRepository(
        wsClient: MaWebSocketClient,
        providerManifestCache: ProviderManifestCache
    ): PartyRepository = PartyRepositoryImpl(wsClient, providerManifestCache)

    @Provides
    @Singleton
    fun provideHomeRowSettingsRepository(
        wsClient: MaWebSocketClient
    ): net.asksakis.massdroidv2.domain.repository.HomeRowSettingsRepository =
        net.asksakis.massdroidv2.data.repository.HomeRowSettingsRepositoryImpl(wsClient)

    @Provides
    @Singleton
    fun provideMaAuthRepository(
        probe: MaAuthProbe,
        wsClient: MaWebSocketClient,
        settingsRepository: SettingsRepository,
        callbackBus: OAuthCallbackBus,
        discoverCache: net.asksakis.massdroidv2.data.cache.DiscoverCache,
        sessionEventBus: net.asksakis.massdroidv2.data.websocket.SessionEventBus
    ): MaAuthRepository = MaAuthRepositoryImpl(
        probe, wsClient, settingsRepository, callbackBus, discoverCache, sessionEventBus
    )
}
