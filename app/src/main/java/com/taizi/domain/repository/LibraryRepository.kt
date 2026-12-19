package com.taizi.domain.repository

import com.taizi.domain.model.*
import com.taizi.domain.model.LibraryChange
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface LibraryRepository {
    fun getLibrary(): StateFlow<Library>
    suspend fun loadCachedLibraryIfAvailable()
    suspend fun scanLibrary(
        romRoot: String,
        force: Boolean = false,
        onProgress: ((gameName: String, systemName: String, count: Int, total: Int) -> Unit)? = null
    ): Result<Library>
    suspend fun refreshSystem(systemId: String): Result<Library>
    suspend fun launchGame(game: Game): Result<Unit>
    suspend fun updateGamePlayStats(gamePath: String, playCount: Int, lastPlayed: Long): Result<Unit>
    suspend fun updateGameFavorite(gamePath: String, favorite: Boolean): Result<Unit>
    suspend fun updateGame(originalPath: String, systemId: String, updated: Game): Result<Game>
    suspend fun scrapeSingleGame(game: Game): Result<Game?>
    suspend fun getEmulatorConfig(systemId: String): EmulatorConfig?
    suspend fun setEmulatorConfig(systemId: String, config: EmulatorConfig)
    suspend fun resetEmulatorConfig(systemId: String): EmulatorConfig?
    suspend fun getPlayersForSystem(systemId: String): List<EmulatorConfig>
    suspend fun addCustomPlayer(systemId: String, config: EmulatorConfig)
    suspend fun removeCustomPlayer(systemId: String, config: EmulatorConfig)
    suspend fun getInstalledApps(): List<InstalledApp>
    suspend fun auditPlayers(): List<PlayerIssue>
    suspend fun repairPlayers(systemIds: List<String>): Int
    suspend fun getCustomMappings(): Map<String, String>
    suspend fun saveCustomMappings(mappings: Map<String, String>)
    suspend fun getBiosStatus(systemId: String): BiosStatus
    suspend fun getNowPlayingSystems(): Set<String>
    suspend fun setNowPlayingEnabled(systemId: String, enabled: Boolean)
    suspend fun getSystemsLayout(): LibraryLayout
    suspend fun setSystemsLayout(layout: LibraryLayout)
    suspend fun getGamesLayout(): LibraryLayout
    suspend fun setGamesLayout(layout: LibraryLayout)
    suspend fun findSystemForFolder(folderName: String): System?
    suspend fun clearCache()
    suspend fun setScraperCredentials(username: String, password: String)
    suspend fun scrapeSystem(
        systemId: String,
        onProgress: ((gameName: String, current: Int, total: Int) -> Unit)? = null
    ): Result<Int>
    suspend fun scrapeAll(
        onProgress: ((gameName: String, systemName: String, current: Int, total: Int) -> Unit)? = null
    ): Result<Int>
    fun startFileObserver(romRoot: String, onChange: (LibraryChange) -> Unit)
    fun stopFileObserver()
}
