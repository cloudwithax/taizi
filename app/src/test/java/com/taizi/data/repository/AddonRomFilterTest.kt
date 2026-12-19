package com.taizi.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonRomFilterTest {

    @Test
    fun `switch title IDs distinguish base, update, and DLC`() {
        assertFalse(
            LibraryRepositoryImpl.isNonBootableAddonFile(
                "Super Mario Odyssey [0100000000010000][v0].nsp",
                "switch"
            )
        )
        assertTrue(
            LibraryRepositoryImpl.isNonBootableAddonFile(
                "Super Mario Odyssey [0100000000010800][v655360].nsp",
                "switch"
            )
        )
        assertTrue(
            LibraryRepositoryImpl.isNonBootableAddonFile(
                "Breath of the Wild [01007EF00011F001][v0].nsp",
                "switch"
            )
        )
    }

    @Test
    fun `3ds and wiiu title IDs filter updates and DLC`() {
        assertFalse(
            LibraryRepositoryImpl.isNonBootableAddonFile(
                "Mario Kart 7 [0004000000030800].cia",
                "3ds"
            )
        )
        assertTrue(
            LibraryRepositoryImpl.isNonBootableAddonFile(
                "Mario Kart 7 [0004000E00030800].cia",
                "3ds"
            )
        )
        assertTrue(
            LibraryRepositoryImpl.isNonBootableAddonFile(
                "Fire Emblem Awakening [0004008C000A0500].cia",
                "3ds"
            )
        )
        assertFalse(
            LibraryRepositoryImpl.isNonBootableAddonFile(
                "Super Smash Bros [0005000010144F00].wua",
                "wiiu"
            )
        )
        assertTrue(
            LibraryRepositoryImpl.isNonBootableAddonFile(
                "Super Smash Bros [0005000E10144F00].wua",
                "wiiu"
            )
        )
        assertTrue(
            LibraryRepositoryImpl.isNonBootableAddonFile(
                "Super Smash Bros [0005000C10144F00].wua",
                "wiiu"
            )
        )
    }

    @Test
    fun `explicit update, patch, and DLC filename tags are filtered`() {
        assertTrue(LibraryRepositoryImpl.isNonBootableAddonFile("Hades [UPD][v196608].nsp", "switch"))
        assertTrue(LibraryRepositoryImpl.isNonBootableAddonFile("Hades (Update 1.0.3).nsp", "switch"))
        assertTrue(LibraryRepositoryImpl.isNonBootableAddonFile("Hades_Update_v1.2.nsp", "switch"))
        assertTrue(LibraryRepositoryImpl.isNonBootableAddonFile("Mario Kart 8 [DLC].nsp", "switch"))
        assertTrue(LibraryRepositoryImpl.isNonBootableAddonFile("GTA V [Update 1.27].pkg", "ps3"))
        assertTrue(LibraryRepositoryImpl.isNonBootableAddonFile("Persona 4 Golden - Patch 1.02.vpk", "psvita"))
        assertTrue(LibraryRepositoryImpl.isNonBootableAddonFile("Halo 3 [TU2].xex", "xbox360"))
    }

    @Test
    fun `legitimate bootable games are not false-positived`() {
        assertFalse(LibraryRepositoryImpl.isNonBootableAddonFile("Patchwork Heroes (USA).iso", "psp"))
        assertFalse(LibraryRepositoryImpl.isNonBootableAddonFile("Super Mario Bros. (USA) (Rev 1).nes", "nes"))
        assertFalse(LibraryRepositoryImpl.isNonBootableAddonFile("Metroid Dread (v2.1.0).xci", "switch"))
        assertFalse(LibraryRepositoryImpl.isNonBootableAddonFile("Hollow Knight.nsp", "switch"))
    }

    @Test
    fun `addon directory names are detected`() {
        assertTrue(LibraryRepositoryImpl.isAddonDirectory("Switch Updates"))
        assertTrue(LibraryRepositoryImpl.isAddonDirectory("Mario Kart 8 [DLC]"))
        assertTrue(LibraryRepositoryImpl.isAddonDirectory("Zelda (Update 1.2.1)"))
        assertFalse(LibraryRepositoryImpl.isAddonDirectory("Mario Kart 8 Deluxe"))
    }

    @Test
    fun `bootable base score prefers base game over untagged versioned update`() {
        val baseScore = LibraryRepositoryImpl.bootableBaseScore(
            "Metroid Dread [v0].nsp",
            "switch"
        )
        val updateScore = LibraryRepositoryImpl.bootableBaseScore(
            "Metroid Dread [v131072].nsp",
            "switch"
        )
        assertTrue(baseScore > updateScore)

        val plainScore = LibraryRepositoryImpl.bootableBaseScore(
            "Hollow Knight.nsp",
            "switch"
        )
        val semverUpdateScore = LibraryRepositoryImpl.bootableBaseScore(
            "Hollow Knight (v1.4.3).nsp",
            "switch"
        )
        assertTrue(plainScore > semverUpdateScore)
    }
}
