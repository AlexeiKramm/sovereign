package io.github.alexeikramm.sovereign.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawSeamBackupTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun `backup without rawSeamContext field imports with default false`() {
        val legacyJson = """{"schemaVersion":1,"settings":{"healingSentencesCount":3,"maxTurns":2}}"""
        val decoded = json.decodeFromString<AppBackup>(legacyJson)
        assertFalse(decoded.settings.rawSeamContext)
        assertEquals(3, decoded.settings.healingSentencesCount)
    }

    @Test
    fun `backup round-trips rawSeamContext when enabled`() {
        val original = AppBackup(settings = SettingsBackup(rawSeamContext = true))
        val encoded = json.encodeToString(AppBackup.serializer(), original)
        val decoded = json.decodeFromString<AppBackup>(encoded)
        assertTrue(decoded.settings.rawSeamContext)
    }
}
