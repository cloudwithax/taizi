package com.taizi.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GamePathOverrideTest {

    @Test
    fun `records a new override when path changes`() {
        val result = LibraryRepositoryImpl.recordPathOverride(
            existing = emptyMap(),
            oldPath = "/roms/dos/Doom/setup.exe",
            newPath = "/roms/dos/Doom/doom.exe"
        )
        assertEquals(
            mapOf("/roms/dos/Doom/setup.exe" to "/roms/dos/Doom/doom.exe"),
            result
        )
    }

    @Test
    fun `preserves original scanned key across chained path edits`() {
        val first = LibraryRepositoryImpl.recordPathOverride(
            existing = emptyMap(),
            oldPath = "/roms/psx/game.bin",
            newPath = "/roms/psx/game.cue"
        )
        val second = LibraryRepositoryImpl.recordPathOverride(
            existing = first,
            oldPath = "/roms/psx/game.cue",
            newPath = "/roms/psx/game.chd"
        )
        assertEquals(
            mapOf("/roms/psx/game.bin" to "/roms/psx/game.chd"),
            second
        )
    }

    @Test
    fun `removes override when reverted back to original scanned path`() {
        val first = LibraryRepositoryImpl.recordPathOverride(
            existing = emptyMap(),
            oldPath = "/roms/psx/game.bin",
            newPath = "/roms/psx/game.cue"
        )
        val reverted = LibraryRepositoryImpl.recordPathOverride(
            existing = first,
            oldPath = "/roms/psx/game.cue",
            newPath = "/roms/psx/game.bin"
        )
        assertTrue(reverted.isEmpty())
    }

    @Test
    fun `ignores no-op edit where path is unchanged`() {
        val existing = mapOf("/roms/a.iso" to "/roms/b.iso")
        val result = LibraryRepositoryImpl.recordPathOverride(
            existing = existing,
            oldPath = "/roms/b.iso",
            newPath = "/roms/b.iso"
        )
        assertEquals(existing, result)
    }
}
