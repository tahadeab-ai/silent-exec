package com.silentexec.android.voice

import org.junit.Assert.*
import org.junit.Test

class LocalVoiceCatalogTest {
    @Test fun readinessPreventsMetadataCallsUntilReadyAndOneReadPerRequest() {
        var calls = 0
        val query = { calls++; listOf(LocalVoiceOption("en1", "en")) }
        assertEquals(LocalVoiceCatalog.Initializing,
            LocalVoiceCatalog.read(LocalPlaybackSession.Readiness.INITIALIZING, "", query))
        assertEquals(LocalVoiceCatalog.EngineUnavailable,
            LocalVoiceCatalog.read(LocalPlaybackSession.Readiness.FAILED, "", query))
        assertEquals(LocalVoiceCatalog.EngineUnavailable,
            LocalVoiceCatalog.read(LocalPlaybackSession.Readiness.DESTROYED, "", query))
        assertEquals(0, calls)
        assertEquals(LocalVoiceCatalog.Checking,
            LocalVoiceCatalog.beforeRead(LocalPlaybackSession.Readiness.READY))
        assertTrue(LocalVoiceCatalog.read(LocalPlaybackSession.Readiness.READY, "", query) is LocalVoiceCatalog.Ready)
        assertEquals(1, calls)
        assertTrue(LocalVoiceCatalog.read(LocalPlaybackSession.Readiness.READY, "", query) is LocalVoiceCatalog.Ready)
        assertEquals(2, calls) // explicit second request, no internal retry
    }

    @Test fun genuineEmptyIsNotQueryFailureAndLanguageCountsAreIndependent() {
        val ready = LocalPlaybackSession.Readiness.READY
        assertEquals(LocalVoiceCatalog.QueryUnavailable, LocalVoiceCatalog.read(ready, "") { null })
        assertEquals(LocalVoiceCatalog.QueryUnavailable, LocalVoiceCatalog.read(ready, "") { error("query") })
        val empty = LocalVoiceCatalog.read(ready, "") { emptyList() } as LocalVoiceCatalog.Ready
        assertEquals(0, empty.english.count)
        assertEquals(0, empty.arabic.count)
        val enOnly = LocalVoiceCatalog.read(ready, "") {
            listOf(LocalVoiceOption("en1", "en"), LocalVoiceOption("fr1", "fr"))
        } as LocalVoiceCatalog.Ready
        assertEquals(1, enOnly.english.count)
        assertEquals(0, enOnly.arabic.count)
    }

    @Test fun languageGroupsStayBoundedAndKeepPreviouslySelectedOption() {
        val entries = (1..12).map { LocalVoiceOption("en" + it.toString().padStart(2, '0'), "en") } +
            listOf(LocalVoiceOption("ar1", "ar"), LocalVoiceOption("ar1", "ar"))
        val result = LocalVoiceCatalog.read(LocalPlaybackSession.Readiness.READY, "en12") { entries } as LocalVoiceCatalog.Ready
        assertEquals(12, result.english.count)
        assertEquals(8, result.english.options.size)
        assertTrue(result.english.options.any { it.name == "en12" })
        assertEquals(1, result.arabic.count)
        assertEquals(listOf(LocalVoiceOption("ar1", "ar")), result.arabic.options)
        assertFalse(result.english.options.any { it.language != "en" })
    }

    @Test fun boundedChoicePagesExposeEveryOptionIncludingPreviouslySelectedTail() {
        val entries = (1..12).map { LocalVoiceOption("en" + it.toString().padStart(2, '0'), "en") } +
            listOf(LocalVoiceOption("ar1", "ar"), LocalVoiceOption("ar2", "ar"), LocalVoiceOption("ar3", "ar"))
        val result = LocalVoiceCatalog.read(LocalPlaybackSession.Readiness.READY, "en12") { entries } as LocalVoiceCatalog.Ready
        val english = result.english
        assertEquals(12, english.count)
        assertEquals(4, english.pageCount)
        assertEquals(english.options, (0 until english.pageCount).flatMap(english::pageAt))
        assertTrue((0 until english.pageCount).all { english.pageAt(it).size <= 2 })
        assertEquals(3, english.pageContaining("en12"))
        assertTrue(english.pageAt(english.pageContaining("en12")).any { it.name == "en12" })
        assertEquals(0, english.pageContaining("not-installed"))
        assertEquals(english.pageAt(0), english.pageAt(Int.MIN_VALUE))
        assertEquals(english.pageAt(3), english.pageAt(Int.MAX_VALUE))
        val arabic = result.arabic
        assertEquals(2, arabic.pageCount)
        assertEquals(arabic.options, (0 until arabic.pageCount).flatMap(arabic::pageAt))
        assertEquals(1, arabic.pageAt(1).size)
        assertEquals(1, arabic.pageContaining("ar3"))
    }

    @Test fun zeroVoiceGroupHasNoPageOrChoice() {
        val ready = LocalVoiceCatalog.read(LocalPlaybackSession.Readiness.READY, "en1") {
            listOf(LocalVoiceOption("en1", "en"))
        } as LocalVoiceCatalog.Ready
        assertEquals(1, ready.english.pageCount)
        assertEquals(1, ready.english.pageAt(0).size)
        assertEquals(0, ready.arabic.pageCount)
        assertEquals(0, ready.arabic.pageContaining("en1"))
        assertTrue(ready.arabic.pageAt(0).isEmpty())
        assertTrue(ready.arabic.pageAt(Int.MAX_VALUE).isEmpty())
    }
}
