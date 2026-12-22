package com.aicode.feature.git.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseModelsTest {

    @Test
    fun validateUploadName_rejectsBlankAndPathSeparators() {
        assertEquals(UploadNameError.BLANK, validateUploadName(""))
        assertEquals(UploadNameError.BLANK, validateUploadName("   "))
        assertEquals(UploadNameError.INVALID_CHARACTER, validateUploadName("dir/file.apk"))
        assertEquals(UploadNameError.INVALID_CHARACTER, validateUploadName("dir\\file.apk"))
        assertEquals(UploadNameError.INVALID_NAME, validateUploadName("."))
        assertEquals(UploadNameError.INVALID_NAME, validateUploadName(".."))
    }

    @Test
    fun validateUploadName_acceptsRegularNames() {
        assertNull(validateUploadName("app-armsolo-release.apk"))
        assertNull(validateUploadName("  中文 名称.apk  "))
    }

    @Test
    fun hasDuplicateUploadNames_detectsDuplicates() {
        assertFalse(hasDuplicateUploadNames(listOf("a.apk", "b.apk")))
        assertTrue(hasDuplicateUploadNames(listOf("a.apk", "a.apk")))
    }

    @Test
    fun isNewTagInput_checksAgainstExistingTags() {
        assertTrue(isNewTagInput("v1.2.0", listOf("v1.0.0", "v1.1.0")))
        assertFalse(isNewTagInput("v1.0.0", listOf("v1.0.0")))
        assertFalse(isNewTagInput("  ", listOf("v1.0.0")))
        assertTrue(isNewTagInput("v1.0.0", emptyList()))
    }

    @Test
    fun ensureReleaseTagVPrefix_addsMissingPrefix() {
        assertEquals("v1.0", ensureReleaseTagVPrefix("1.0"))
        assertEquals("v1.0", ensureReleaseTagVPrefix("  1.0  "))
        assertEquals("v1.0", ensureReleaseTagVPrefix("v1.0"))
        assertEquals("V1.0", ensureReleaseTagVPrefix("V1.0"))
        assertEquals("", ensureReleaseTagVPrefix(""))
        assertEquals("", ensureReleaseTagVPrefix("   "))
    }
}
