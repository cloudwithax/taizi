package com.taizi.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.taizi.domain.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "taizi_settings")
private val Context.libraryCacheStore: DataStore<Preferences> by preferencesDataStore(name = "library_cache")

/**
 * Local data source for settings and library cache
 */
class LocalDataSource(private val context: Context) {

    // Settings keys
    companion object {
        val ROM_ROOT = stringPreferencesKey("rom_root")
        val CACHE_ENABLED = booleanPreferencesKey("cache_enabled")
        val THEME_ACCENT = stringPreferencesKey("theme_accent")
        val WALLPAPER_BLUR = booleanPreferencesKey("wallpaper_blur")
        val SHOW_BIOS = booleanPreferencesKey("show_bios")
        val FOLDER_DEPTH = intPreferencesKey("folder_depth")
        val AUTO_SCAN_ON_BOOT = booleanPreferencesKey("auto_scan_on_boot")
        val SCRAPER_ENABLED = booleanPreferencesKey("scraper_enabled")
        val SCRAPER_ACCOUNT = stringPreferencesKey("scraper_account")
        val CUSTOM_MAPPINGS = stringPreferencesKey("custom_mappings")
        val EMULATOR_OVERRIDES = stringPreferencesKey("emulator_overrides")
        val CUSTOM_PLAYERS = stringPreferencesKey("custom_players")
        val GAME_PATH_OVERRIDES = stringPreferencesKey("game_path_overrides")
        val LIBRARY_CACHE = stringPreferencesKey("library_cache_json")
        val NOW_PLAYING_SYSTEMS = stringSetPreferencesKey("now_playing_systems")
        val SYSTEMS_LAYOUT = stringPreferencesKey("systems_layout")
        val GAMES_LAYOUT = stringPreferencesKey("games_layout")
    }

    // Settings
    val settings: Flow<Map<Preferences.Key<*>, Any?>> = context.dataStore.data.map { it.asMap() }

    suspend fun setRomRoot(path: String) {
        context.dataStore.edit { it[ROM_ROOT] = path }
    }

    suspend fun setScraperEnabled(enabled: Boolean) {
        context.dataStore.edit { it[SCRAPER_ENABLED] = enabled }
    }

    suspend fun setScraperAccount(account: String) {
        context.dataStore.edit { it[SCRAPER_ACCOUNT] = account }
    }

    suspend fun getScraperAccount(): String? {
        val prefs = context.dataStore.data.first()
        return prefs[SCRAPER_ACCOUNT]
    }

    // Systems whose games open the "Now Playing" guard screen after launch
    suspend fun getNowPlayingSystems(): Set<String> {
        val prefs = context.dataStore.data.first()
        return prefs[NOW_PLAYING_SYSTEMS] ?: emptySet()
    }

    suspend fun setNowPlayingSystems(systemIds: Set<String>) {
        context.dataStore.edit { it[NOW_PLAYING_SYSTEMS] = systemIds }
    }

    // Layout picked for the systems and games screens
    suspend fun getLayout(key: Preferences.Key<String>, default: LibraryLayout): LibraryLayout {
        val prefs = context.dataStore.data.first()
        return prefs[key]?.let { name -> LibraryLayout.entries.find { it.name == name } } ?: default
    }

    suspend fun setLayout(key: Preferences.Key<String>, layout: LibraryLayout) {
        context.dataStore.edit { it[key] = layout.name }
    }

    // Library Cache as JSON
    private val gson = Gson()

     suspend fun getLibraryCache(): Library? {
         val prefs = context.libraryCacheStore.data.first()
         val json = prefs[LIBRARY_CACHE] ?: return null
         return try {
             gson.fromJson(json, Library::class.java)
         } catch (e: Exception) {
             null
         }
     }

    suspend fun saveLibraryCache(library: Library) {
        context.libraryCacheStore.edit { prefs ->
            val json = gson.toJson(library)
            prefs[LIBRARY_CACHE] = json
        }
    }

    suspend fun clearCache() {
        context.libraryCacheStore.edit { it.remove(LIBRARY_CACHE) }
    }

    // User mappings for unknown systems
     suspend fun getCustomMappings(): Map<String, String> {
         val prefs = context.dataStore.data.first()
         val json = prefs[CUSTOM_MAPPINGS] ?: return emptyMap()
         return try {
             val type = object : TypeToken<Map<String, String>>() {}.type
             @Suppress("OVERLOAD_RESOLUTION_AMBIGUITY")
             gson.fromJson(json, type) as? Map<String, String> ?: emptyMap()
         } catch (e: Exception) {
             emptyMap()
         }
     }

    suspend fun saveCustomMappings(mappings: Map<String, String>) {
        context.dataStore.edit { prefs ->
            val json = gson.toJson(mappings)
            prefs[CUSTOM_MAPPINGS] = json
        }
    }

    // Per-system emulator overrides the user picked, keyed by system id. Kept
    // separate from the library cache so a rescan doesn't wipe the choice.
    suspend fun getEmulatorOverrides(): Map<String, EmulatorConfig> {
        val prefs = context.dataStore.data.first()
        val json = prefs[EMULATOR_OVERRIDES] ?: return emptyMap()
        return try {
            val type = object : TypeToken<Map<String, EmulatorConfig>>() {}.type
            @Suppress("OVERLOAD_RESOLUTION_AMBIGUITY")
            gson.fromJson(json, type) as? Map<String, EmulatorConfig> ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    suspend fun saveEmulatorOverrides(overrides: Map<String, EmulatorConfig>) {
        context.dataStore.edit { prefs ->
            prefs[EMULATOR_OVERRIDES] = gson.toJson(overrides)
        }
    }

    // User-added custom players per system id.
    suspend fun getCustomPlayers(): Map<String, List<EmulatorConfig>> {
        val prefs = context.dataStore.data.first()
        val json = prefs[CUSTOM_PLAYERS] ?: return emptyMap()
        return try {
            val type = object : TypeToken<Map<String, List<EmulatorConfig>>>() {}.type
            @Suppress("OVERLOAD_RESOLUTION_AMBIGUITY")
            gson.fromJson(json, type) as? Map<String, List<EmulatorConfig>> ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    suspend fun saveCustomPlayers(players: Map<String, List<EmulatorConfig>>) {
        context.dataStore.edit { prefs ->
            prefs[CUSTOM_PLAYERS] = gson.toJson(players)
        }
    }

    // Per-game file path overrides (original scanned path -> custom path).
    // Kept separate from the library cache so rescans preserve manual path edits.
    suspend fun getGamePathOverrides(): Map<String, String> {
        val prefs = context.dataStore.data.first()
        val json = prefs[GAME_PATH_OVERRIDES] ?: return emptyMap()
        return try {
            val type = object : TypeToken<Map<String, String>>() {}.type
            @Suppress("OVERLOAD_RESOLUTION_AMBIGUITY")
            gson.fromJson(json, type) as? Map<String, String> ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    suspend fun saveGamePathOverrides(overrides: Map<String, String>) {
        context.dataStore.edit { prefs ->
            prefs[GAME_PATH_OVERRIDES] = gson.toJson(overrides)
        }
    }
}
