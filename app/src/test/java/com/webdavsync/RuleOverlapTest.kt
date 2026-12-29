package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.RuleOverlap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleOverlapTest {

    private fun rule(
        id: String = "r1",
        local: String = "tree://photos",
        remote: String = "photos",
        include: List<String> = emptyList(),
        exclude: List<String> = emptyList(),
        enabled: Boolean = true,
        profile: String = "p1",
    ) = FolderRule(
        id = id, profileId = profile, name = "Rule $id",
        localTreeUri = local, localLabel = "Photos",
        remotePath = remote, mode = SyncMode.UPLOAD_ONLY,
        includeExtensions = include, excludeExtensions = exclude,
        enabled = enabled,
    )

    @Test
    fun disjointExtensionRulesOnSameFolderAreAllowed() {
        val a = rule(id = "a", include = listOf("jpg", "png"))
        val b = rule(id = "b", remote = "docs", include = listOf("pdf"))
        assertFalse(RuleOverlap.rulesConflict(a, b))
    }

    @Test
    fun overlappingExtensionRulesOnSameFolderConflict() {
        val a = rule(id = "a", include = listOf("jpg"))
        val b = rule(id = "b", remote = "backup", include = listOf("jpg", "png"))
        assertTrue(RuleOverlap.rulesConflict(a, b))
    }

    @Test
    fun catchAllRuleOverlapsAnySpecificRuleOnSameFolder() {
        val all = rule(id = "all")
        val pdfs = rule(id = "pdfs", remote = "docs", include = listOf("pdf"))
        assertTrue(RuleOverlap.rulesConflict(all, pdfs))
        // ...unless the catch-all excludes the other's only type.
        val allButPdf = rule(id = "all2", exclude = listOf("pdf"))
        assertFalse(RuleOverlap.rulesConflict(allButPdf, pdfs))
    }

    @Test
    fun sameRemoteFromDifferentFoldersConflictsWhenFiltersOverlap() {
        val a = rule(id = "a", local = "tree://one")
        val b = rule(id = "b", local = "tree://two")
        assertTrue(RuleOverlap.rulesConflict(a, b))
    }

    @Test
    fun disabledRulesNeverConflict() {
        val a = rule(id = "a")
        val b = rule(id = "b", remote = "backup", enabled = false)
        assertFalse(RuleOverlap.rulesConflict(a, b))
    }

    @Test
    fun conflictsWithExcludesSelfAndReturnsNames() {
        val existing = listOf(rule(id = "a", include = listOf("jpg")), rule(id = "b", remote = "x", include = listOf("pdf")))
        val candidate = rule(id = "a", include = listOf("jpg")) // re-saving rule a itself
        assertEquals(emptyList<String>(), RuleOverlap.conflictsWith(candidate, existing))
        val clash = rule(id = "c", remote = "other", include = listOf("jpg"))
        assertEquals(listOf("Rule a"), RuleOverlap.conflictsWith(clash, existing))
    }

    @Test
    fun advancedFiltersKeepOverlapChecksConservative() {
        val a = rule(id = "a", include = listOf("jpg"))
            .copy(includePatterns = listOf("docs/**"))
        val b = rule(id = "b", remote = "backup", include = listOf("jpg"))
            .copy(includePatterns = listOf("photos/**"))
        // Disjoint advanced patterns are not proven disjoint: overlapping
        // extensions still conflict conservatively.
        assertTrue(RuleOverlap.rulesConflict(a, b))
        // Disjoint extension filters remain allowed with advanced filters.
        val c = rule(id = "c", include = listOf("pdf"))
            .copy(includePatterns = listOf("docs/**"))
        assertFalse(RuleOverlap.rulesConflict(a, c))
    }
}
