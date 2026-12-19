package com.taizi.ui.screens

import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.map
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.taizi.data.scraper.BoxArtScrapeService
import com.taizi.data.scraper.ScrapeStatus
import com.taizi.data.update.UpdateCheckResult
import com.taizi.data.update.UpdateDownloadState
import com.taizi.data.update.UpdateManager
import com.taizi.domain.model.*
import com.taizi.domain.model.LibraryChange
import com.taizi.domain.repository.LibraryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ScanProgress(
    val gameName: String = "",
    val systemName: String = "",
    val count: Int = 0,
    val total: Int = 0
)

/**
 * Snapshot of the game handed to the emulator, shown by the Now Playing screen.
 */
data class NowPlaying(
    val game: Game,
    val systemId: String,
    val systemName: String,
    val emulatorLabel: String,
    val startedAt: Long
)

sealed class MainUiState {
    object Loading : MainUiState()
    object Initial : MainUiState()
    object Scanning : MainUiState()
    data class LibraryLoaded(val library: Library) : MainUiState()
    data class Error(val message: String) : MainUiState()
}

@HiltViewModel
class MainViewModel @Inject constructor(
    private val repository: LibraryRepository,
    private val updateManager: UpdateManager,
    @ApplicationContext private val appContext: Context
) : ViewModel() {

    private val _uiState = MutableStateFlow<MainUiState>(MainUiState.Loading)
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _currentScreen = MutableStateFlow<Screen>(Screen.SystemList)
    val currentScreen: StateFlow<Screen> = _currentScreen.asStateFlow()

    private var systemPagerPage: Int = 0
    fun getSystemPagerPage(): Int = systemPagerPage
    fun setSystemPagerPage(page: Int) { systemPagerPage = page }

    private val gameListScroll = mutableMapOf<String, Pair<Int, Int>>()
    fun getGameListScroll(systemId: String): Pair<Int, Int> =
        gameListScroll[systemId] ?: (0 to 0)
    fun setGameListScroll(systemId: String, index: Int, offset: Int) {
        gameListScroll[systemId] = index to offset
    }

    private var searchScroll: Pair<Int, Int> = 0 to 0
    fun getSearchScroll(): Pair<Int, Int> = searchScroll
    fun setSearchScroll(index: Int, offset: Int) { searchScroll = index to offset }

    private var appDrawerScroll: Pair<Int, Int> = 0 to 0
    fun getAppDrawerScroll(): Pair<Int, Int> = appDrawerScroll
    fun setAppDrawerScroll(index: Int, offset: Int) { appDrawerScroll = index to offset }

    private var settingsScroll: Pair<Int, Int> = 0 to 0
    fun getSettingsScroll(): Pair<Int, Int> = settingsScroll
    fun setSettingsScroll(index: Int, offset: Int) { settingsScroll = index to offset }

    private val _scanProgress = MutableStateFlow(ScanProgress())
    val scanProgress: StateFlow<ScanProgress> = _scanProgress.asStateFlow()

    /** A user-requested rescan running over an already-loaded library. */
    private val _resyncing = MutableStateFlow(false)
    val resyncing: StateFlow<Boolean> = _resyncing.asStateFlow()

    /** Short-lived outcome line for the sync toast ("Library updated · 812 games"). */
    private val _syncMessage = MutableStateFlow<String?>(null)
    val syncMessage: StateFlow<String?> = _syncMessage.asStateFlow()

    private val _nowPlayingSystems = MutableStateFlow<Set<String>>(emptySet())
    val nowPlayingSystems: StateFlow<Set<String>> = _nowPlayingSystems.asStateFlow()

    // Systems default to the carousel; games have no carousel, so grid.
    private val _systemsLayout = MutableStateFlow(LibraryLayout.CAROUSEL)
    val systemsLayout: StateFlow<LibraryLayout> = _systemsLayout.asStateFlow()

    private val _gamesLayout = MutableStateFlow(LibraryLayout.GRID)
    val gamesLayout: StateFlow<LibraryLayout> = _gamesLayout.asStateFlow()

    /** Library stats for the bottom-screen dashboard (Retroid Pocket Duo). */
    val bottomUiData: StateFlow<BottomUiData> = _uiState.map { state ->
        when (state) {
            is MainUiState.LibraryLoaded -> {
                val lib = state.library
                BottomUiData(
                    systemsCount = lib.systems.size,
                    totalGames = lib.gamesBySystem.values.sumOf { it.size },
                    favoritesCount = lib.gamesBySystem.values.sumOf { games -> games.count { it.favorite } },
                    isLibraryLoaded = true
                )
            }
            MainUiState.Scanning -> BottomUiData(isScanning = true)
            else -> BottomUiData()
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BottomUiData())

    // Retroid Pocket Duo: the guard lives on the bottom panel, not over the launcher.
    private val _guardOnBottomPanel = MutableStateFlow(false)
    val guardOnBottomPanel: StateFlow<Boolean> = _guardOnBottomPanel.asStateFlow()
    fun setGuardOnBottomPanel(value: Boolean) { _guardOnBottomPanel.value = value }

    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

    private val _playersForSystem = MutableStateFlow<List<EmulatorConfig>>(emptyList())
    val playersForSystem: StateFlow<List<EmulatorConfig>> = _playersForSystem.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledApp>>(emptyList())
    val installedApps: StateFlow<List<InstalledApp>> = _installedApps.asStateFlow()

    /** Every platform whose player is missing, for the inline warnings. */
    private val _playerIssues = MutableStateFlow<List<PlayerIssue>>(emptyList())
    val playerIssues: StateFlow<List<PlayerIssue>> = _playerIssues.asStateFlow()

    /** The subset worth interrupting the user about, minus anything dismissed. */
    private val _playerPrompt = MutableStateFlow<List<PlayerIssue>>(emptyList())
    val playerPrompt: StateFlow<List<PlayerIssue>> = _playerPrompt.asStateFlow()

    /** A launch failure that isn't about a missing player. */
    private val _playerAlert = MutableStateFlow<String?>(null)
    val playerAlert: StateFlow<String?> = _playerAlert.asStateFlow()

    // "Not now" only silences the platforms the user saw. A different platform
    // breaking later, or the same one breaking a different way, prompts again.
    private val dismissedIssues = mutableSetOf<String>()

    private val _updateDownloadState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val updateDownloadState: StateFlow<UpdateDownloadState> = _updateDownloadState.asStateFlow()

    private val _updateCheckResult = MutableStateFlow<UpdateCheckResult?>(null)
    val updateCheckResult: StateFlow<UpdateCheckResult?> = _updateCheckResult.asStateFlow()

    private var scanJob: Job? = null
    private var fileObserverJob: Job? = null
    private var scrapeCollectionJob: Job? = null
    private var updateJob: Job? = null
    private var syncMessageJob: Job? = null

    init {
        viewModelScope.launch {
            _nowPlayingSystems.value = repository.getNowPlayingSystems()
        }
        viewModelScope.launch {
            _systemsLayout.value = repository.getSystemsLayout()
            _gamesLayout.value = repository.getGamesLayout()
        }
        viewModelScope.launch {
            repository.loadCachedLibraryIfAvailable()
            val cached = repository.getLibrary().value
            if (cached.romRoot.isNotEmpty()) {
                _uiState.value = MainUiState.LibraryLoaded(cached)
                startFileObserver(cached.romRoot)
                refreshPlayerIssues()
            } else {
                _uiState.value = MainUiState.Initial
            }
        }
        viewModelScope.launch {
            repository.getLibrary().collect { lib ->
                if (lib.romRoot.isNotEmpty() && _uiState.value is MainUiState.LibraryLoaded) {
                    _uiState.value = MainUiState.LibraryLoaded(lib)
                }
            }
        }
    }

    fun setScreen(screen: Screen) {
        _currentScreen.value = screen
    }

    fun navigateToSystem(systemId: String) {
        _currentScreen.value = Screen.GameList(systemId)
    }

    fun navigateBack() {
        _currentScreen.value = Screen.SystemList
    }

    /**
     * [resync] marks a rescan the user asked for: it shows progress in the sync
     * toast and scrapes artwork for anything new once the scan lands.
     */
    fun triggerFullScan(romRoot: String? = null, resync: Boolean = false) {
        // A file-change rescan can replace a resync mid-run. It inherits the
        // toast and the follow-up scrape so the user's request isn't dropped.
        val isResync = resync || (scanJob?.isActive == true && _resyncing.value)
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            val hadLibrary = _uiState.value is MainUiState.LibraryLoaded
            val currentRoot = repository.getLibrary().value.romRoot
            val isNewRoot = romRoot != null && romRoot != currentRoot
            if (!hadLibrary || isNewRoot) _uiState.value = MainUiState.Scanning

            val root = romRoot ?: currentRoot
            if (root.isEmpty()) {
                _resyncing.value = false
                if (!hadLibrary || isNewRoot) _uiState.value = MainUiState.Error("No ROM root configured")
                return@launch
            }

            // The full-screen scanner already covers a first scan.
            val showToast = isResync && hadLibrary && !isNewRoot
            _resyncing.value = showToast
            _scanProgress.value = ScanProgress()
            val result = repository.scanLibrary(root, force = true) { gameName, systemName, count, total ->
                _scanProgress.value = ScanProgress(gameName, systemName, count, total)
            }
            _resyncing.value = false
            result.fold(
                onSuccess = { library ->
                    _uiState.value = MainUiState.LibraryLoaded(library)
                    startFileObserver(library.romRoot)
                    if (isResync) {
                        val summary = "Library updated · ${library.allGames.size} games"
                        if (showToast) showSyncMessage(summary)
                        scrapeAll(summary.takeIf { showToast })
                    }
                },
                onFailure = { error ->
                    android.util.Log.e("Taizi", "Scan failed: ${error.message}", error)
                    if (!hadLibrary || isNewRoot) _uiState.value = MainUiState.Error(error.message ?: "Scan failed")
                    if (showToast) showSyncMessage("Rescan failed: ${error.message ?: "unknown error"}")
                }
            )
        }
    }

    private fun showSyncMessage(message: String) {
        syncMessageJob?.cancel()
        _syncMessage.value = message
        syncMessageJob = viewModelScope.launch {
            delay(3500)
            _syncMessage.value = null
        }
    }

    private fun startFileObserver(romRoot: String) {
        fileObserverJob?.cancel()
        repository.startFileObserver(romRoot) { change ->
            viewModelScope.launch {
                delay(500)
                triggerFullScan(romRoot)
            }
        }
    }

    fun launchGame(game: Game) {
        viewModelScope.launch {
            val result = repository.launchGame(game)
            if (result.isFailure) {
                // A dead player is the overwhelmingly likely cause, and it's
                // fixable, so offer the fallback right here instead of letting
                // the tap do nothing. Anything else gets stated plainly.
                val issue = repository.auditPlayers().find { it.systemId == game.systemId }
                if (issue != null) {
                    dismissedIssues -= issue.key
                    refreshPlayerIssues()
                } else {
                    _playerAlert.value = result.exceptionOrNull()?.message
                        ?: "Couldn't launch this game"
                }
                return@launch
            }
            if (game.systemId in _nowPlayingSystems.value) {
                val system = getSystemById(game.systemId)
                _nowPlaying.value = NowPlaying(
                    game = game,
                    systemId = game.systemId,
                    systemName = system?.name ?: game.systemId,
                    emulatorLabel = system?.emulatorType.orEmpty(),
                    startedAt = java.lang.System.currentTimeMillis()
                )
            }
        }
    }

    fun setNowPlayingEnabled(systemId: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.setNowPlayingEnabled(systemId, enabled)
            _nowPlayingSystems.value = repository.getNowPlayingSystems()
        }
    }

    fun setSystemsLayout(layout: LibraryLayout) {
        _systemsLayout.value = layout
        viewModelScope.launch { repository.setSystemsLayout(layout) }
    }

    fun setGamesLayout(layout: LibraryLayout) {
        _gamesLayout.value = layout
        viewModelScope.launch { repository.setGamesLayout(layout) }
    }

    fun dismissNowPlaying() {
        _nowPlaying.value = null
    }

    /**
     * Re-checks every platform's player. Called on resume because emulators are
     * uninstalled outside the app, and Taizi is the home screen it returns to.
     */
    fun auditPlayers() {
        viewModelScope.launch { refreshPlayerIssues() }
    }

    private suspend fun refreshPlayerIssues() {
        val issues = repository.auditPlayers()
        _playerIssues.value = issues
        // Drop stale dismissals so a platform that's fixed and breaks again
        // can still prompt.
        dismissedIssues.retainAll(issues.map { it.key }.toSet())
        _playerPrompt.value = issues.filter { it.key !in dismissedIssues }
    }

    /** Switches every prompted platform that has one to its best available player. */
    fun repairPlayers() {
        val issues = _playerPrompt.value
        if (issues.isEmpty()) return
        viewModelScope.launch {
            repository.repairPlayers(issues.filter { it.replacement != null }.map { it.systemId })
            _playerPrompt.value = emptyList()
            refreshPlayerIssues()
        }
    }

    fun dismissPlayerPrompt() {
        dismissedIssues += _playerPrompt.value.map { it.key }
        _playerPrompt.value = emptyList()
    }

    fun dismissPlayerAlert() {
        _playerAlert.value = null
    }

    fun refreshPlayersFor(systemId: String) {
        _playersForSystem.value = emptyList()
        viewModelScope.launch {
            _playersForSystem.value = repository.getPlayersForSystem(systemId)
        }
    }

    fun setSystemPlayer(systemId: String, config: EmulatorConfig) {
        viewModelScope.launch {
            repository.setEmulatorConfig(systemId, config)
            refreshPlayerIssues()
        }
    }

    fun resetSystemPlayer(systemId: String) {
        viewModelScope.launch {
            repository.resetEmulatorConfig(systemId)
            refreshPlayerIssues()
        }
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            _installedApps.value = repository.getInstalledApps()
        }
    }

    fun addCustomPlayer(systemId: String, config: EmulatorConfig, selectImmediately: Boolean = true) {
        viewModelScope.launch {
            repository.addCustomPlayer(systemId, config)
            if (selectImmediately) {
                repository.setEmulatorConfig(systemId, config.copy(isCustom = true))
            }
            _playersForSystem.value = repository.getPlayersForSystem(systemId)
            refreshPlayerIssues()
        }
    }

    fun removeCustomPlayer(systemId: String, config: EmulatorConfig) {
        viewModelScope.launch {
            repository.removeCustomPlayer(systemId, config)
            _playersForSystem.value = repository.getPlayersForSystem(systemId)
            refreshPlayerIssues()
        }
    }

    fun toggleFavorite(gamePath: String, favorite: Boolean) {
        viewModelScope.launch {
            repository.updateGameFavorite(gamePath, favorite)
        }
    }

    fun updateGame(
        originalPath: String,
        systemId: String,
        updated: Game,
        onComplete: (Result<Game>) -> Unit = {}
    ) {
        viewModelScope.launch {
            val result = repository.updateGame(originalPath, systemId, updated)
            onComplete(result)
        }
    }

    fun scrapeSingleGame(
        game: Game,
        onComplete: (Result<Game?>) -> Unit
    ) {
        viewModelScope.launch {
            val result = repository.scrapeSingleGame(game)
            onComplete(result)
        }
    }

    fun getSystemById(systemId: String): System? {
        if (systemId == FAVORITES_SYSTEM_ID) return buildFavoritesSystem(repository.getLibrary().value)
        return repository.getLibrary().value.systems.find { system: System -> system.id == systemId }
    }

    fun getGamesForSystem(systemId: String): List<Game> {
        if (systemId == FAVORITES_SYSTEM_ID) {
            return repository.getLibrary().value.gamesBySystem.values.flatten().filter { it.favorite }
        }
        return repository.getLibrary().value.gamesBySystem[systemId] ?: emptyList()
    }

    fun getAllGames(): List<Game> {
        return repository.getLibrary().value.gamesBySystem.values.flatten()
    }

    fun systemsForDisplay(library: Library): List<System> {
        val fav = buildFavoritesSystem(library) ?: return library.systems
        return listOf(fav) + library.systems
    }

    private fun buildFavoritesSystem(library: Library): System? {
        val count = library.gamesBySystem.values.sumOf { games -> games.count { it.favorite } }
        if (count == 0) return null
        return System(
            id = FAVORITES_SYSTEM_ID,
            name = "Favorites",
            path = "",
            romCount = count,
            emulatorType = "",
            emulatorPackage = null,
            core = null,
            lastScanned = 0L
        )
    }

    companion object {
        const val FAVORITES_SYSTEM_ID = "__favorites__"
    }

    val scrapeStatus: StateFlow<ScrapeStatus> = BoxArtScrapeService.status

    /** [summary] is repeated when the scrape ends, since its progress hides the original. */
    fun scrapeAll(summary: String? = null) {
        BoxArtScrapeService.start(appContext)
        scrapeCollectionJob?.cancel()
        scrapeCollectionJob = viewModelScope.launch {
            var wasRunning = false
            scrapeStatus.collect { status ->
                if (wasRunning && !status.isRunning) {
                    val artwork = when {
                        status.scraped == 0 -> null
                        summary == null -> "Added artwork for ${status.scraped} games"
                        else -> "${status.scraped} new cover${if (status.scraped == 1) "" else "s"}"
                    }
                    listOfNotNull(summary, artwork).joinToString(" · ").ifEmpty { null }?.let(::showSyncMessage)
                }
                wasRunning = status.isRunning
                if (!status.isRunning && status.current > 0) {
                    val lib = repository.getLibrary().value
                    if (lib.romRoot.isNotEmpty()) {
                        _uiState.value = MainUiState.LibraryLoaded(lib)
                    }
                }
            }
        }
    }

    fun cancelScrape() {
        BoxArtScrapeService.stop(appContext)
        scrapeCollectionJob?.cancel()
        scrapeCollectionJob = null
    }

    fun setScraperCredentials(username: String, password: String) {
        viewModelScope.launch {
            repository.setScraperCredentials(username, password)
        }
    }

    fun checkForUpdates() {
        updateJob?.cancel()
        _updateDownloadState.value = UpdateDownloadState.Checking
        updateJob = viewModelScope.launch {
            val result = updateManager.checkForUpdates()
            _updateCheckResult.value = result
            _updateDownloadState.value = if (result.isUpdateAvailable && result.error == null) {
                UpdateDownloadState.Idle
            } else if (result.error != null) {
                UpdateDownloadState.Error(result.error)
            } else {
                UpdateDownloadState.Idle
            }
        }
    }

    fun downloadUpdate() {
        val url = _updateCheckResult.value?.downloadUrl ?: return
        updateJob?.cancel()
        _updateDownloadState.value = UpdateDownloadState.Downloading(0)
        updateJob = viewModelScope.launch {
            val file = updateManager.downloadUpdate(url) { progress ->
                _updateDownloadState.value = UpdateDownloadState.Downloading(progress)
            }
            if (file != null) {
                _updateDownloadState.value = UpdateDownloadState.Ready(file)
            } else {
                _updateDownloadState.value = UpdateDownloadState.Error("Download failed")
            }
        }
    }

    fun installUpdate(file: java.io.File) {
        updateManager.installApk(file)
    }

    fun canRequestInstallPackages(): Boolean {
        return updateManager.canRequestInstallPackages()
    }

    fun getInstallPermissionIntent() = updateManager.getInstallPermissionIntent()

    fun resetUpdateState() {
        _updateDownloadState.value = UpdateDownloadState.Idle
        _updateCheckResult.value = null
        updateJob?.cancel()
        updateJob = null
    }

    fun clearCache() {
        scanJob?.cancel()
        fileObserverJob?.cancel()
        repository.stopFileObserver()
        viewModelScope.launch {
            repository.clearCache()
            _uiState.value = MainUiState.Initial
        }
    }

    override fun onCleared() {
        super.onCleared()
        scanJob?.cancel()
        fileObserverJob?.cancel()
        scrapeCollectionJob?.cancel()
        repository.stopFileObserver()
    }
}

/** Identity of an issue for dismissal: the platform plus what broke. */
private val PlayerIssue.key: String get() = "$systemId:${missingPackage.orEmpty()}"

sealed class Screen {
    object SystemList : Screen()
    data class GameList(val systemId: String) : Screen()
    object Settings : Screen()
    object AppDrawer : Screen()
    object Search : Screen()
    object SystemManager : Screen()
    object EmulatorManager : Screen()
    object Scraper : Screen()
    object BiosStatus : Screen()
}
