package com.openzeekr.app.applang

import org.junit.Assert.assertEquals
import org.junit.Test

class AppLanguageTest {

    @Test
    fun `normalizeTag maps regional variants to clean en es or system tags`() {
        assertEquals(AppLanguageManager.TAG_SYSTEM, AppLanguageManager.normalizeTag(""))
        assertEquals(AppLanguageManager.TAG_SYSTEM, AppLanguageManager.normalizeTag("   "))
        assertEquals(AppLanguageManager.TAG_ENGLISH, AppLanguageManager.normalizeTag("en"))
        assertEquals(AppLanguageManager.TAG_ENGLISH, AppLanguageManager.normalizeTag("en-US"))
        assertEquals(AppLanguageManager.TAG_SPANISH, AppLanguageManager.normalizeTag("es"))
        assertEquals(AppLanguageManager.TAG_SPANISH, AppLanguageManager.normalizeTag("es-MX"))
        assertEquals("fr", AppLanguageManager.normalizeTag("fr"))
    }
}
