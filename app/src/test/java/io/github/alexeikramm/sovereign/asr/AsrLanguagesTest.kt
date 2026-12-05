package io.github.alexeikramm.sovereign.asr

import io.github.alexeikramm.sovereign.data.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrLanguagesTest {

    @Test
    fun `pinned ordering puts auto, english, and russian first`() {
        assertEquals(AppSettings.LANGUAGE_AUTO, AsrLanguages.ALL[0].code)
        assertEquals("en", AsrLanguages.ALL[1].code)
        assertEquals("ru", AsrLanguages.ALL[2].code)
    }

    @Test
    fun `all codes are unique and lowercase`() {
        val codes = AsrLanguages.ALL.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        assertTrue(codes.all { it == it.lowercase() && it.isNotBlank() })
    }

    @Test
    fun `byCode resolves exact, locale-qualified, underscore, and mixed-case values`() {
        assertEquals(AsrLanguages.ENGLISH, AsrLanguages.byCode("en"))
        assertEquals(AsrLanguages.ENGLISH, AsrLanguages.byCode("en-US"))
        assertEquals(AsrLanguages.ENGLISH, AsrLanguages.byCode("EN_GB"))
        assertEquals(AsrLanguages.RUSSIAN, AsrLanguages.byCode("ru-RU"))
        assertEquals("de", AsrLanguages.byCode("de-DE").code)
        assertEquals("nb", AsrLanguages.byCode("nb-NO").code)
        assertEquals("zh", AsrLanguages.byCode("zh-CN").code)
    }

    @Test
    fun `byCode falls back to auto for null, blank, or unsupported values`() {
        assertEquals(AsrLanguages.AUTO, AsrLanguages.byCode(null))
        assertEquals(AsrLanguages.AUTO, AsrLanguages.byCode(""))
        assertEquals(AsrLanguages.AUTO, AsrLanguages.byCode("   "))
        assertEquals(AsrLanguages.AUTO, AsrLanguages.byCode("auto"))
        assertEquals(AsrLanguages.AUTO, AsrLanguages.byCode("xx-XX"))
        assertEquals(AsrLanguages.AUTO, AsrLanguages.byCode("tlh"))
    }

    @Test
    fun `normalizeForStream returns verified code or auto`() {
        assertEquals("en", AsrLanguages.normalizeForStream("en-US"))
        assertEquals("ru", AsrLanguages.normalizeForStream(" RU "))
        assertEquals("auto", AsrLanguages.normalizeForStream(""))
        assertEquals("auto", AsrLanguages.normalizeForStream("unknown"))
    }

    @Test
    fun `displayLabel omits redundant native name for english and auto`() {
        assertEquals("Auto-detect", AsrLanguages.AUTO.displayLabel)
        assertEquals("English", AsrLanguages.ENGLISH.displayLabel)
        assertEquals("Russian (Русский)", AsrLanguages.RUSSIAN.displayLabel)
    }
}
