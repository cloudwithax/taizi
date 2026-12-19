package com.taizi.data.repository

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.util.Log
import androidx.core.content.FileProvider
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.taizi.data.local.BoxArtDao
import com.taizi.data.local.BoxArtEntry
import com.taizi.data.local.LocalDataSource
import com.taizi.data.scraper.ScreenScraperService
import com.taizi.data.scraper.ScrapedGame
import com.taizi.data.scraper.ScraperCredentials
import com.taizi.domain.model.*
import com.taizi.domain.repository.LibraryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.Path.Companion.toPath
import okio.openZip
import java.io.File
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * Repository implementation for Library management
 * Implements Rocknix-style "one folder = one system" scanning
 */
class LibraryRepositoryImpl(
    private val context: Context,
    private val localDataSource: LocalDataSource,
    private val boxArtDao: BoxArtDao
) : LibraryRepository {

    private val gson = Gson()
    private val _library = MutableStateFlow(Library.EMPTY)

    private var internalFileObserver: FileObserver? = null
    private val systemFileObservers = mutableListOf<FileObserver>()
    private var observationJob: Job? = null
    private val systemDefinitions: Map<String, SystemDefinition> by lazy {
        builtInSystemDefinitions()
    }

    // Concurrency limiter to avoid overloading disk
    private val scanSemaphore = Semaphore(4) // Max 4 concurrent system scans
    private val scraperService = ScreenScraperService(context)

    // FileObserver mask for ROM folders. Deliberately excludes access/open
    // events so scanning a folder doesn't retrigger a scan.
    private val fileWatchMask = FileObserver.CREATE or FileObserver.DELETE or
            FileObserver.MOVED_TO or FileObserver.MOVED_FROM or
            FileObserver.MODIFY or FileObserver.CLOSE_WRITE

    init {
        // Nothing auto-started; ViewModel will trigger cache loading
    }

    override fun getLibrary(): StateFlow<Library> = _library

    /**
     * Load cached library from DataStore if available
     */
    override suspend fun loadCachedLibraryIfAvailable() {
        val cached = withContext(Dispatchers.IO) {
            localDataSource.getLibraryCache()
        }
        if (cached != null && cached.romRoot.isNotEmpty()) {
            _library.value = cached
        }
    }

    override suspend fun scanLibrary(
        romRoot: String,
        force: Boolean,
        onProgress: ((gameName: String, systemName: String, count: Int, total: Int) -> Unit)?
    ): Result<Library> {
        return withContext(Dispatchers.IO) {
            try {
                val rootFile = File(romRoot)
                if (!rootFile.exists() || !rootFile.isDirectory) {
                    return@withContext Result.failure(Exception("ROM root does not exist or is not a directory"))
                }

                // Load custom mappings from settings
                val customMappings = localDataSource.getCustomMappings()

                // Get immediate subdirectories (one folder = one system)
                val systemFolders = rootFile.listFiles { file -> file.isDirectory }?.toList()
                    ?: emptyList()

                // Detect BIOS folder and exclude from game scanning
                val biosFolder: File? = systemFolders.find { it.name.equals("bios", true) }
                // Libraries are sometimes grouped one level deeper by maker
                // (roms/Sony/PS1, roms/Nintendo/SNES). An unrecognised folder
                // whose subfolders are systems stands in for those subfolders.
                val gameFolders: List<File> = (systemFolders - setOfNotNull(biosFolder)).flatMap { folder ->
                    if (matchSystemId(folder.name, customMappings) != null) return@flatMap listOf(folder)
                    folder.listFiles { f -> f.isDirectory }
                        ?.filter { matchSystemId(it.name, customMappings) != null }
                        ?.takeIf { it.isNotEmpty() }
                        ?: listOf(folder)
                }

                // Scan each system folder in parallel (limited concurrency)
                val rawSystems = coroutineScope {
                    gameFolders.map { folder: File ->
                        async(Dispatchers.IO) {
                            scanSemaphore.acquire()
                            try {
                                scanSystemFolder(folder, customMappings)
                            } finally {
                                scanSemaphore.release()
                            }
                        }
                    }.awaitAll().filterNotNull()
                }

                // Multiple SD folders can map to the same system id (HBMAME, arcade,
                // mame-mame4all -> "mame"; cps, cps1 -> "cps1"). Group by id, keep
                // one canonical System per id, and track every source folder so we
                // can merge ROM files across all of them.
                val foldersById: Map<String, List<File>> = rawSystems
                    .groupBy { it.id }
                    .mapValues { (_, group) -> group.map { File(it.path) } }
                val systems: List<System> = rawSystems
                    .groupBy { it.id }
                    .map { (_, group) -> group.maxBy { it.romCount } }

                // Scan BIOS folder if exists
                val biosStatus = if (biosFolder != null) {
                    scanBiosFolder(biosFolder, systems)
                } else {
                    emptyMap()
                }

                // Single streaming pass: walk each system's folders and report every
                // ROM as it's discovered so the UI sees each filename live. No
                // pre-count means total is 0 until the scan finishes. The count
                // includes tracks that buildGames later folds into their sheet.
                var scannedCount = 0
                val gamesBySystem = mutableMapOf<String, List<Game>>()
                for (system in systems) {
                    ensureActive()
                    val seen = hashSetOf<String>()
                    val candidates = mutableListOf<RomCandidate>()
                    val folders = foldersById[system.id] ?: listOf(File(system.path))
                    for (folder in folders) {
                        walkGames(folder, system.id) { candidate ->
                            if (seen.add(candidate.file.absolutePath)) {
                                scannedCount++
                                onProgress?.invoke(cleanGameName(candidate.title), system.name, scannedCount, 0)
                                candidates.add(candidate)
                            }
                        }
                    }
                    gamesBySystem[system.id] = buildGames(candidates, system.id)
                        .sortedBy { it.name.lowercase() }
                }
                // Final emit so the UI lands on "N / N ROMs"
                val gameCount = gamesBySystem.values.sumOf { it.size }
                onProgress?.invoke("", "", gameCount, gameCount)

                boxArtDao.deleteNonGameMatches()

                // Restore manual path overrides, then scraped/edited names, art
                // paths and metadata from the database. Applying path overrides
                // first ensures edited metadata keyed by the custom path is found.
                val pathOverrides = localDataSource.getGamePathOverrides()
                val allArt = boxArtDao.getAll().associateBy { it.romPath }
                for ((systemId, games) in gamesBySystem) {
                    gamesBySystem[systemId] = applyOverridesAndMetadata(games, pathOverrides, allArt)
                }

                // Only surface systems that actually have ROMs on disk, and make
                // sure romCount reflects the merged total (not the single folder
                // that scanSystemFolder happened to pick first).
                val overrides = localDataSource.getEmulatorOverrides()
                val populatedSystems = systems
                    .filter { (gamesBySystem[it.id]?.size ?: 0) > 0 }
                    .map { sys ->
                        val merged = sys.copy(romCount = gamesBySystem[sys.id]?.size ?: 0)
                        overrides[merged.id]?.let { o ->
                            merged.copy(
                                emulatorType = o.packageName?.let { installedLabel(it) } ?: o.type,
                                emulatorPackage = o.packageName,
                                core = o.core
                            )
                        } ?: merged
                    }
                val populatedGames = gamesBySystem.filterKeys { id ->
                    populatedSystems.any { it.id == id }
                }

                val library = Library(
                    systems = populatedSystems,
                    gamesBySystem = populatedGames,
                    biosStatus = biosStatus,
                    lastScanned = java.lang.System.currentTimeMillis(),
                    romRoot = romRoot,
                    unmappedSystems = populatedSystems.filter { it.isCustom && it.mappedFrom != null }
                        .map { it.mappedFrom!! }
                )

                // Update state and cache
                _library.value = library
                localDataSource.saveLibraryCache(library)

                Result.success(library)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    private fun scanSystemFolder(
        folder: File,
        customMappings: Map<String, String>
    ): System? {
        val folderName = folder.name.lowercase().replace("_", " ").trim()

        // Try to find matching system definition
        val systemDef = findSystemDefinition(folder.name)

        val (systemId, systemName) = if (systemDef != null) {
            systemDef.id to systemDef.name
        } else {
            // Check custom mappings
            val mappedId = customMappings[folderName]
            if (mappedId != null) {
                val def = systemDefinitions[mappedId]
                if (def != null) mappedId to def.name else mappedId to folderName
            } else {
                // Unknown system - create placeholder
                return System(
                    id = "custom_${folderName}",
                    name = "Custom: ${folder.name}",
                    path = folder.absolutePath,
                    romCount = 0,
                    emulatorType = "",
                    emulatorPackage = null,
                    core = null,
                    lastScanned = 0L,
                    isCustom = true,
                    mappedFrom = folder.name
                )
            }
        }

        val def = systemDefinitions[systemId] ?: return null

        // Count ROM files (quick check, no full scan yet)
        val romExts = def.extensions.map { it.lowercase() }.toSet()
        val fileCount = countFilesWithExtension(folder, systemId, romExts, maxDepth = 2)

        // Provide default emulator config
        val defaultEmulator = getDefaultEmulatorConfig(def)

        return System(
            id = systemId,
            name = systemName,
            path = folder.absolutePath,
            romCount = fileCount,
            emulatorType = defaultEmulator.type,
            emulatorPackage = defaultEmulator.packageName,
            core = defaultEmulator.core,
            lastScanned = java.lang.System.currentTimeMillis()
        )
    }

    /**
     * The definition whose folder names match [name], ignoring case and
     * punctuation ("PlayStation 2", "sega-cd"). No-Intro / Redump style names
     * ("Sony - PlayStation") fall back to the part after the last " - ".
     */
    private fun findSystemDefinition(name: String): SystemDefinition? {
        fun normalize(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        fun find(n: String) = normalize(n).takeIf { it.isNotEmpty() }?.let { key ->
            systemDefinitions.values.firstOrNull { def -> def.folderNames.any { normalize(it) == key } }
        }
        return find(name) ?: name.substringAfterLast(" - ", "").takeIf { it.isNotBlank() }?.let(::find)
    }

    private fun matchSystemId(name: String, customMappings: Map<String, String>): String? =
        findSystemDefinition(name)?.id
            ?: customMappings[name.lowercase().replace("_", " ").trim()]

    private fun isSkippableDir(name: String): Boolean {
        val lower = name.lowercase()
        return lower in SKIP_DIRS || lower.startsWith(".") || isAddonDirectory(name)
    }

    private fun isRomFile(file: File, systemId: String, validExtensions: Set<String>): Boolean {
        val name = file.name
        if (name.startsWith(".") || name.startsWith("_")) return false
        if (name.lowercase() in SKIP_FILES) return false
        if (isNonBootableAddonFile(name, systemId)) return false
        val ext = ".${file.extension.lowercase()}"
        if (ext in validExtensions) return true
        if (ext !in ARCHIVE_EXTENSIONS) return false
        // For .zip, peek central directory and verify an inner entry matches the
        // system's native formats. For .7z/.rar we can't cheaply peek, so trust
        // the folder.
        return if (ext == ".zip") zipContainsRomFor(file, validExtensions)
        else true
    }

    private fun zipContainsRomFor(file: File, validExtensions: Set<String>): Boolean {
        return try {
            val zipFs = FileSystem.SYSTEM.openZip(file.toOkioPath())
            zipFs.listRecursively("/".toPath()).any { entry ->
                val entryName = entry.name
                if (entryName.startsWith(".") || entryName.startsWith("_")) return@any false
                val dot = entryName.lastIndexOf('.')
                if (dot < 0) return@any false
                val entryExt = entryName.substring(dot).lowercase()
                entryExt in validExtensions
            }
        } catch (_: Exception) {
            // Corrupt or unreadable zip — don't surface it.
            false
        }
    }

    private fun countFilesWithExtension(
        folder: File,
        systemId: String,
        extensions: Set<String>,
        maxDepth: Int = 2
    ): Int {
        var count = 0
        fun scan(dir: File, depth: Int) {
            if (depth > maxDepth) return
            dir.listFiles()?.forEach { file ->
                if (file.isDirectory) {
                    if (isSkippableDir(file.name)) return@forEach
                    scan(file, depth + 1)
                } else if (isRomFile(file, systemId, extensions)) {
                    count++
                }
            }
        }
        scan(folder, 1)
        return count
    }

    /**
     * Walks a system folder and reports every game in it: ROM files at any
     * depth (players sort into A-Z, genre or per-game folders), plus folders
     * that are a game in their own right. Game folders aren't descended into,
     * so the loose files inside a PS3 or DOS install don't show up as games.
     */
    private inline fun walkGames(root: File, systemId: String, onGame: (RomCandidate) -> Unit) {
        if (!root.exists()) return
        val def = systemDefinitions[systemId] ?: return
        val validExtensions = def.extensions.map { it.lowercase() }.toSet()

        val stack = ArrayDeque<Pair<File, Int>>()
        stack.addLast(root to 1)
        while (stack.isNotEmpty()) {
            val (dir, depth) = stack.removeLast()
            dir.listFiles()?.forEach { file ->
                if (file.isDirectory) {
                    if (isSkippableDir(file.name)) return@forEach
                    val folderGame = folderGame(file, systemId, validExtensions)
                    if (folderGame != null) onGame(folderGame)
                    else if (depth < MAX_SCAN_DEPTH) stack.addLast(file to depth + 1)
                } else if (isRomFile(file, systemId, validExtensions)) {
                    onGame(RomCandidate(file, titleFor(file, root)))
                }
            }
        }
    }

    /** [dir] as a single game, or null when it's just a folder to look inside. */
    private fun folderGame(dir: File, systemId: String, validExtensions: Set<String>): RomCandidate? {
        // ES-DE convention: a folder named like a ROM ("Demon's Souls.ps3",
        // "Doom.dos") is one game. Launch the same-named file inside when
        // there is one, else the folder itself.
        val ext = dir.name.substringAfterLast('.', "")
        if (ext.isNotEmpty() && ".${ext.lowercase()}" in validExtensions) {
            val inner = File(dir, dir.name)
            return RomCandidate(if (inner.isFile) inner else dir, dir.name.substringBeforeLast('.'))
        }
        return when (systemId) {
            // Disc rips and PSN installs are folders, and the PS3 emulators
            // take the folder as the game path, as ES-DE passes it.
            "ps3" -> if (isPs3GameDir(dir)) RomCandidate(dir, dir.name) else null
            "dos" -> dosLaunchFile(dir)?.let { RomCandidate(it, dir.name) }
            else -> null
        }
    }

    private fun childIgnoreCase(dir: File, name: String): File? =
        dir.listFiles()?.firstOrNull { it.name.equals(name, true) }

    private fun isPs3GameDir(dir: File): Boolean {
        // Disc layout: <game>/PS3_GAME/PARAM.SFO
        childIgnoreCase(dir, "PS3_GAME")?.let { return childIgnoreCase(it, "PARAM.SFO") != null }
        // PSN / installed layout: <game>/PARAM.SFO + USRDIR
        return childIgnoreCase(dir, "PARAM.SFO") != null && childIgnoreCase(dir, "USRDIR") != null
    }

    /**
     * The file DOSBox should start for a game folder: a .conf if there is one,
     * then an executable named after the folder, then any .bat, then any
     * executable that isn't an installer or helper.
     */
    private fun dosLaunchFile(dir: File): File? {
        val runnable = dir.listFiles { f -> f.isFile && f.extension.lowercase() in DOS_RUNNABLE }
            ?.sortedBy { it.name.lowercase() }
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val preferred = runnable
            .filter { it.nameWithoutExtension.lowercase() !in DOS_HELPERS }
            .ifEmpty { runnable }
        return preferred.firstOrNull { it.extension.equals("conf", true) }
            ?: preferred.firstOrNull { it.nameWithoutExtension.equals(dir.name, true) }
            ?: preferred.firstOrNull { it.extension.equals("bat", true) }
            ?: preferred.first()
    }

    /**
     * The name a ROM file should be listed under. Usually its own, but dumps
     * kept in per-game folders often carry a generic name ("disc.gdi",
     * "default.xbe") or sit inside a container folder (Wii U "code/"), and
     * then the enclosing game folder is the real title. [root] stops the climb
     * so a loose "disc.gdi" isn't named after the system folder.
     */
    private fun titleFor(file: File, root: File?): String {
        var dir = file.parentFile
        val generic = GENERIC_ROM_NAME.matches(file.nameWithoutExtension) ||
                (dir != null && dir.name.lowercase() in CONTAINER_DIRS)
        if (!generic) return file.nameWithoutExtension
        while (dir != null && dir.name.lowercase() in CONTAINER_DIRS) dir = dir.parentFile
        return if (dir == null || dir == root) file.nameWithoutExtension else dir.name
    }

    /**
     * Turns raw candidates into games. Files a .cue/.gdi/.ccd/.m3u points at
     * are folded into that sheet instead of listed on their own (every .bin
     * track of a cue/bin rip used to show up as a game), and loose
     * "(Disc N)" files with the same name become one multi-disc game.
     */
    private fun buildGames(candidates: List<RomCandidate>, systemId: String): List<Game> {
        val referenced = hashSetOf<String>()
        for (candidate in candidates) {
            if (candidate.file.isFile) referenced += referencedFiles(candidate.file)
        }
        val visible = candidates.filter {
            it.file.absolutePath.lowercase() !in referenced &&
                !isNonBootableAddonFile(it.file.name, systemId)
        }

        val groups = visible.groupBy { candidate ->
            val tag = DISC_TAG.find(candidate.file.name)
            if (tag == null || !candidate.file.isFile) candidate.file.absolutePath
            else "${candidate.file.parent}/${candidate.file.name.removeRange(tag.range).lowercase()}"
        }
        val built = groups.values.map { group ->
            val discs = group.sortedBy { DISC_TAG.find(it.file.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
            val game = parseGame(discs.first(), systemId)
            if (discs.size > 1) game.copy(discs = discs.map { GameDisc(it.file.absolutePath, it.file.name) })
            else game
        }

        // On platforms where updates/patches share the base ROM extension (Switch,
        // 3DS, Wii U, PS3, Vita, ...), untagged versioned updates can sit next to
        // the base game and clean to the same title. Keep the most likely bootable
        // base file rather than listing or preferring an update over it.
        if (systemId !in UPDATE_CAPABLE_SYSTEMS || built.size <= 1) return built
        return built
            .groupBy { game ->
                if (game.isMultiDisc) game.path
                else game.name.lowercase().ifBlank { game.path }
            }
            .values
            .map { sameTitle ->
                if (sameTitle.size == 1) sameTitle.first()
                else sameTitle.maxWith(
                    compareBy<Game>(
                        { bootableBaseScore(File(it.path).name, systemId) },
                        { it.size }
                    )
                )
            }
    }

    /** Lowercased absolute paths of the files a disc sheet or playlist points at. */
    private fun referencedFiles(file: File): List<String> {
        val ext = file.extension.lowercase()
        if (ext !in SHEET_EXTENSIONS || file.length() > MAX_SHEET_BYTES) return emptyList()
        val dir = file.parentFile ?: return emptyList()
        val names = when (ext) {
            "ccd" -> listOf("img", "sub").map { "${file.nameWithoutExtension}.$it" }
            else -> runCatching { file.readLines() }.getOrDefault(emptyList()).mapNotNull { line ->
                when (ext) {
                    "cue" -> CUE_FILE.find(line)?.groupValues?.get(1)
                    "gdi" -> GDI_TRACK.find(line)?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }
                    else -> line.trim().takeIf { it.isNotEmpty() && !it.startsWith("#") }
                }
            }
        }
        return names.map {
            File(dir, it.replace('\\', '/').removePrefix("./")).absolutePath.lowercase()
        }
    }

    /** The name sent to ScreenScraper: the listed title, not "disc.gdi". */
    private fun scrapeRomName(file: File): String {
        if (file.isDirectory) return file.name
        val title = titleFor(file, null)
        return if (title == file.nameWithoutExtension) file.name else "$title.${file.extension}"
    }

    private fun parseGame(candidate: RomCandidate, systemId: String): Game {
        val file = candidate.file
        val cleanName = cleanGameName(candidate.title)

        // Check for multi-disc patterns
        val discs = mutableListOf(GameDisc(file.absolutePath, file.name))

        // Look for .m3u playlist
        val m3uFile = File(file.parentFile, "${file.nameWithoutExtension}.m3u")
        if (file.isFile && m3uFile.exists()) {
            val m3uDiscs = parseM3U(m3uFile)
            if (m3uDiscs.isNotEmpty()) {
                discs.clear()
                discs.addAll(m3uDiscs)
            }
        }

        return Game(
            path = file.absolutePath,
            name = cleanName,
            systemId = systemId,
            size = if (file.isFile) file.length() else 0L,
            modified = file.lastModified(),
            playCount = 0,
            lastPlayed = null,
            favorite = false,
            discs = discs.distinctBy { it.path }
        )
    }

    private fun parseM3U(m3uFile: File): List<GameDisc> {
        return m3uFile.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val discFile = File(m3uFile.parentFile, line)
                if (discFile.exists()) {
                    GameDisc(discFile.absolutePath, discFile.name)
                } else {
                    null
                }
            }
    }

    private fun cleanGameName(filename: String): String {
        // ROMs fetched through a browser often keep their percent-escapes on disk
        // ("Mario%20Kart%208%20Deluxe"), so decode before anything else. Uri.decode
        // is used over URLDecoder because the latter also turns "+" into a space.
        val decoded = if (filename.contains('%')) {
            runCatching { Uri.decode(filename) }.getOrDefault(filename)
        } else {
            filename
        }
        return decoded
            // Square brackets only ever hold tags in ROM naming conventions:
            // dump flags, title IDs, release-group names. Parentheses are left
            // alone because that's where region and revision info lives.
            .replace(Regex("\\[[^\\[\\]]*]"), "")
            .replace(Regex("\\(v[0-9.]+\\),?\\s*"), "")
            .replace(Regex("\\(Rev\\s*[0-9]+\\)"), "")
            .replace(DISC_TAG, "")
            .replace(Regex("\\([A-Za-z]{2}\\)"), "")
            .replace(Regex("^[\\s._-]+|[\\s._-]+$"), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    private fun scanBiosFolder(biosFolder: File, systems: List<System>): Map<String, BiosStatus> {
        val status = mutableMapOf<String, BiosStatus>()

        systems.forEach { system ->
            val def = systemDefinitions[system.id] ?: return@forEach
            if (def.bios.isEmpty()) {
                status[system.id] = BiosStatus.PRESENT
                return@forEach
            }

            val biosFound = def.bios.any { biosName ->
                File(biosFolder, biosName).exists() ||
                        File(biosFolder, "${system.id}/${biosName}").exists()
            }

            status[system.id] = if (biosFound) BiosStatus.PRESENT else BiosStatus.MISSING
        }

        return status
    }

    override suspend fun refreshSystem(systemId: String): Result<Library> = withContext(Dispatchers.IO) {
        val currentLibrary = _library.value
        val system = currentLibrary.systems.find { it.id == systemId }
            ?: return@withContext Result.failure(Exception("System not found"))

        try {
            val scanned = scanSystemFolder(File(system.path), localDataSource.getCustomMappings())
            val override = localDataSource.getEmulatorOverrides()[systemId]
            val newSystem = if (scanned != null && override != null) {
                scanned.copy(
                    emulatorType = override.packageName?.let { installedLabel(it) } ?: override.type,
                    emulatorPackage = override.packageName,
                    core = override.core
                )
            } else scanned
            if (newSystem != null) {
                val newSystems = currentLibrary.systems.map { if (it.id == systemId) newSystem else it }
                val candidates = mutableListOf<RomCandidate>()
                walkGames(File(newSystem.path), newSystem.id) { candidates.add(it) }
                val pathOverrides = localDataSource.getGamePathOverrides()
                val allArt = boxArtDao.getForSystem(systemId).associateBy { it.romPath }
                val newGames = applyOverridesAndMetadata(
                    buildGames(candidates, newSystem.id),
                    pathOverrides,
                    allArt
                )

                val newLibrary = currentLibrary.copy(
                    systems = newSystems,
                    gamesBySystem = currentLibrary.gamesBySystem + (systemId to newGames),
                    lastScanned = java.lang.System.currentTimeMillis()
                )
                _library.value = newLibrary
                localDataSource.saveLibraryCache(newLibrary)
                Result.success(newLibrary)
            } else {
                Result.failure(Exception("Failed to scan system"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun launchGame(game: Game): Result<Unit> = withContext(Dispatchers.Main) {
        try {
            val currentLibrary = _library.value
            val system = currentLibrary.systems.find { it.id == game.systemId }
                ?: return@withContext Result.failure(Exception("System not found"))

            val packageName = system.emulatorPackage
                ?: return@withContext Result.failure(Exception("No emulator configured for this system"))

            // Check if emulator is installed
            val pm = context.packageManager
            pm.getPackageInfo(packageName, 0) // Will throw if not installed

            val overrideConfig = withContext(Dispatchers.IO) {
                localDataSource.getEmulatorOverrides()[game.systemId]
                    ?.takeIf { it.packageName == packageName }
            }
            val intent = buildLaunchIntent(system, packageName, game, overrideConfig)
            context.startActivity(intent)

            // Update play count
            updateGamePlayStats(game.path, game.playCount + 1, java.lang.System.currentTimeMillis())

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun buildLaunchIntent(
        system: System,
        packageName: String,
        game: Game,
        overrideConfig: EmulatorConfig? = null
    ): Intent {
        val customActivity = overrideConfig?.activityName?.trim()?.takeIf { it.isNotEmpty() }
        val isRetroArch = packageName in retroArchPackages ||
            (!system.core.isNullOrBlank() && customActivity == null)
        if (isRetroArch) {
            // RetroArch Android exposes RetroActivityFuture (exported=true) and
            // expects ACTION_MAIN with ROM/LIBRETRO/CONFIGFILE extras. The
            // LIBRETRO extra must be the full path to the core .so file in
            // RetroArch's private cores dir; cores are named
            // "<core>_libretro_android.so".
            val coreName = system.core ?: ""
            val libretroPath = "/data/user/0/$packageName/cores/${coreName}_libretro_android.so"
            val configPath = "/storage/emulated/0/Android/data/$packageName/files/retroarch.cfg"
            return Intent(Intent.ACTION_MAIN).apply {
                component = android.content.ComponentName(
                    packageName,
                    "com.retroarch.browser.retroactivity.RetroActivityFuture"
                )
                putExtra("ROM", game.path)
                putExtra("LIBRETRO", libretroPath)
                putExtra("CONFIGFILE", configPath)
                putExtra("QUITFOCUS", "")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
        // Dolphin (stock and the Handheld build) exposes no file:///content://
        // VIEW filter. Its MainActivity auto-starts a game from an
        // "AutoStartFile" extra instead.
        if (packageName == "org.dolphinemu.dolphinemu" ||
            packageName == "org.dolphinemu.handheld"
        ) {
            return Intent(Intent.ACTION_MAIN).apply {
                setClassName(packageName, "org.dolphinemu.dolphinemu.ui.main.MainActivity")
                putExtra("AutoStartFile", game.path)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        // Standalones (Flycast, DraStic, PPSSPP, Mupen64Plus, Azahar, ...).
        // All accept a file:// URI with a MIME type. Azahar and the other
        // Citra-family emulators only advertise content:// in their filters,
        // so those get their VIEW activity targeted directly. A hand-built
        // documents URI can't be granted, and Mupen reads its ROM header in a
        // service that outlives an activity-scoped grant, so file:// is the
        // right default. TaiziApplication disables file-URI exposure
        // detection, which is what makes file:// legal to pass across apps.
        // The Yuzu-derived Switch emulators read ROMs through the content
        // resolver (they stat the document), so they get a grantable
        // FileProvider URI; everyone else gets a plain file:// URI.
        val useContentUri = packageName in providerUriPackages ||
            overrideConfig?.useContentUri == true
        val romUri = if (useContentUri) {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                File(game.path)
            )
        } else {
            Uri.fromFile(File(game.path))
        }
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(romUri, "application/octet-stream")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (customActivity != null) {
                val resolvedClass = if (customActivity.startsWith(".")) {
                    "$packageName$customActivity"
                } else {
                    customActivity
                }
                setClassName(packageName, resolvedClass)
            } else when (packageName) {
                "com.flycast.emulator" -> {
                    // Flycast's VIEW filter only declares scheme="file", so
                    // target the activity directly. Its native AndroidStorage
                    // only understands content:// (SAF) URIs or bare paths: a
                    // file:// URI is handed to stat() verbatim and fails, so
                    // pass the bare path instead. The activity class moved from
                    // com.reicast.emulator to com.flycast.emulator across
                    // Flycast versions, so take whichever the build declares.
                    component = context.packageManager
                        .getLaunchIntentForPackage(packageName)?.component
                        ?: android.content.ComponentName(packageName, "com.reicast.emulator.MainActivity")
                    setDataAndType(Uri.parse(game.path), "application/octet-stream")
                }
                "com.dsemu.drastic" -> {
                    // DraStic's filter only matches paths ending in .nds, so
                    // zipped ROMs fail filter resolution. Target the activity
                    // directly — it unzips .zip/.7z/.rar internally via its
                    // unzip_cache path. CLEAR_TASK ensures a fresh onCreate
                    // re-parses the new ROM when DraStic is already running.
                    setClassName(packageName, "com.dsemu.drastic.DraSticActivity")
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                else -> {
                    `package` = packageName
                    if (packageName in contentSchemeOnlyPackages ||
                        (!useContentUri && context.packageManager.resolveActivity(this, PackageManager.MATCH_DEFAULT_ONLY) == null)
                    ) {
                        resolveViewActivity(packageName, game)?.let {
                            setClassName(it.packageName, it.className)
                        }
                    }
                }
            }
        }
    }

    /**
     * The component [packageName] uses for a ROM VIEW intent, matched with a
     * content:// probe so content-only filters resolve. Used to target the
     * activity directly when we must hand it a file:// URI instead.
     */
    private fun resolveViewActivity(packageName: String, game: Game): android.content.ComponentName? {
        val probe = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse("content://taizi.rom/${game.name}"), "application/octet-stream")
            .setPackage(packageName)
        val resolved = context.packageManager
            .resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY) ?: return null
        return android.content.ComponentName(
            resolved.activityInfo.packageName,
            resolved.activityInfo.name
        )
    }

    override suspend fun updateGamePlayStats(
        gamePath: String,
        playCount: Int,
        lastPlayed: Long
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val current = _library.value
            val updated = current.gamesBySystem.mapValues { (_, games) ->
                games.map { if (it.path == gamePath) it.copy(playCount = playCount, lastPlayed = lastPlayed) else it }
            }
            val newLibrary = current.copy(gamesBySystem = updated)
            _library.value = newLibrary
            localDataSource.saveLibraryCache(newLibrary)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun updateGameFavorite(gamePath: String, favorite: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val current = _library.value
                val updated = current.gamesBySystem.mapValues { (_, games) ->
                    games.map { if (it.path == gamePath) it.copy(favorite = favorite) else it }
                }
                val newLibrary = current.copy(gamesBySystem = updated)
                _library.value = newLibrary
                localDataSource.saveLibraryCache(newLibrary)
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    override suspend fun updateGame(
        originalPath: String,
        systemId: String,
        updated: Game
    ): Result<Game> = withContext(Dispatchers.IO) {
        try {
            val newPath = updated.path.trim().ifEmpty { originalPath }
            val newFile = File(newPath)
            val newName = updated.name.trim().ifEmpty {
                cleanGameName(newFile.nameWithoutExtension.ifEmpty { newFile.name })
            }
            val newBoxArtPath = updated.boxArtPath?.trim()?.takeIf { it.isNotEmpty() }
            val normalizedMeta = updated.metadata?.let { m ->
                GameMetadata(
                    description = m.description?.trim()?.takeIf { it.isNotEmpty() },
                    releaseDate = m.releaseDate?.trim()?.takeIf { it.isNotEmpty() },
                    genre = m.genre?.trim()?.takeIf { it.isNotEmpty() },
                    players = m.players,
                    rating = m.rating,
                    developer = m.developer?.trim()?.takeIf { it.isNotEmpty() },
                    publisher = m.publisher?.trim()?.takeIf { it.isNotEmpty() }
                ).takeIf {
                    it.description != null || it.releaseDate != null || it.genre != null ||
                        it.players != null || it.rating != null || it.developer != null ||
                        it.publisher != null
                }
            }

            val updatedDiscs = if (newPath != originalPath) {
                val replaced = updated.discs.map { disc ->
                    if (disc.path == originalPath) GameDisc(newPath, newFile.name) else disc
                }
                if (replaced.any { it.path == newPath }) replaced
                else if (updated.discs.size <= 1) listOf(GameDisc(newPath, newFile.name))
                else replaced
            } else {
                updated.discs
            }

            val finalGame = updated.copy(
                path = newPath,
                name = newName,
                size = if (newFile.isFile) newFile.length() else updated.size,
                modified = if (newFile.exists()) newFile.lastModified() else updated.modified,
                discs = updatedDiscs,
                boxArtPath = newBoxArtPath,
                metadata = normalizedMeta
            )

            val current = _library.value
            val updatedBySystem = current.gamesBySystem.toMutableMap()
            val list = updatedBySystem[systemId]
            if (list != null) {
                updatedBySystem[systemId] = list
                    .map { if (it.path == originalPath) finalGame else it }
                    .sortedBy { it.name.lowercase() }
            }
            val newLibrary = current.copy(gamesBySystem = updatedBySystem)
            _library.value = newLibrary
            localDataSource.saveLibraryCache(newLibrary)

            boxArtDao.upsert(
                BoxArtEntry(
                    romPath = newPath,
                    systemId = systemId,
                    gameName = finalGame.name,
                    artPath = finalGame.boxArtPath.orEmpty(),
                    description = normalizedMeta?.description,
                    genre = normalizedMeta?.genre,
                    developer = normalizedMeta?.developer,
                    publisher = normalizedMeta?.publisher,
                    releaseDate = normalizedMeta?.releaseDate,
                    players = normalizedMeta?.players,
                    rating = normalizedMeta?.rating
                )
            )
            if (newPath != originalPath) {
                boxArtDao.delete(originalPath)
                val overrides = localDataSource.getGamePathOverrides()
                localDataSource.saveGamePathOverrides(
                    recordPathOverride(overrides, originalPath, newPath)
                )
            }

            Result.success(finalGame)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun scrapeSingleGame(game: Game): Result<Game?> = withContext(Dispatchers.IO) {
        try {
            val file = File(game.path)
            val info = scraperService.scrapeGame(file, game.systemId, scrapeRomName(file))
                ?: return@withContext Result.success(null)
            val localArt = info.boxArtUrl?.let {
                scraperService.downloadBoxArt(it, game.systemId, info.title ?: game.name)
            }
            val scraped = game.copy(
                name = info.title?.takeIf { it.isNotBlank() } ?: game.name,
                boxArtPath = localArt ?: game.boxArtPath,
                metadata = GameMetadata(
                    description = info.description ?: game.metadata?.description,
                    releaseDate = info.releaseDate ?: game.metadata?.releaseDate,
                    genre = info.genre ?: game.metadata?.genre,
                    players = info.players ?: game.metadata?.players,
                    rating = info.rating ?: game.metadata?.rating,
                    developer = info.developer ?: game.metadata?.developer,
                    publisher = info.publisher ?: game.metadata?.publisher
                )
            )
            Result.success(scraped)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun applyOverridesAndMetadata(
        games: List<Game>,
        pathOverrides: Map<String, String>,
        allArt: Map<String, BoxArtEntry>
    ): List<Game> {
        return games.map { scanned ->
            val overriddenPath = pathOverrides[scanned.path]?.takeIf { it.isNotBlank() }
            val withPath = if (overriddenPath != null && overriddenPath != scanned.path) {
                val targetFile = File(overriddenPath)
                val updatedDiscs = scanned.discs.map { disc ->
                    if (disc.path == scanned.path) GameDisc(overriddenPath, targetFile.name) else disc
                }
                scanned.copy(
                    path = overriddenPath,
                    size = if (targetFile.isFile) targetFile.length() else scanned.size,
                    modified = if (targetFile.exists()) targetFile.lastModified() else scanned.modified,
                    discs = updatedDiscs
                )
            } else {
                scanned
            }

            val entry = allArt[withPath.path] ?: return@map withPath
            val meta = GameMetadata(
                description = entry.description,
                genre = entry.genre,
                developer = entry.developer,
                publisher = entry.publisher,
                releaseDate = entry.releaseDate,
                players = entry.players,
                rating = entry.rating
            ).takeIf {
                it.description != null || it.genre != null || it.developer != null ||
                    it.publisher != null || it.releaseDate != null || it.players != null ||
                    it.rating != null
            }
            withPath.copy(
                name = entry.gameName.ifBlank { withPath.name },
                boxArtPath = entry.artPath.takeIf { it.isNotBlank() && File(it).exists() },
                metadata = meta
            )
        }.sortedBy { it.name.lowercase() }
    }

    override suspend fun getEmulatorConfig(systemId: String): EmulatorConfig? {
        val system = _library.value.systems.find { it.id == systemId } ?: return null
        return EmulatorConfig(
            type = system.emulatorType,
            packageName = system.emulatorPackage,
            core = system.core,
            isInstalled = isEmulatorInstalled(system.emulatorPackage)
        )
    }

    override suspend fun setEmulatorConfig(systemId: String, config: EmulatorConfig) {
        val overrides = localDataSource.getEmulatorOverrides().toMutableMap()
        overrides[systemId] = config
        localDataSource.saveEmulatorOverrides(overrides)
        applyEmulatorConfig(systemId, config)
    }

    override suspend fun resetEmulatorConfig(systemId: String): EmulatorConfig? {
        val overrides = localDataSource.getEmulatorOverrides().toMutableMap()
        overrides.remove(systemId)
        localDataSource.saveEmulatorOverrides(overrides)
        val def = systemDefinitions[systemId] ?: return null
        val default = getDefaultEmulatorConfig(def)
        applyEmulatorConfig(systemId, default)
        return default
    }

    override suspend fun getPlayersForSystem(systemId: String): List<EmulatorConfig> =
        withContext(Dispatchers.IO) {
            val players = linkedSetOf<EmulatorConfig>()

            // User-added custom players for this system come first so they're
            // easy to find and select.
            localDataSource.getCustomPlayers()[systemId].orEmpty().forEach { custom ->
                val pkg = custom.packageName?.takeIf { it.isNotBlank() } ?: return@forEach
                players += custom.copy(
                    isCustom = true,
                    isInstalled = isPackageInstalled(pkg)
                )
            }

            val def = systemDefinitions[systemId] ?: return@withContext players.toList()

            // Standalones that actually handle this platform, if installed.
            standaloneEmulators[systemId]?.forEach { (pkg, label) ->
                if (isPackageInstalled(pkg)) {
                    players += EmulatorConfig(
                        type = installedLabel(pkg) ?: label,
                        packageName = pkg,
                        core = null,
                        isInstalled = true
                    )
                }
            }

            // RetroArch variants, one entry per known core for the platform.
            // The system's configured core is kept first so the current
            // default always shows as selected.
            val knownCores = (
                listOfNotNull(def.core) + RetroArchCores.forSystem(systemId)
            ).distinct()

            retroArchPackages.forEach { pkg ->
                if (!isPackageInstalled(pkg)) return@forEach
                val installed = installedRetroArchCores(pkg)
                val cores = installed
                    ?.let { set -> knownCores.filter { it in set } }
                    ?.takeIf { it.isNotEmpty() }
                    ?: knownCores
                cores.forEach { core ->
                    players += EmulatorConfig(
                        type = installedLabel(pkg) ?: "RetroArch",
                        packageName = pkg,
                        core = core,
                        isInstalled = true
                    )
                }
            }

            players.toList()
        }

    override suspend fun addCustomPlayer(systemId: String, config: EmulatorConfig) =
        withContext(Dispatchers.IO) {
            val pkg = config.packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext
            val clean = config.copy(
                type = config.type.trim().ifEmpty { installedLabel(pkg) ?: pkg },
                packageName = pkg,
                core = config.core?.trim()?.takeIf { it.isNotEmpty() },
                activityName = config.activityName?.trim()?.takeIf { it.isNotEmpty() },
                isCustom = true,
                isInstalled = isPackageInstalled(pkg)
            )
            val all = localDataSource.getCustomPlayers().toMutableMap()
            val list = all[systemId].orEmpty().filterNot {
                it.packageName == clean.packageName &&
                    it.core == clean.core &&
                    it.activityName == clean.activityName
            } + clean
            all[systemId] = list
            localDataSource.saveCustomPlayers(all)
        }

    override suspend fun removeCustomPlayer(systemId: String, config: EmulatorConfig) =
        withContext(Dispatchers.IO) {
            val all = localDataSource.getCustomPlayers().toMutableMap()
            val updated = all[systemId].orEmpty().filterNot {
                it.packageName == config.packageName &&
                    it.core == config.core &&
                    it.activityName == config.activityName
            }
            if (updated.isEmpty()) all.remove(systemId) else all[systemId] = updated
            localDataSource.saveCustomPlayers(all)
        }

    override suspend fun getInstalledApps(): List<InstalledApp> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(launchIntent, 0)
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifEmpty { pkg }
                InstalledApp(label = label, packageName = pkg)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    /**
     * Every system whose configured player can no longer launch a game, paired
     * with the best installed replacement. Cheap enough to run on every resume:
     * it's a package-manager lookup per system, no disk scan.
     */
    override suspend fun auditPlayers(): List<PlayerIssue> = withContext(Dispatchers.IO) {
        _library.value.systems.mapNotNull { system ->
            val pkg = system.emulatorPackage
            if (pkg != null && isPackageInstalled(pkg)) return@mapNotNull null
            PlayerIssue(
                systemId = system.id,
                systemName = system.name,
                missingPackage = pkg,
                // The label was resolved while the app was still installed, so
                // the stored type is the only name we can still show for it.
                missingLabel = system.emulatorType.ifBlank { pkg.orEmpty() },
                replacement = getPlayersForSystem(system.id).firstOrNull { it.isInstalled }
            )
        }
    }

    /**
     * Points each system at its best installed player. Systems with nothing
     * available are skipped. Returns how many were actually repaired.
     */
    override suspend fun repairPlayers(systemIds: List<String>): Int {
        val overrides = localDataSource.getEmulatorOverrides().toMutableMap()
        val repaired = mutableMapOf<String, EmulatorConfig>()
        for (systemId in systemIds) {
            val best = getPlayersForSystem(systemId).firstOrNull() ?: continue
            overrides[systemId] = best
            repaired[systemId] = best
        }
        if (repaired.isEmpty()) return 0

        localDataSource.saveEmulatorOverrides(overrides)
        // One library write for the whole batch rather than one per system.
        val current = _library.value
        val updated = current.systems.map { system ->
            val config = repaired[system.id] ?: return@map system
            system.copy(
                emulatorType = config.type,
                emulatorPackage = config.packageName,
                core = config.core
            )
        }
        val newLibrary = current.copy(systems = updated)
        _library.value = newLibrary
        localDataSource.saveLibraryCache(newLibrary)
        return repaired.size
    }

    /**
     * Core ids present in a RetroArch frontend's cores directory. Returns null
     * when the directory can't be read (scoped storage), in which case callers
     * fall back to the static core table.
     */
    private fun installedRetroArchCores(packageName: String): Set<String>? {
        val dirs = listOf(
            File("/storage/emulated/0/Android/data/$packageName/files/cores"),
            File("/storage/emulated/0/Android/data/$packageName/cores")
        )
        for (dir in dirs) {
            val files = dir.listFiles() ?: continue
            val cores = files.mapNotNull { file ->
                val name = file.name
                when {
                    name.endsWith("_libretro_android.so") ->
                        name.removeSuffix("_libretro_android.so")
                    name.endsWith("_libretro.so") ->
                        name.removeSuffix("_libretro.so")
                    else -> null
                }
            }
            if (cores.isNotEmpty()) return cores.toSet()
        }
        return null
    }

    private suspend fun applyEmulatorConfig(systemId: String, config: EmulatorConfig) {
        val current = _library.value
        val updated = current.systems.map {
            if (it.id == systemId) it.copy(
                emulatorType = config.type,
                emulatorPackage = config.packageName,
                core = config.core
            ) else it
        }
        val newLibrary = current.copy(systems = updated)
        _library.value = newLibrary
        localDataSource.saveLibraryCache(newLibrary)
    }

    private fun isEmulatorInstalled(packageName: String?): Boolean {
        if (packageName == null) return false
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: Exception) {
            false
        }
    }

    override suspend fun getCustomMappings(): Map<String, String> =
        localDataSource.getCustomMappings()

    override suspend fun saveCustomMappings(mappings: Map<String, String>) =
        localDataSource.saveCustomMappings(mappings)

    override suspend fun getBiosStatus(systemId: String): BiosStatus {
        return _library.value.biosStatus[systemId] ?: BiosStatus.MISSING
    }

    override suspend fun getNowPlayingSystems(): Set<String> = withContext(Dispatchers.IO) {
        localDataSource.getNowPlayingSystems()
    }

    override suspend fun setNowPlayingEnabled(systemId: String, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            val current = localDataSource.getNowPlayingSystems()
            val updated = if (enabled) current + systemId else current - systemId
            localDataSource.setNowPlayingSystems(updated)
        }
    }

    override suspend fun getSystemsLayout(): LibraryLayout = withContext(Dispatchers.IO) {
        localDataSource.getLayout(LocalDataSource.SYSTEMS_LAYOUT, LibraryLayout.CAROUSEL)
    }

    override suspend fun setSystemsLayout(layout: LibraryLayout) = withContext(Dispatchers.IO) {
        localDataSource.setLayout(LocalDataSource.SYSTEMS_LAYOUT, layout)
    }

    override suspend fun getGamesLayout(): LibraryLayout = withContext(Dispatchers.IO) {
        localDataSource.getLayout(LocalDataSource.GAMES_LAYOUT, LibraryLayout.GRID)
    }

    override suspend fun setGamesLayout(layout: LibraryLayout) = withContext(Dispatchers.IO) {
        localDataSource.setLayout(LocalDataSource.GAMES_LAYOUT, layout)
    }

    override suspend fun findSystemForFolder(folderName: String): System? {
        return _library.value.systems.firstOrNull { system ->
            system.path.endsWith(folderName, true) ||
                    system.mappedFrom?.equals(folderName, true) == true ||
                    system.name.contains(folderName, true)
        }
    }

    override fun startFileObserver(romRoot: String, onChange: (LibraryChange) -> Unit) {
        stopFileObserver()
        val rootFile = File(romRoot)
        if (!rootFile.exists()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            internalFileObserver = object : FileObserver(rootFile, fileWatchMask) {
                override fun onEvent(event: Int, path: String?) {
                    path ?: return
                    if (shouldIgnorePath(path)) return

                    when (event) {
                        CREATE, MOVED_TO -> onChange(LibraryChange.ADDED)
                        DELETE, MOVED_FROM -> onChange(LibraryChange.REMOVED)
                        MODIFY -> onChange(LibraryChange.MODIFIED)
                    }
                }

                private fun shouldIgnorePath(path: String): Boolean {
                    val lower = path.lowercase()
                    return lower.contains("gamelist.xml") ||
                            lower.contains("systeminfo.txt") ||
                            lower.endsWith(".tmp") ||
                            lower.endsWith(".cache")
                }
            }.also {
                it.startWatching()
            }
        }

        // Also watch existing system folders (API 29+). Only file creations,
        // deletions, moves and writes count — watching ALL_EVENTS makes the
        // scan's own reads fire events, which re-triggers and cancels the scan
        // in a loop so it never finishes.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            _library.value.systems.forEach { system ->
                try {
                    val sysObserver = object : FileObserver(File(system.path), fileWatchMask) {
                        override fun onEvent(event: Int, path: String?) {
                            when (event) {
                                CREATE, MOVED_TO, DELETE, MOVED_FROM, MODIFY, CLOSE_WRITE ->
                                    onChange(LibraryChange.MODIFIED)
                            }
                        }
                    }
                    sysObserver.startWatching()
                    systemFileObservers.add(sysObserver)
                } catch (e: Exception) {
                    // Folder may not exist
                }
            }
        }
    }

    override fun stopFileObserver() {
        internalFileObserver?.stopWatching()
        internalFileObserver = null
        systemFileObservers.forEach { it.stopWatching() }
        systemFileObservers.clear()
        observationJob?.cancel()
    }

    private fun builtInSystemDefinitions(): Map<String, SystemDefinition> {
        return mapOf(
            // ---------- Nintendo ----------
            "gb" to SystemDefinition("gb", "Game Boy", listOf("gb", "gameboy", "sgb", "gbh", "gb2players"), listOf(".gb"), "retroarch", "gambatte", listOf("gb_bios.bin"), "gb"),
            "gbc" to SystemDefinition("gbc", "Game Boy Color", listOf("gbc", "gameboycolor", "gbch", "gbc2players"), listOf(".gbc"), "retroarch", "gambatte", listOf("gbc_bios.bin"), "gbc"),
            "gba" to SystemDefinition("gba", "Game Boy Advance", listOf("gba", "gameboyadvance", "gbah", "gbav"), listOf(".gba"), "retroarch", "gpsp", listOf("gba_bios.bin"), "gba"),
            "nes" to SystemDefinition("nes", "Nintendo Entertainment System", listOf("nes", "nintendoentertainmentsystem", "famicom", "fc", "nesh"), listOf(".nes", ".unf", ".unif"), "retroarch", "fceumm", emptyList(), "nes"),
            "fds" to SystemDefinition("fds", "Famicom Disk System", listOf("fds", "famicomdisk"), listOf(".fds"), "retroarch", "fceumm", listOf("disksys.rom"), "fds"),
            "snes" to SystemDefinition("snes", "Super Nintendo", listOf("snes", "supernes", "supernintendo", "sfc", "superfamicom", "snesh", "sneshd", "snesna", "snes-hacks", "snes-msu1", "snesmsu1", "satellaview", "sufami"), listOf(".sfc", ".smc", ".fig", ".swc"), "retroarch", "snes9x", emptyList(), "snes"),
            "n64" to SystemDefinition("n64", "Nintendo 64", listOf("n64", "nintendo64", "n64dd"), listOf(".z64", ".n64", ".v64", ".ndd"), "retroarch", "mupen64plus_next_gles3", emptyList(), "n64"),
            "gamecube" to SystemDefinition("gamecube", "GameCube", listOf("gc", "gamecube", "ngc"), listOf(".iso", ".gcm", ".gcz", ".rvz", ".wbfs", ".ciso"), "retroarch", "dolphin", emptyList(), "gamecube"),
            "wii" to SystemDefinition("wii", "Wii", listOf("wii"), listOf(".iso", ".wbfs", ".wad", ".rvz", ".wia"), "retroarch", "dolphin", emptyList(), "wii"),
            "nds" to SystemDefinition("nds", "Nintendo DS", listOf("nds", "nintendo ds", "ndsiware"), listOf(".nds", ".dsi"), "drastic", null, emptyList(), "nds"),
            "3ds" to SystemDefinition("3ds", "Nintendo 3DS", listOf("3ds", "n3ds"), listOf(".3ds", ".cia", ".cci", ".3dsx"), "retroarch", "citra", emptyList(), "3ds"),
            "switch" to SystemDefinition("switch", "Nintendo Switch", listOf("switch"), listOf(".nsp", ".xci", ".xcz", ".ncz", ".nro", ".nca", ".nso"), "standalone", null, emptyList(), "switch"),
            "wiiu" to SystemDefinition("wiiu", "Wii U", listOf("wiiu"), listOf(".wud", ".wux", ".wua", ".rpx", ".iso", ".wad"), "standalone", null, emptyList(), "wiiu"),
            "virtualboy" to SystemDefinition("virtualboy", "Virtual Boy", listOf("virtualboy", "virtual boy", "vb"), listOf(".vb", ".vboy"), "retroarch", "beetle_vb", emptyList(), "virtualboy"),
            "pokemini" to SystemDefinition("pokemini", "Pokemon Mini", listOf("pokemini", "pokemonmini", "poke"), listOf(".min"), "retroarch", "pokemini", listOf("bios.min"), "pokemini"),
            "gameandwatch" to SystemDefinition("gameandwatch", "Game & Watch", listOf("gameandwatch", "gw"), listOf(".mgw", ".zip"), "retroarch", "gw", emptyList(), "gameandwatch"),

            // ---------- Sony ----------
            "psx" to SystemDefinition("psx", "PlayStation", listOf("psx", "playstation", "ps1", "psone", "ps"), listOf(".bin", ".img", ".iso", ".cue", ".chd", ".pbp", ".ecm", ".m3u"), "duckstation", "pcsx_rearmed", listOf("scph1001.bin", "scph5501.bin", "scph5502.bin", "scph5552.bin"), "psx"),
            "ps2" to SystemDefinition("ps2", "PlayStation 2", listOf("ps2", "playstation2"), listOf(".iso", ".cso", ".chd", ".bin", ".gz", ".mdf"), "retroarch", "pcsx2", emptyList(), "ps2"),
            "psp" to SystemDefinition("psp", "PlayStation Portable", listOf("psp", "playstationportable", "pspminis"), listOf(".iso", ".cso", ".pbp"), "ppsspp", null, emptyList(), "psp"),
            "psvita" to SystemDefinition("psvita", "PlayStation Vita", listOf("psvita", "vita", "psv"), listOf(".vpk", ".zip", ".iso"), "standalone", null, emptyList(), "psvita"),
            "ps3" to SystemDefinition("ps3", "PlayStation 3", listOf("ps3", "playstation3"), listOf(".iso", ".pkg", ".ps3", ".ps3dir"), "standalone", null, emptyList(), "ps3"),

            // ---------- Microsoft ----------
            "xbox" to SystemDefinition("xbox", "Xbox", listOf("xbox"), listOf(".iso", ".xiso", ".xbe"), "standalone", null, emptyList(), "xbox"),
            "xbox360" to SystemDefinition("xbox360", "Xbox 360", listOf("xbox360", "x360", "xbox 360"), listOf(".iso", ".zar", ".xex", ".god", ".stfs"), "standalone", null, emptyList(), "xbox360"),

            // ---------- Sega ----------
            "genesis" to SystemDefinition("genesis", "Sega Genesis", listOf("genesis", "megadrive", "md", "mega drive", "sega genesis", "megadriveh", "genesish", "genesiswide", "megadrivejp", "megadrive-japan", "megadrivemsu", "msu-md", "msumd", "genh"), listOf(".md", ".gen", ".smd", ".bin", ".sg"), "retroarch", "genesis_plus_gx", emptyList(), "genesis"),
            "sms" to SystemDefinition("sms", "Sega Master System", listOf("sms", "mastersystem", "master system"), listOf(".sms", ".bin"), "retroarch", "genesis_plus_gx", emptyList(), "sms"),
            "gamegear" to SystemDefinition("gamegear", "Sega Game Gear", listOf("gg", "gamegear", "game gear", "gamegearh"), listOf(".gg", ".bin"), "retroarch", "genesis_plus_gx", emptyList(), "gamegear"),
            "sg1000" to SystemDefinition("sg1000", "SG-1000", listOf("sg-1000", "sg1000", "sc-3000"), listOf(".sg", ".bin"), "retroarch", "genesis_plus_gx", emptyList(), "sg1000"),
            "sega32x" to SystemDefinition("sega32x", "Sega 32X", listOf("sega32x", "32x", "sega32xjp", "sega32xna"), listOf(".32x", ".smd", ".bin"), "retroarch", "picodrive", emptyList(), "sega32x"),
            "segacd" to SystemDefinition("segacd", "Sega CD", listOf("segacd", "sega cd", "megacd", "mega cd", "mdcd", "megacdjp"), listOf(".cue", ".bin", ".iso", ".chd"), "retroarch", "genesis_plus_gx", listOf("bios_CD_U.bin", "bios_CD_E.bin", "bios_CD_J.bin"), "segacd"),
            "saturn" to SystemDefinition("saturn", "Sega Saturn", listOf("saturn", "segasaturn", "saturnjp", "st-v", "stv"), listOf(".cue", ".bin", ".iso", ".chd", ".mds"), "retroarch", "kronos", listOf("saturn_bios.bin"), "saturn"),
            "dc" to SystemDefinition("dc", "Dreamcast", listOf("dc", "dreamcast"), listOf(".gdi", ".cdi", ".chd", ".cue", ".m3u"), "flycast", null, listOf("dc_boot.bin", "dc_flash.bin"), "dc"),
            "naomi" to SystemDefinition("naomi", "Sega NAOMI", listOf("naomi", "naomi2", "naomigd", "atomiswave"), listOf(".zip", ".bin", ".chd", ".lst"), "flycast", "flycast", emptyList(), "naomi"),

            // ---------- NEC ----------
            "pce" to SystemDefinition("pce", "PC Engine", listOf("pce", "pcengine", "turbografx", "tg16", "turbografxcd", "tg16cd", "tg-cd", "pcenginecd", "pcecd"), listOf(".pce", ".cue", ".bin", ".iso", ".chd"), "retroarch", "mednafen_pce_fast", listOf("syscard3.pce"), "pce"),
            "supergrafx" to SystemDefinition("supergrafx", "SuperGrafx", listOf("supergrafx", "sgfx"), listOf(".pce", ".sgx", ".cue", ".bin"), "retroarch", "mednafen_supergrafx", emptyList(), "supergrafx"),
            "pcfx" to SystemDefinition("pcfx", "PC-FX", listOf("pcfx"), listOf(".cue", ".ccd", ".toc", ".chd"), "retroarch", "mednafen_pcfx", listOf("pcfx.rom"), "pcfx"),

            // ---------- Atari ----------
            "atari2600" to SystemDefinition("atari2600", "Atari 2600", listOf("atari2600", "atari 2600", "a2600"), listOf(".a26", ".bin"), "retroarch", "stella", emptyList(), "atari2600"),
            "atari5200" to SystemDefinition("atari5200", "Atari 5200", listOf("atari5200", "atari 5200", "a5200"), listOf(".a52", ".bin"), "retroarch", "atari800", listOf("5200.rom"), "atari5200"),
            "atari7800" to SystemDefinition("atari7800", "Atari 7800", listOf("atari7800", "atari 7800", "a7800"), listOf(".a78", ".bin"), "retroarch", "prosystem", listOf("7800 BIOS (U).rom"), "atari7800"),
            "atari800" to SystemDefinition("atari800", "Atari 8-bit", listOf("atari800", "a800", "atarixe", "atarixegs", "xegs"), listOf(".atr", ".atx", ".xex", ".cas", ".cart", ".bin"), "retroarch", "atari800", emptyList(), "atari800"),
            "atarist" to SystemDefinition("atarist", "Atari ST", listOf("atarist"), listOf(".st", ".stx", ".ipf", ".msa", ".dim"), "retroarch", "hatari", emptyList(), "atarist"),
            "lynx" to SystemDefinition("lynx", "Atari Lynx", listOf("lynx", "atarilynx"), listOf(".lnx", ".o"), "retroarch", "handy", listOf("lynxboot.img"), "lynx"),
            "jaguar" to SystemDefinition("jaguar", "Atari Jaguar", listOf("jaguar", "atarijaguar", "atarijaguarcd", "jaguarcd"), listOf(".j64", ".jag", ".bin", ".cue"), "retroarch", "virtual_jaguar", emptyList(), "jaguar"),

            // ---------- SNK ----------
            "neogeo" to SystemDefinition("neogeo", "Neo Geo", listOf("neogeo", "neo geo", "aes", "mvs"), listOf(".zip", ".neo"), "retroarch", "fbneo", listOf("neogeo.zip"), "neogeo"),
            "neogeocd" to SystemDefinition("neogeocd", "Neo Geo CD", listOf("neogeocd", "neocd", "neogeocdjp"), listOf(".cue", ".iso", ".chd"), "retroarch", "neocd", listOf("neocd.bin"), "neogeocd"),
            "ngpc" to SystemDefinition("ngpc", "Neo Geo Pocket Color", listOf("ngpc", "ngp", "neo geo pocket", "neogeopocket"), listOf(".ngc", ".ngp"), "retroarch", "beetle_ngp", emptyList(), "ngpc"),
            "wonderswan" to SystemDefinition("wonderswan", "WonderSwan", listOf("wonderswan", "ws", "wsc", "wswan", "wswanc", "wonderswancolor"), listOf(".ws", ".wsc", ".pc2"), "retroarch", "beetle_wswan", emptyList(), "wonderswan"),

            // ---------- Arcade ----------
            "mame" to SystemDefinition("mame", "MAME", listOf("mame", "arcade", "mame-advmame", "mame-mame4all", "hbmame", "varcade", "mam", "mess"), listOf(".zip", ".7z", ".chd"), "retroarch", "mame2003_plus", emptyList(), "mame"),
            "fbneo" to SystemDefinition("fbneo", "FinalBurn Neo", listOf("fbneo", "fba", "fbn"), listOf(".zip", ".7z"), "retroarch", "fbneo", emptyList(), "fbneo"),
            "cps1" to SystemDefinition("cps1", "Capcom CPS-1", listOf("cps1", "cps"), listOf(".zip"), "retroarch", "fbneo", emptyList(), "cps1"),
            "cps2" to SystemDefinition("cps2", "Capcom CPS-2", listOf("cps2"), listOf(".zip"), "retroarch", "fbneo", emptyList(), "cps2"),
            "cps3" to SystemDefinition("cps3", "Capcom CPS-3", listOf("cps3"), listOf(".zip"), "retroarch", "fbneo", emptyList(), "cps3"),
            "model2" to SystemDefinition("model2", "Sega Model 2", listOf("model2"), listOf(".zip"), "retroarch", "mame", emptyList(), "model2"),
            "daphne" to SystemDefinition("daphne", "Daphne", listOf("daphne", "singe"), listOf(".daphne", ".zip"), "retroarch", "daphne", emptyList(), "daphne"),

            // ---------- Commodore / Amiga ----------
            "c64" to SystemDefinition("c64", "Commodore 64", listOf("c64", "commodore64"), listOf(".d64", ".t64", ".prg", ".crt", ".tap", ".g64"), "retroarch", "vice_x64", emptyList(), "c64"),
            "c128" to SystemDefinition("c128", "Commodore 128", listOf("c128"), listOf(".d64", ".t64", ".prg", ".crt"), "retroarch", "vice_x128", emptyList(), "c128"),
            "vic20" to SystemDefinition("vic20", "VIC-20", listOf("vic20"), listOf(".d64", ".t64", ".prg", ".crt"), "retroarch", "vice_xvic", emptyList(), "vic20"),
            "cplus4" to SystemDefinition("cplus4", "Commodore Plus/4", listOf("cplus4", "c16", "c20", "plus4"), listOf(".d64", ".t64", ".prg"), "retroarch", "vice_xplus4", emptyList(), "cplus4"),
            "pet" to SystemDefinition("pet", "Commodore PET", listOf("pet"), listOf(".d64", ".t64", ".prg"), "retroarch", "vice_xpet", emptyList(), "pet"),
            "amiga" to SystemDefinition("amiga", "Amiga", listOf("amiga", "amiga500", "amiga600", "amiga1200", "amigacd32", "cd32", "amigacdtv", "cdtv"), listOf(".adf", ".adz", ".dms", ".ipf", ".hdf", ".lha", ".uae", ".slave"), "retroarch", "puae", emptyList(), "amiga"),

            // ---------- Amstrad / Sinclair ----------
            "amstradcpc" to SystemDefinition("amstradcpc", "Amstrad CPC", listOf("amstradcpc", "cpc"), listOf(".dsk", ".cdt", ".sna", ".tap", ".cpr"), "retroarch", "cap32", emptyList(), "amstradcpc"),
            "amstradgx4000" to SystemDefinition("amstradgx4000", "Amstrad GX4000", listOf("amstradgx4000", "gx4000"), listOf(".cpr"), "retroarch", "cap32", emptyList(), "amstradgx4000"),
            "zxspectrum" to SystemDefinition("zxspectrum", "ZX Spectrum", listOf("zxspectrum", "spectrum", "zx"), listOf(".tap", ".tzx", ".z80", ".sna", ".dsk", ".scl", ".trd"), "retroarch", "fuse", emptyList(), "zxspectrum"),
            "zx81" to SystemDefinition("zx81", "ZX81", listOf("zx81"), listOf(".p", ".81", ".tzx"), "retroarch", "81", emptyList(), "zx81"),

            // ---------- MSX ----------
            "msx" to SystemDefinition("msx", "MSX", listOf("msx", "msx1"), listOf(".rom", ".mx1", ".mx2", ".dsk", ".cas"), "retroarch", "bluemsx", emptyList(), "msx"),
            "msx2" to SystemDefinition("msx2", "MSX2", listOf("msx2", "msx2+", "msxturbor"), listOf(".rom", ".mx2", ".dsk", ".cas"), "retroarch", "bluemsx", emptyList(), "msx2"),

            // ---------- Apple / BBC / Acorn ----------
            "apple2" to SystemDefinition("apple2", "Apple II", listOf("apple2"), listOf(".dsk", ".woz", ".po", ".nib", ".do", ".hdv", ".2mg"), "retroarch", "mame2003_plus", emptyList(), "apple2"),
            "apple2gs" to SystemDefinition("apple2gs", "Apple IIGS", listOf("apple2gs"), listOf(".2mg", ".po", ".hdv"), "retroarch", "mame", emptyList(), "apple2gs"),
            "archimedes" to SystemDefinition("archimedes", "Acorn Archimedes", listOf("archimedes", "acorn"), listOf(".adf", ".hdf", ".apd"), "retroarch", "mame", emptyList(), "archimedes"),
            "bbcmicro" to SystemDefinition("bbcmicro", "BBC Micro", listOf("bbc", "bbcmicro"), listOf(".ssd", ".dsd", ".uef", ".img"), "retroarch", "mame", emptyList(), "bbcmicro"),
            "electron" to SystemDefinition("electron", "Acorn Electron", listOf("electron"), listOf(".uef", ".ssd", ".dsd"), "retroarch", "mame", emptyList(), "electron"),

            // ---------- Japanese PCs ----------
            "pc88" to SystemDefinition("pc88", "NEC PC-8801", listOf("pc88", "pc-88"), listOf(".d88", ".88d", ".cmt", ".t88"), "retroarch", "quasi88", emptyList(), "pc88"),
            "pc98" to SystemDefinition("pc98", "NEC PC-9801", listOf("pc98", "pc-98"), listOf(".d98", ".hdi", ".fdi", ".98d"), "retroarch", "np2kai", emptyList(), "pc98"),
            "x1" to SystemDefinition("x1", "Sharp X1", listOf("x1"), listOf(".d88", ".dx1", ".2d", ".tap"), "retroarch", "x1", emptyList(), "x1"),
            "x68000" to SystemDefinition("x68000", "Sharp X68000", listOf("x68000"), listOf(".dim", ".img", ".d88", ".88d", ".hdm", ".xdf"), "retroarch", "px68k", emptyList(), "x68000"),
            "fm7" to SystemDefinition("fm7", "Fujitsu FM-7", listOf("fm7"), listOf(".d77", ".d88", ".t77"), "retroarch", "mame", emptyList(), "fm7"),
            "fmtowns" to SystemDefinition("fmtowns", "FM Towns", listOf("fmtowns", "fmtownsux"), listOf(".iso", ".bin", ".cue"), "retroarch", "mame", emptyList(), "fmtowns"),

            // ---------- DOS / PC ----------
            "dos" to SystemDefinition("dos", "DOS", listOf("dos", "pc", "windows"), listOf(".conf", ".exe", ".bat", ".com", ".zip", ".7z"), "retroarch", "dosbox_pure", emptyList(), "dos"),
            "scummvm" to SystemDefinition("scummvm", "ScummVM", listOf("scummvm"), listOf(".svm", ".scummvm", ".zip"), "retroarch", "scummvm", emptyList(), "scummvm"),

            // ---------- Misc consoles / handhelds ----------
            "colecovision" to SystemDefinition("colecovision", "ColecoVision", listOf("colecovision", "coleco"), listOf(".col", ".bin", ".rom"), "retroarch", "bluemsx", emptyList(), "colecovision"),
            "intellivision" to SystemDefinition("intellivision", "Intellivision", listOf("intellivision", "intv"), listOf(".int", ".bin", ".rom"), "retroarch", "freeintv", listOf("exec.bin", "grom.bin"), "intellivision"),
            "3do" to SystemDefinition("3do", "3DO", listOf("3do", "3do interactive"), listOf(".iso", ".bin", ".cue", ".chd"), "retroarch", "opera", listOf("panafz10.bin"), "3do"),
            "vectrex" to SystemDefinition("vectrex", "Vectrex", listOf("vectrex"), listOf(".vec", ".bin"), "retroarch", "vecx", emptyList(), "vectrex"),
            "odyssey2" to SystemDefinition("odyssey2", "Magnavox Odyssey²", listOf("odyssey2", "videopac", "videopacplus", "o2em"), listOf(".bin", ".rom"), "retroarch", "o2em", listOf("o2rom.bin"), "odyssey2"),
            "channelf" to SystemDefinition("channelf", "Fairchild Channel F", listOf("channelf"), listOf(".bin", ".rom"), "retroarch", "freechaf", emptyList(), "channelf"),
            "supervision" to SystemDefinition("supervision", "Watara Supervision", listOf("supervision", "watara"), listOf(".sv", ".bin"), "retroarch", "potator", emptyList(), "supervision"),
            "gamecom" to SystemDefinition("gamecom", "Tiger Game.com", listOf("gamecom"), listOf(".tgc", ".bin"), "retroarch", "mame", emptyList(), "gamecom"),
            "megaduck" to SystemDefinition("megaduck", "Mega Duck", listOf("megaduck"), listOf(".bin"), "retroarch", "sameduck", emptyList(), "megaduck"),
            "gamate" to SystemDefinition("gamate", "Gamate", listOf("gamate"), listOf(".bin"), "retroarch", "mame", emptyList(), "gamate"),
            "gamepock" to SystemDefinition("gamepock", "Epoch Game Pocket", listOf("gamepock"), listOf(".bin"), "retroarch", "mame", emptyList(), "gamepock"),
            "cdi" to SystemDefinition("cdi", "Philips CD-i", listOf("cdi", "cdimono1"), listOf(".chd", ".iso", ".cue", ".bin"), "retroarch", "same_cdi", emptyList(), "cdi"),
            "supracan" to SystemDefinition("supracan", "Super A'Can", listOf("supracan"), listOf(".bin"), "retroarch", "mame", emptyList(), "supracan"),
            "mac" to SystemDefinition("mac", "Macintosh", listOf("mac", "macintosh", "vmac"), listOf(".dsk", ".img", ".hdv", ".iso"), "retroarch", "minivmac", emptyList(), "mac"),
            "palm" to SystemDefinition("palm", "Palm OS", listOf("palm"), listOf(".prc", ".pdb", ".zip", ".img"), "retroarch", "mu", emptyList(), "palm"),
            "ti99" to SystemDefinition("ti99", "TI-99/4A", listOf("ti99"), listOf(".ctg", ".bin", ".rpk"), "retroarch", "ti99", emptyList(), "ti99"),
            "oric" to SystemDefinition("oric", "Tangerine Oric", listOf("oric", "tanodragon"), listOf(".dsk", ".tap"), "retroarch", "mame", emptyList(), "oric"),
            "thomson" to SystemDefinition("thomson", "Thomson", listOf("thomson", "to8", "mo5"), listOf(".fd", ".k7", ".m7", ".rom"), "retroarch", "theodore", emptyList(), "thomson"),
            "samcoupe" to SystemDefinition("samcoupe", "Sam Coupé", listOf("samcoupe"), listOf(".dsk", ".mgt"), "retroarch", "simcoupe", emptyList(), "samcoupe"),
            "trs80" to SystemDefinition("trs80", "TRS-80", listOf("trs-80", "trs80", "coco", "coco3"), listOf(".ccc", ".dsk", ".cas"), "retroarch", "mame", emptyList(), "trs80"),

            // ---------- Fantasy consoles ----------
            "pico8" to SystemDefinition("pico8", "PICO-8", listOf("pico-8", "pico8"), listOf(".p8", ".png"), "retroarch", "fake08", emptyList(), "pico8"),
            "tic80" to SystemDefinition("tic80", "TIC-80", listOf("tic-80", "tic80"), listOf(".tic"), "retroarch", "tic80", emptyList(), "tic80"),
            "wasm4" to SystemDefinition("wasm4", "WASM-4", listOf("wasm4"), listOf(".wasm"), "retroarch", "wasm4", emptyList(), "wasm4"),
            "vircon32" to SystemDefinition("vircon32", "Vircon32", listOf("vircon32"), listOf(".v32"), "retroarch", "vircon32", emptyList(), "vircon32"),
            "chip8" to SystemDefinition("chip8", "CHIP-8", listOf("chip-8", "chip8"), listOf(".ch8", ".sch", ".xo8"), "retroarch", "chip8", emptyList(), "chip8"),

            // ---------- Other ----------
            "arduboy" to SystemDefinition("arduboy", "Arduboy", listOf("arduboy"), listOf(".hex", ".arduboy"), "retroarch", "arduous", emptyList(), "arduboy"),
            "uzebox" to SystemDefinition("uzebox", "Uzebox", listOf("uzebox"), listOf(".uze"), "retroarch", "uzem", emptyList(), "uzebox"),
            "vmu" to SystemDefinition("vmu", "Dreamcast VMU", listOf("vmu"), listOf(".vms", ".bin"), "retroarch", "vemulator", emptyList(), "vmu"),
            "scv" to SystemDefinition("scv", "Super Cassette Vision", listOf("scv"), listOf(".bin", ".0"), "retroarch", "mame", emptyList(), "scv"),
            "advision" to SystemDefinition("advision", "Entex Adventure Vision", listOf("advision"), listOf(".bin"), "retroarch", "mame", emptyList(), "advision"),
            "crvision" to SystemDefinition("crvision", "CreatiVision", listOf("crvision"), listOf(".bin", ".rom"), "retroarch", "mame", emptyList(), "crvision"),
            "vc4000" to SystemDefinition("vc4000", "Interton VC 4000", listOf("vc4000"), listOf(".bin"), "retroarch", "mame", emptyList(), "vc4000"),
            "pv1000" to SystemDefinition("pv1000", "Casio PV-1000", listOf("pv1000"), listOf(".bin"), "retroarch", "mame", emptyList(), "pv1000"),
            "apfm1000" to SystemDefinition("apfm1000", "APF MP-1000", listOf("apfm1000", "apf"), listOf(".bin"), "retroarch", "mame", emptyList(), "apfm1000"),
            "arcadia" to SystemDefinition("arcadia", "Emerson Arcadia 2001", listOf("arcadia"), listOf(".bin"), "retroarch", "mame", emptyList(), "arcadia"),
            "astrocade" to SystemDefinition("astrocade", "Bally Astrocade", listOf("astrocde", "astrocade"), listOf(".bin"), "retroarch", "mame", emptyList(), "astrocade"),
            "gametank" to SystemDefinition("gametank", "Game Tank", listOf("gametank"), listOf(".gtr"), "retroarch", "gametank", emptyList(), "gametank"),
            "gp32" to SystemDefinition("gp32", "GamePark GP32", listOf("gp32"), listOf(".smc"), "retroarch", "mame", emptyList(), "gp32"),
            "vsmile" to SystemDefinition("vsmile", "VTech V.Smile", listOf("vsmile"), listOf(".zip", ".bin"), "retroarch", "mame", emptyList(), "vsmile"),
            "socrates" to SystemDefinition("socrates", "VTech Socrates", listOf("socrates"), listOf(".bin"), "retroarch", "mame", emptyList(), "socrates"),
            "gmaster" to SystemDefinition("gmaster", "Hartung Game Master", listOf("gmaster"), listOf(".bin"), "retroarch", "mame", emptyList(), "gmaster"),
            "multivision" to SystemDefinition("multivision", "Tsukuda Multivision", listOf("multivision"), listOf(".bin"), "retroarch", "mame", emptyList(), "multivision"),
            "j2me" to SystemDefinition("j2me", "Java ME", listOf("j2me", "freej2me", "java"), listOf(".jar"), "retroarch", "freej2me", emptyList(), "j2me"),
            "openbor" to SystemDefinition("openbor", "OpenBOR", listOf("openbor"), listOf(".pak"), "retroarch", "openbor", emptyList(), "openbor"),

            // ---------- Ports / game engines ----------
            "ports" to SystemDefinition("ports", "Ports", listOf("ports", "port"), listOf(".pak", ".wad", ".pk3", ".sh"), "standalone", null, emptyList(), "ports"),
            "doom" to SystemDefinition("doom", "Doom", listOf("doom", "prboom", "gzdoom", "eduke32"), listOf(".wad", ".pk3", ".pk7", ".lmp"), "standalone", "prboom", emptyList(), "doom"),
            "quake" to SystemDefinition("quake", "Quake", listOf("quake"), listOf(".pak"), "standalone", "tyrquake", emptyList(), "quake")
        )
    }

    private val retroArchPackages = listOf(
        "com.retroarch.aarch64",
        "com.retroarch",
        "com.retroarch.ra32"
    )

    // Filters that only declare scheme="content" (the Citra-family 3DS
    // emulators and Skyline/Strato). A file:// URI won't resolve through the
    // filter for these, so the launch bypasses resolution by targeting the
    // activity that handles the VIEW. These accept a raw file path.
    private val contentSchemeOnlyPackages = setOf(
        "io.github.lime3ds.android",
        "org.azahar_emu.azahar",
        "org.citra.citra_emu",
        "org.citra.citra_emu.canary",
        "org.citra.emu",
        "org.stratoemu.strato",
        "skyline.emu"
    )

    // Yuzu-derived Switch emulators read ROMs via the content resolver and
    // need a content:// document they can stat, so they get a FileProvider URI.
    private val providerUriPackages = setOf(
        "com.antutu.ABenchMark",
        "org.citron.citron_emu",
        "org.citron.citron_emu.ea",
        "org.sudachi.sudachi_emu",
        "org.yuzu.yuzu_emu",
        "dev.suyu.suyu_emu",
        "org.suyu.suyu_emu",
        "dev.eden.eden_emulator",
        "dev.legacy.eden_emulator",
        "org.kenjinx.android"
    )

    // Map of system id -> ordered list of (package, fallback label) pairs.
    // First installed entry wins. The displayed name is read from the installed
    // app itself (falling back to the label here), so rebranded or disguised
    // packages still show the right name. Launch behavior keys off packageName,
    // never the label.
    private val standaloneEmulators: Map<String, List<Pair<String, String>>> = mapOf(
        // ---------- Nintendo ----------
        "nes" to listOf(
            "com.explusalpha.NesEmu" to "NES.emu",
            "com.androidemu.nes" to "NESoid"
        ),
        "fds" to listOf(
            "com.explusalpha.NesEmu" to "NES.emu"
        ),
        "snes" to listOf(
            "com.explusalpha.Snes9xPlus" to "Snes9x EX+"
        ),
        "gb" to listOf(
            "it.dbtecno.pizzaboypro" to "Pizza Boy C Pro",
            "it.dbtecno.pizzaboy" to "Pizza Boy C",
            "com.explusalpha.GbcEmu" to "GBC.emu",
            "com.fastemulator.gbc" to "My OldBoy!",
            "com.sky.SkyEmu" to "SkyEmu",
            "com.pixelrespawn.linkboy" to "Linkboy"
        ),
        "gbc" to listOf(
            "it.dbtecno.pizzaboypro" to "Pizza Boy C Pro",
            "it.dbtecno.pizzaboy" to "Pizza Boy C",
            "com.explusalpha.GbcEmu" to "GBC.emu",
            "com.fastemulator.gbc" to "My OldBoy!",
            "com.sky.SkyEmu" to "SkyEmu",
            "com.pixelrespawn.linkboy" to "Linkboy"
        ),
        "gba" to listOf(
            "it.dbtecno.pizzaboygbapro" to "Pizza Boy GBA Pro",
            "it.dbtecno.pizzaboygba" to "Pizza Boy GBA",
            "com.explusalpha.GbaEmu" to "GBA.emu",
            "com.fastemulator.gba" to "My Boy!",
            "com.sky.SkyEmu" to "SkyEmu",
            "com.pixelrespawn.linkboy" to "Linkboy"
        ),
        "nds" to listOf(
            "com.dsemu.drastic" to "DraStic",
            "me.magnum.melonds" to "melonDS",
            "me.magnum.melonds.nightly" to "melonDS",
            "me.magnum.melonds.dev" to "melonDS",
            "me.magnum.melondualds" to "MelonDualDS",
            "com.hydra.noods" to "NooDS",
            "com.dsmile.emulator" to "DSmile",
            "com.sky.SkyEmu" to "SkyEmu"
        ),
        "3ds" to listOf(
            "org.azahar_emu.azahar" to "Azahar",
            "io.github.lime3ds.android" to "Azahar",
            "io.github.azaharplus.android" to "Azahar Plus",
            "io.github.borked3ds.android" to "Borked3DS",
            "io.github.mandarine3ds.mandarine" to "Mandarine",
            "org.citra.citra_emu" to "Citra",
            "org.citra.citra_emu.canary" to "Citra Canary",
            "org.citra.emu" to "Citra MMJ",
            "com.panda3ds.pandroid" to "Panda3DS",
            "org.lemonade.lemonade_emu" to "Lemonade",
            "org.lemonade.lemonade_emu.canary" to "Lemonade Canary"
        ),
        "n64" to listOf(
            "org.mupen64plusae.v3.fzurita" to "Mupen64Plus FZ",
            "org.mupen64plusae.v3.fzurita.pro" to "Mupen64Plus FZ Pro",
            "org.mupen64plusae.v3.alpha" to "Mupen64Plus AE"
        ),
        "gamecube" to listOf(
            "org.dolphinemu.dolphinemu" to "Dolphin",
            "org.dolphinemu.handheld" to "Dolphin Handheld",
            "org.mm.jr" to "Dolphin MMJR",
            "org.dolphinemu.mmjr" to "Dolphin MMJR2",
            "org.dolphinemu.mmjr3" to "Dolphin MMJR3",
            "org.dolphin.ishiirukadark" to "Dolphin Ishiiruka",
            "org.dolphinemu.primehack" to "PrimeHack",
            "com.joeyos.dolphinemu" to "DolphinCS"
        ),
        "wii" to listOf(
            "org.dolphinemu.dolphinemu" to "Dolphin",
            "org.dolphinemu.handheld" to "Dolphin Handheld",
            "org.mm.jr" to "Dolphin MMJR",
            "org.dolphinemu.mmjr" to "Dolphin MMJR2",
            "org.dolphinemu.mmjr3" to "Dolphin MMJR3",
            "org.dolphin.ishiirukadark" to "Dolphin Ishiiruka",
            "org.dolphinemu.primehack" to "PrimeHack",
            "com.joeyos.dolphinemu" to "DolphinCS"
        ),
        "switch" to listOf(
            "org.citron.citron_emu" to "Citron",
            "org.citron.citron_emu.ea" to "Citron",
            "com.antutu.ABenchMark" to "Citron",
            "org.sudachi.sudachi_emu" to "Sudachi",
            "dev.eden.eden_emulator" to "Eden",
            "dev.legacy.eden_emulator" to "Eden",
            "dev.suyu.suyu_emu" to "Suyu",
            "org.suyu.suyu_emu" to "Suyu",
            "org.stratoemu.strato" to "Strato",
            "skyline.emu" to "Skyline",
            "org.yuzu.yuzu_emu" to "Yuzu",
            "org.kenjinx.android" to "Kenji-NX"
        ),
        "wiiu" to listOf(
            "info.cemu.cemu" to "Cemu"
        ),

        // ---------- Sony ----------
        "psx" to listOf(
            "com.github.stenzek.duckstation" to "DuckStation",
            "org.duckstation.android" to "DuckStation",
            "com.epsxe.ePSXe" to "ePSXe",
            "com.emulator.fpse" to "FPse",
            "com.emulator.fpse64" to "FPse64",
            "com.nanodata.armsx" to "ARMSX1"
        ),
        "ps2" to listOf(
            "xyz.aethersx2.android" to "AetherSX2",
            "come.nanodata.armsx2" to "ARMSX2",
            "com.armsx2" to "ARMSX2",
            "com.virtualapplications.play" to "Play!",
            "com.sbro.emucorex" to "EmuCoreX"
        ),
        "psp" to listOf(
            "org.ppsspp.ppsspp" to "PPSSPP",
            "org.ppsspp.ppssppgold" to "PPSSPP Gold",
            "org.ppsspp.ppsspplegacy" to "PPSSPP"
        ),
        "psvita" to listOf(
            "org.vita3k.emulator" to "Vita3K",
            "org.vita3k.emulator.ikhoeyZX" to "Vita3K ZX",
            "com.sbro.emucorev" to "EmuCoreV"
        ),
        "ps3" to listOf(
            "aenu.aps3e" to "aPS3e",
            "aenu.aps3e.premium" to "aPS3e Premium",
            "net.rpcsx" to "RPCSX",
            "net.rpcsx.clanker" to "RPCSX",
            "com.armsx3" to "ARMSX3",
            "com.sbro.emucorec" to "EmuCoreC"
        ),

        // ---------- Microsoft ----------
        "xbox" to listOf(
            "com.izzy2lost.x1box" to "X1 BOX",
            "emu.xbox.og" to "X-OG Mobile",
            "com.rfandango.haku_x" to "hakuX",
            "Ali.Xanite" to "Xenra",
            "Ali.Xanite.green" to "Xenra"
        ),
        "xbox360" to listOf(
            "aenu.ax360e" to "ax360e",
            "aenu.ax360e.free" to "ax360e",
            "xendroid.compose" to "XenDroid",
            "emu.x360mobile.com" to "X360 Mobile",
            "emu.x360.mobile" to "X360 Mobile",
            "emu.x360mobile.controller" to "X360 Mobile"
        ),

        // ---------- Sega ----------
        "genesis" to listOf(
            "com.explusalpha.MdEmu" to "MD.emu",
            "com.androidemu.gens" to "Gensoid",
            "it.dbtecno.pizzaboyscpro" to "Pizza Boy SC Pro"
        ),
        "sms" to listOf(
            "com.fms.mg" to "MasterGear"
        ),
        "gamegear" to listOf(
            "com.fms.mg" to "MasterGear"
        ),
        "saturn" to listOf(
            "org.devmiyax.yabasanshioro2" to "YabaSanshiro 2",
            "org.devmiyax.yabasanshioro2.pro" to "YabaSanshiro 2 Pro",
            "org.uoyabause.android" to "YabaSanshiro",
            "com.explusalpha.SaturnEmu" to "Saturn.emu"
        ),
        "dc" to listOf(
            "com.flycast.emulator" to "Flycast",
            "io.recompiled.redream" to "Redream"
        ),
        "naomi" to listOf(
            "com.flycast.emulator" to "Flycast"
        ),

        // ---------- NEC ----------
        "pce" to listOf(
            "com.PceEmu" to "PCE.emu",
            "com.explusalpha.PceEmu" to "PCE.emu"
        ),

        // ---------- Atari ----------
        "atari2600" to listOf(
            "com.explusalpha.A2600Emu" to "2600.emu"
        ),
        "lynx" to listOf(
            "com.explusalpha.LynxEmu" to "Lynx.emu"
        ),

        // ---------- SNK ----------
        "neogeo" to listOf(
            "com.explusalpha.NeoEmu" to "NEO.emu"
        ),
        "ngpc" to listOf(
            "com.explusalpha.NgpEmu" to "NGP.emu"
        ),

        // ---------- Arcade ----------
        "mame" to listOf(
            "com.seleuco.mame4droid" to "MAME4droid",
            "com.seleuco.mame4d2024" to "MAME4droid 2024"
        ),

        // ---------- Computers / misc ----------
        "c64" to listOf(
            "com.explusalpha.C64Emu" to "C64.emu"
        ),
        "msx" to listOf(
            "com.explusalpha.MsxEmu" to "MSX.emu"
        ),
        "msx2" to listOf(
            "com.explusalpha.MsxEmu" to "MSX.emu"
        ),
        "wonderswan" to listOf(
            "com.explusalpha.SwanEmu" to "Swan.emu"
        ),
        "virtualboy" to listOf(
            "com.simongellis.vvb" to "Virtual Virtual Boy"
        ),
        "pico8" to listOf(
            "io.wip.pico8" to "PICO-8"
        ),
        "j2me" to listOf(
            "ru.playsoftware.j2meloader" to "J2ME Loader",
            "ru.woesss.j2meloader" to "J2ME Loader"
        ),

        // ---------- Ports / game engines ----------
        "ports" to listOf(
            "org.openbor.engine" to "OpenBOR",
            "com.opentouchgaming.deltatouch" to "Delta Touch",
            "com.opentouchgaming.quadtouch" to "Quad Touch",
            "is.xyz.omw" to "OpenMW",
            "is.xyz.omw.nightly" to "OpenMW",
            "org.diasurgical.devilutionx" to "DevilutionX",
            "org.solarus_games.solarus" to "Solarus",
            "ru.wohlsoft.thextech.fdroid" to "TheXTech",
            "org.easyrpg.player" to "EasyRPG Player",
            "com.karin.idTech4Amm" to "idTech4A++"
        ),
        "doom" to listOf(
            "com.opentouchgaming.deltatouch" to "Delta Touch"
        ),
        "quake" to listOf(
            "com.opentouchgaming.quadtouch" to "Quad Touch"
        )
    )

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    /**
     * The app's own display name, so a rebranded or disguised package (e.g.
     * Citron shipping as com.antutu.ABenchMark) still shows the right name.
     */
    private fun installedLabel(packageName: String): String? = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
            .takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    private fun findInstalledRetroArch(): String? =
        retroArchPackages.firstOrNull { isPackageInstalled(it) }

    private fun getDefaultEmulatorConfig(def: SystemDefinition): EmulatorConfig {
        val standalones = standaloneEmulators[def.id]
        if (standalones != null) {
            val found = standalones.firstOrNull { isPackageInstalled(it.first) }
            if (found != null) {
                return EmulatorConfig(
                    type = installedLabel(found.first) ?: found.second,
                    packageName = found.first,
                    core = null
                )
            }
        }

        val raPackage = findInstalledRetroArch()
        if (raPackage != null) {
            return EmulatorConfig(
                type = installedLabel(raPackage) ?: "RetroArch",
                packageName = raPackage,
                core = def.core
            )
        }

        // Nothing suitable is installed. Naming a package anyway would make the
        // system look configured and then fail at launch with nothing to show
        // for it, so leave the package null and let the player audit flag it.
        return when (def.emulator) {
            "retroarch" -> EmulatorConfig(type = "RetroArch", packageName = null, core = def.core)
            else -> EmulatorConfig(
                type = standalones?.firstOrNull()?.second ?: "RetroArch",
                packageName = null,
                core = null
            )
        }
    }

    override suspend fun clearCache() {
        localDataSource.clearCache()
        _library.value = Library.EMPTY
    }

    override suspend fun setScraperCredentials(username: String, password: String) {
        localDataSource.setScraperAccount("$username:$password")
    }

    override suspend fun scrapeSystem(
        systemId: String,
        onProgress: ((gameName: String, current: Int, total: Int) -> Unit)?
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val library = _library.value
            val games = library.gamesBySystem[systemId] ?: return@withContext Result.success(0)
            var scraped = 0
            val downloadSemaphore = Semaphore(4)
            val titleOnly = titleOnlyRomPaths()

            val chunks = games.chunked(4)
            var processed = 0

            for (chunk in chunks) {
                data class ScrapeResult(val game: Game, val info: ScrapedGame)
                val results = mutableListOf<ScrapeResult>()

                for (game in chunk) {
                    processed++
                    onProgress?.invoke(game.name, processed, games.size)
                    if (game.boxArtPath != null || game.path in titleOnly) continue

                    val info = scraperService.scrapeGame(File(game.path), systemId, scrapeRomName(File(game.path))) ?: continue
                    results.add(ScrapeResult(game, info))
                    delay(250)
                }

                coroutineScope {
                    results.map { (game, info) ->
                        async {
                            downloadSemaphore.acquire()
                            try {
                                // A title and metadata are worth keeping even
                                // when a game has no box-2D art: arcade sets are
                                // frequently art-less but well named, and without
                                // this they keep their cryptic filenames.
                                val localPath = info.boxArtUrl?.let {
                                    scraperService.downloadBoxArt(it, systemId, game.name)
                                }
                                if (localPath == null && info.title == null) return@async

                                val updatedGame = game.copy(
                                    name = info.title ?: game.name,
                                    boxArtPath = localPath,
                                    metadata = GameMetadata(
                                        description = info.description,
                                        genre = info.genre,
                                        developer = info.developer,
                                        publisher = info.publisher,
                                        releaseDate = info.releaseDate,
                                        players = info.players,
                                        rating = info.rating
                                    )
                                )
                                updateGameInLibrary(systemId, updatedGame)
                                boxArtDao.upsert(BoxArtEntry(
                                    romPath = game.path,
                                    systemId = systemId,
                                    gameName = updatedGame.name,
                                    artPath = localPath.orEmpty(),
                                    description = info.description,
                                    genre = info.genre,
                                    developer = info.developer,
                                    publisher = info.publisher,
                                    releaseDate = info.releaseDate,
                                    players = info.players,
                                    rating = info.rating
                                ))
                                scraped++
                            } finally {
                                downloadSemaphore.release()
                            }
                        }
                    }.awaitAll()
                }
            }

            localDataSource.saveLibraryCache(_library.value)
            Result.success(scraped)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun scrapeAll(
        onProgress: ((gameName: String, systemName: String, current: Int, total: Int) -> Unit)?
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val library = _library.value
            val allGames = library.gamesBySystem.entries.flatMap { (sysId, games) ->
                games.map { sysId to it }
            }
            var scraped = 0
            val downloadSemaphore = Semaphore(4)
            val titleOnly = titleOnlyRomPaths()

            // Process in chunks: lookup API sequentially (rate limited), download images in parallel
            val chunks = allGames.chunked(4)
            var processed = 0

            for (chunk in chunks) {
                // Phase 1: API lookups (sequential, 250ms apart)
                data class ScrapeResult(
                    val systemId: String,
                    val game: Game,
                    val info: ScrapedGame
                )
                val results = mutableListOf<ScrapeResult>()

                for ((systemId, game) in chunk) {
                    processed++
                    val system = library.systems.find { it.id == systemId }
                    val systemName = system?.name ?: systemId
                    onProgress?.invoke(game.name, systemName, processed, allGames.size)

                    if (game.boxArtPath != null || game.path in titleOnly) continue

                    val info = scraperService.scrapeGame(File(game.path), systemId, scrapeRomName(File(game.path))) ?: continue
                    results.add(ScrapeResult(systemId, game, info))
                    delay(250)
                }

                // Phase 2: Download images in parallel (CDN, no rate limit)
                coroutineScope {
                    results.map { (systemId, game, info) ->
                        async {
                            downloadSemaphore.acquire()
                            try {
                                // A title and metadata are worth keeping even
                                // when a game has no box-2D art: arcade sets are
                                // frequently art-less but well named, and without
                                // this they keep their cryptic filenames.
                                val localPath = info.boxArtUrl?.let {
                                    scraperService.downloadBoxArt(it, systemId, game.name)
                                }
                                if (localPath == null && info.title == null) return@async

                                val updatedGame = game.copy(
                                    name = info.title ?: game.name,
                                    boxArtPath = localPath,
                                    metadata = GameMetadata(
                                        description = info.description,
                                        genre = info.genre,
                                        developer = info.developer,
                                        publisher = info.publisher,
                                        releaseDate = info.releaseDate,
                                        players = info.players,
                                        rating = info.rating
                                    )
                                )
                                updateGameInLibrary(systemId, updatedGame)
                                boxArtDao.upsert(BoxArtEntry(
                                    romPath = game.path,
                                    systemId = systemId,
                                    gameName = updatedGame.name,
                                    artPath = localPath.orEmpty(),
                                    description = info.description,
                                    genre = info.genre,
                                    developer = info.developer,
                                    publisher = info.publisher,
                                    releaseDate = info.releaseDate,
                                    players = info.players,
                                    rating = info.rating
                                ))
                                scraped++
                            } finally {
                                downloadSemaphore.release()
                            }
                        }
                    }.awaitAll()
                }
            }

            localDataSource.saveLibraryCache(_library.value)
            Result.success(scraped)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * ROMs ScreenScraper already matched but had no box art for. They have no
     * art to show, so without this every scrape looks them up again and
     * counts them as newly scraped.
     */
    private suspend fun titleOnlyRomPaths(): Set<String> =
        boxArtDao.getAll().filter { it.artPath.isBlank() }.mapTo(HashSet()) { it.romPath }

    private fun updateGameInLibrary(systemId: String, updatedGame: Game) {
        val current = _library.value
        val updatedGames = current.gamesBySystem.toMutableMap()
        updatedGames[systemId] = (updatedGames[systemId] ?: emptyList()).map { g ->
            if (g.path == updatedGame.path) updatedGame else g
        }
        _library.value = current.copy(gamesBySystem = updatedGames)
    }

    private data class SystemDefinition(
        val id: String,
        val name: String,
        val folderNames: List<String>,
        val extensions: List<String>,
        val emulator: String,
        val core: String?,
        val bios: List<String>,
        val theme: String
    )

    /** A launchable entry found on disk: a ROM file, or a folder that is one game. */
    private class RomCandidate(val file: File, val title: String)

    companion object {
        const val ALL_EVENTS = FileObserver.ALL_EVENTS
        val ARCHIVE_EXTENSIONS = setOf(".zip", ".7z", ".rar")
        // Levels below a system folder that are searched for ROMs.
        const val MAX_SCAN_DEPTH = 6
        val SKIP_DIRS = setOf(
            "bios", "images", "imgs", "media", "manuals", "videos", "video",
            "screenshots", "marquees", "box", "boxart", "cover", "covers",
            "downloaded_images", "gamelist", "cheats", "saves", "savestates",
            "states", "patches", "overlays", "shaders", "textures",
            // Frontend media folders (ES-DE, Skraper) and Switch extras that
            // aren't standalone games.
            "manual", "music", "snap", "snaps", "wheel", "fanart", "titlescreens",
            "miximages", "3dboxes", "backcovers", "physicalmedia", "thumbnails",
            "update", "updates", "dlc", "dlcs", "patch", "addon", "addons", "add-ons",
            "title updates", "titleupdates"
        )
        // Systems where installable updates/DLC/patches share the base ROM
        // extension (.nsp/.xci, .cia, .wua/.wud, .pkg, .vpk, etc.).
        val UPDATE_CAPABLE_SYSTEMS = setOf(
            "switch", "3ds", "wiiu", "wii", "ps3", "psvita", "psp", "xbox360", "xbox"
        )
        private val SWITCH_TITLE_ID = Regex("(?<![0-9a-fA-F])0100([0-9a-fA-F]{12})(?![0-9a-fA-F])")
        private val NINTENDO_3DS_ADDON_ID = Regex("(?<![0-9a-fA-F])000400(0e|8c)[0-9a-fA-F]{8}(?![0-9a-fA-F])", RegexOption.IGNORE_CASE)
        private val NINTENDO_3DS_BASE_ID = Regex("(?<![0-9a-fA-F])00040000[0-9a-fA-F]{8}(?![0-9a-fA-F])", RegexOption.IGNORE_CASE)
        private val WIIU_ADDON_ID = Regex("(?<![0-9a-fA-F])000500(0e|0c)[0-9a-fA-F]{8}(?![0-9a-fA-F])", RegexOption.IGNORE_CASE)
        private val WIIU_BASE_ID = Regex("(?<![0-9a-fA-F])00050000[0-9a-fA-F]{8}(?![0-9a-fA-F])", RegexOption.IGNORE_CASE)
        // Unambiguous bracket/paren tags that always mark an update/DLC/add-on.
        private val BRACKETED_ADDON_TAG = Regex(
            "[\\[(](?:[^\\])]*\\b)?(?:upd|update|updates|dlc|add-?on|title[\\s._-]?update|tu\\d+|hotfix|language[\\s._-]?pack|voice[\\s._-]?pack)(?:\\b[^\\])]*)?[\\])]",
            RegexOption.IGNORE_CASE
        )
        // Separator-delimited update/DLC/patch tokens for update-capable systems.
        private val SEPARATOR_ADDON_TOKEN = Regex(
            "(?:[\\s._\\-\\[(])(?:upd|update|updates|dlc|add-?on|patch|title[\\s._-]?update|hotfix)(?=[\\s._\\-\\])]|\\d|$)",
            RegexOption.IGNORE_CASE
        )
        private val ADDON_DIR_REGEX = Regex(
            "(?:[\\[(][^\\])]*(?:\\b(?:upd|update|updates|dlc|dlcs|patch|patches|add-?ons?)\\b)[^\\])]*[\\])])|(?:(?:^|[\\s._-])(?:updates?|dlcs?|patches|add-?ons?)$)",
            RegexOption.IGNORE_CASE
        )
        private val BASE_TAG = Regex("[\\[(]\\s*(?:base|v0)\\s*[\\])]", RegexOption.IGNORE_CASE)
        private val SWITCH_NONZERO_VERSION = Regex("\\[v(\\d+)]", RegexOption.IGNORE_CASE)
        private val SEMVER_VERSION_TAG = Regex("[\\[(]v\\d+\\.\\d+(?:\\.\\d+)?[\\])]", RegexOption.IGNORE_CASE)
        // Folders that hold a game's files but are never named after it.
        val CONTAINER_DIRS = setOf("code", "content", "meta", "ps3_game", "usrdir", "sce_sys")
        val GENERIC_ROM_NAME = Regex(
            "(disc|disk|cd|gd|dvd|game|rom|image|default|eboot|boot|main|track)[\\s_-]*\\d*",
            RegexOption.IGNORE_CASE
        )
        val DISC_TAG = Regex("\\((?:Disc|Disk|CD)\\s*(\\d+)(?:\\s*of\\s*\\d+)?\\)", RegexOption.IGNORE_CASE)
        val SHEET_EXTENSIONS = setOf("cue", "gdi", "ccd", "m3u")
        const val MAX_SHEET_BYTES = 64 * 1024L
        val CUE_FILE = Regex("^\\s*FILE\\s+\"?(.+?)\"?\\s+\\S+\\s*$", RegexOption.IGNORE_CASE)
        val GDI_TRACK = Regex("^\\s*\\d+\\s+\\d+\\s+\\d+\\s+\\d+\\s+(?:\"([^\"]+)\"|(\\S+))")
        val DOS_RUNNABLE = setOf("conf", "bat", "exe", "com")
        val DOS_HELPERS = setOf(
            "setup", "install", "installer", "uninstal", "uninstall", "config",
            "setsound", "sound", "readme", "dos4gw", "cwsdpmi"
        )
        val SKIP_FILES = setOf(
            "gamelist.xml", "systeminfo.txt", "metadata.txt", "_info.txt",
            "desktop.ini", "thumbs.db", ".ds_store"
        )

        internal fun isAddonDirectory(dirName: String): Boolean {
            return ADDON_DIR_REGEX.containsMatchIn(dirName)
        }

        /**
         * Returns true when [fileName] is a non-bootable update, DLC, patch, or
         * add-on file that shares the same extension as a bootable ROM.
         */
        internal fun isNonBootableAddonFile(fileName: String, systemId: String): Boolean {
            val stem = fileName.substringBeforeLast('.')

            // Deterministic Nintendo Title ID checks first.
            when (systemId) {
                "switch" -> {
                    val match = SWITCH_TITLE_ID.find(stem)
                    if (match != null) {
                        val suffix = match.groupValues[1].takeLast(3)
                        // Base games end in 000; 800 is always an update and
                        // anything else is DLC.
                        if (suffix != "000") return true
                    }
                }
                "3ds" -> if (NINTENDO_3DS_ADDON_ID.containsMatchIn(stem)) return true
                "wiiu" -> if (WIIU_ADDON_ID.containsMatchIn(stem)) return true
            }

            if (BRACKETED_ADDON_TAG.containsMatchIn(stem)) return true
            if (systemId in UPDATE_CAPABLE_SYSTEMS && SEPARATOR_ADDON_TOKEN.containsMatchIn(stem)) {
                return true
            }
            return false
        }

        /**
         * Ranks same-title ROM candidates so a bootable base game always beats
         * an untagged update/versioned file when both exist for the same game.
         */
        internal fun bootableBaseScore(fileName: String, systemId: String): Int {
            val stem = fileName.substringBeforeLast('.')
            val ext = fileName.substringAfterLast('.', "").lowercase()
            var score = 0

            if (BASE_TAG.containsMatchIn(stem)) score += 100
            when (systemId) {
                "switch" -> {
                    val tid = SWITCH_TITLE_ID.find(stem)
                    if (tid != null && tid.groupValues[1].endsWith("000")) score += 100
                    if (ext == "xci" || ext == "xcz") score += 20
                    val ver = SWITCH_NONZERO_VERSION.find(stem)?.groupValues?.get(1)?.toLongOrNull()
                    if (ver != null && ver >= 65536L) score -= 50
                }
                "3ds" -> if (NINTENDO_3DS_BASE_ID.containsMatchIn(stem)) score += 100
                "wiiu" -> if (WIIU_BASE_ID.containsMatchIn(stem)) score += 100
            }
            if (SEMVER_VERSION_TAG.containsMatchIn(stem)) score -= 25
            return score
        }

        /**
         * Updates the `originalScannedPath -> customPath` override map when a
         * game's path changes from [oldPath] to [newPath], preserving the
         * original scanned key across chained edits and dropping the override
         * if the user reverts back to the original scanned path.
         */
        internal fun recordPathOverride(
            existing: Map<String, String>,
            oldPath: String,
            newPath: String
        ): Map<String, String> {
            if (oldPath == newPath) return existing
            val mutable = existing.toMutableMap()
            val priorOriginal = mutable.entries.firstOrNull { it.value == oldPath }?.key
            if (priorOriginal != null) {
                if (priorOriginal == newPath) {
                    mutable.remove(priorOriginal)
                } else {
                    mutable[priorOriginal] = newPath
                }
            } else {
                mutable[oldPath] = newPath
            }
            return mutable
        }
    }
}
