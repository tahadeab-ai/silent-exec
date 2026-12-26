package com.silentexec.android.ui

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ChatHistoryClearOwnershipTest {
    @Test fun clearAndSuccessorReadAndWriteShareOneOrderedQueue() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = Collections.synchronizedList(mutableListOf<List<String>>())
        val saver = DebouncedSessionSaver<List<String>>(debounceMs = 60_000) { snapshot ->
            if (snapshot == listOf("old")) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            writes.add(snapshot)
        }
        try {
            saver.schedule(listOf("old"))
            saver.flushNow()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val deletion = saver.writeNow(emptyList())
            val successorRead = saver.readAfterWrites { writes.last() }
            saver.schedule(listOf("new conversation"))
            val finalRead = saver.readAfterWrites { writes.last() }
            assertFalse(deletion.isDone)
            assertFalse(successorRead.isDone)
            release.countDown()
            deletion.get(5, TimeUnit.SECONDS)
            assertEquals(emptyList<String>(), successorRead.get(5, TimeUnit.SECONDS))
            assertEquals(listOf("new conversation"), finalRead.get(5, TimeUnit.SECONDS))
            assertEquals(listOf(listOf("old"), emptyList<String>(), listOf("new conversation")), writes)
        } finally {
            release.countDown()
            saver.shutdown()
        }
    }

    @Test fun acknowledgedWritePropagatesIoFailureAndCanRetry() {
        var shouldFail = true
        val saver = DebouncedSessionSaver<List<String>>(debounceMs = 60_000) { snapshot ->
            if (snapshot.isEmpty() && shouldFail) error("disk failure")
        }
        try {
            val failed = saver.writeNow(emptyList())
            try {
                failed.get(5, TimeUnit.SECONDS)
                fail("Deletion must not be acknowledged on I/O failure")
            } catch (error: ExecutionException) {
                assertEquals("disk failure", error.cause?.message)
            }
            shouldFail = false
            saver.writeNow(emptyList()).get(5, TimeUnit.SECONDS)
        } finally {
            saver.shutdown()
        }
    }

    @Test fun pendingAndFailedClearRetainVisibleHistoryUntilSuccessfulRetry() {
        val state = ChatUiState()
        val oldId = state.activeSessionId
        val message = ChatMessage(role = ChatRole.USER, content = "existing")
        val old = ChatSession(id = oldId, messages = listOf(message))
        state.prepareHistoryRestore(oldId)
        state.hydrateHistory(listOf(old))
        assertTrue(state.historyLoaded)
        assertEquals(listOf(message), state.messages.toList())
        assertTrue(state.beginHistoryClear())
        assertFalse(state.historyLoaded)
        assertFalse(state.beginHistoryClear())
        assertEquals(listOf(old), state.sessions.toList())
        assertFalse(state.hydrateHistory(listOf(old)))
        state.finishHistoryClear(success = false)
        assertTrue(state.historyClearFailed)
        assertTrue(state.canClearHistory)
        assertFalse(state.historyLoaded)
        assertEquals(oldId, state.activeSessionId)
        assertEquals(listOf(message), state.messages.toList())
        assertTrue(state.beginHistoryClear())
        state.finishHistoryClear(success = true)
        assertTrue(state.historyLoaded)
        assertFalse(state.historyClearBlocked)
        assertTrue(state.sessions.isEmpty())
        assertTrue(state.messages.isEmpty())
        assertNotEquals(oldId, state.activeSessionId)
        assertFalse(state.hydrateHistory(listOf(old)))
        assertTrue(state.sessions.isEmpty())
    }
}
