package com.silentexec.android

import com.silentexec.android.ui.LatestQueryFilter
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.*
import org.junit.Test

class LatestQueryFilterTest {
    @Test fun clearingSearchInvalidatesPreviousQueuedFilter() {
        val queued = mutableListOf<Runnable>()
        val publications = mutableListOf<List<String>>()
        var comparisons = 0
        val filter = LatestQueryFilter<String>(Executor { queued.add(it) },
            { item, query -> comparisons++; item.contains(query) }, { publications.add(it) })
        filter.submit(listOf("alpha", "beta"), "alpha")
        filter.submit(listOf("alpha", "beta", "new"), " ")
        queued.single().run()
        assertEquals(listOf(listOf("alpha", "beta", "new")), publications)
        assertEquals(0, comparisons)
    }

    @Test fun anInFlightOlderSearchCannotReplaceNewerSnapshot() {
        val queued = mutableListOf<Runnable>()
        val publications = mutableListOf<List<String>>()
        lateinit var filter: LatestQueryFilter<String>
        filter = LatestQueryFilter(Executor { queued.add(it) }, { item, query ->
            if (query == "old") filter.submit(listOf("new"), "")
            item.contains(query)
        }, { publications.add(it) })
        filter.submit(listOf("old"), "old")
        queued.single().run()
        assertEquals(listOf(listOf("new")), publications)
    }

    @Test fun newestNonemptySearchWinsAndClosedFilterNeverPublishes() {
        val queued = mutableListOf<Runnable>()
        val publications = mutableListOf<List<String>>()
        val filter = LatestQueryFilter<String>(Executor { queued.add(it) },
            { item, query -> item.lowercase().contains(query) }, { publications.add(it) })
        filter.submit(listOf("OLD"), "old")
        filter.submit(listOf("AR", "EN"), " EN ")
        queued[1].run()
        queued[0].run()
        assertEquals(listOf(listOf("EN")), publications)
        filter.submit(listOf("later"), "later")
        filter.close()
        queued[2].run()
        filter.submit(listOf("ignored"), "")
        assertEquals(listOf(listOf("EN")), publications)
    }

    @Test fun rejectedWorkerDuringTeardownDoesNotPublish() {
        val filter = LatestQueryFilter<String>(Executor { throw RejectedExecutionException() },
            { _, _ -> true }, { fail("Unexpected publication") })
        filter.submit(listOf("fixture"), "fixture")
        filter.close()
    }

    @Test fun duplicateSnapshotAndNormalizedQueryDoNotQueueOrResetPendingResult() {
        val queued = mutableListOf<Runnable>()
        val submitted = mutableListOf<Pair<List<String>, String>>()
        val publications = mutableListOf<List<String>>()
        val filter = LatestQueryFilter<String>(
            Executor { queued.add(it) }, { item, query -> item.contains(query) },
            { publications.add(it) }, { items, query -> submitted.add(items to query) }
        )
        val mutableInput = mutableListOf("old", "new")
        filter.submit(mutableInput, " OLD ")
        filter.submit(listOf("old", "new"), "old")
        mutableInput[0] = "changed"
        assertEquals(1, queued.size)
        assertEquals(listOf(listOf("old", "new") to "old"), submitted)
        queued.single().run()
        assertEquals(listOf(listOf("old")), publications)
        filter.submit(mutableInput, "old")
        queued.last().run()
        assertEquals(listOf(listOf("old"), emptyList<String>()), publications)
    }

}
