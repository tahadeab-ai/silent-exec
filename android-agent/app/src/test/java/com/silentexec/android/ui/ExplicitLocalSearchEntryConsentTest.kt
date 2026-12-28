package com.silentexec.android.ui

import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.ExplicitLocalSearchEntryParser
import com.silentexec.android.exec.LocalLauncherIdentity
import com.silentexec.android.exec.LocalLauncherReviewStamp
import org.junit.Assert.*
import org.junit.Test

class ExplicitLocalSearchEntryConsentTest {
    private val parser = ExplicitLocalSearchEntryParser
    private val host = "com.silentexec.android.debug"
    private val owner = Any()
    private val draft = "open Fixture Notes and enter apples in search"
    private val stamp = LocalLauncherReviewStamp(
        LocalLauncherIdentity("fixture.notes", "fixture.notes.MainActivity"),
        "Fixture Notes", 10123, 7, 100, 200, "a".repeat(64)
    )

    private fun request(value: String = draft) =
        (parser.parse(value) as ExplicitLocalSearchEntryParser.Result.Candidate).request

    private fun scope(value: String = draft, revision: Long = 0L, actualOwner: Any = owner,
                      mode: ExecutionMode = ExecutionMode.INTERACTIVE, service: Boolean = true,
                      checkpoint: LocalLauncherConfirmationScope.Checkpoint = LocalLauncherConfirmationScope.Checkpoint.EMPTY) =
        LocalLauncherConfirmationScope(actualOwner, "fixture-session", value, InferenceSource.OFFLINE,
            mode, fastPathEnabled = true, currentOwner = true, resumed = true, agentMode = true,
            historyReady = true, composerModeReviewed = true, attachmentsEmpty = true, runtimeIdle = true,
            checkpoint = checkpoint, serviceConnected = service, mutationRevision = revision)

    private fun begin() = requireNotNull(LocalSearchEntryConfirmation.begin(scope(), request(), stamp, host, true, 100L))

    @Test fun exactBilingualGrammarPreservesLiteralAndAppNameSeparately() {
        val english = request("  open Search Tools and enter Blue Apples in search  ")
        assertEquals("  open Search Tools and enter Blue Apples in search  ", english.exactDraft)
        assertEquals("open Search Tools", english.launchGoal)
        assertEquals("Blue Apples", english.literalQuery)
        val arabic = request("افتح المكتبة واكتب كتب عربية في البحث")
        assertEquals("open المكتبة", arabic.launchGoal)
        assertEquals("كتب عربية", arabic.literalQuery)
        val packageRequest = request("open fixture.notes and enter apples in search")
        assertTrue(parser.matchesReviewedApp(packageRequest, stamp, host))
        assertTrue(parser.matchesReviewedApp(request(), stamp, host))
        assertFalse(parser.matchesReviewedApp(request(), stamp.copy(displayedLabel = "Fixture Other"), host))
        assertFalse(request().toString().contains("apples"))
    }

    @Test fun existingLaunchAndSearchGrammarsRemainOutsideNewEntryRoute() {
        for (goal in listOf(
            "open Fixture Notes", "open YouTube and search for llms and open First video",
            "open WhatsApp and search for Ahmed", "افتح واتساب وابحث عن احمد",
            "open Fixture Notes and search for apples"
        )) assertSame(ExplicitLocalSearchEntryParser.Result.NotRecognized, parser.parse(goal))
        for (goal in listOf(
            "open YouTube and enter llms in search",
            "open com.whatsapp and enter Ahmed in search",
            "open Settings and enter wifi in search",
            "افتح الإعدادات واكتب شبكة في البحث",
            "افتح يوتيوب واكتب كتب في البحث"
        )) assertSame(ExplicitLocalSearchEntryParser.Result.KnownTypedApp, parser.parse(goal))
        val knownAlias = stamp.copy(identity = LocalLauncherIdentity("com.google.android.youtube", "fixture.notes.MainActivity"))
        assertFalse(parser.matchesReviewedApp(request(), knownAlias, host))
    }

    @Test fun recognizedMalformedCompoundOrUnsafeQueryNeverFallsThrough() {
        for (goal in listOf(
            "open Fixture Notes and enter apples",
            "open Fixture Notes and enter apples in search then open first video",
            "open Fixture Notes and enter apples and play video in search",
            "open Fixture Notes and enter send message in search",
            "open Fixture Notes and enter apples; submit in search",
            "open Fixture Notes and enter apples\\n in search".replace("\\n", "\n"),
            "open Fixture Notes and enter \"apples\" in search",
            "open Fixture Notes and enter " + "a".repeat(81) + " in search",
            "open Fixture Notes and enter one two three four five six seven eight nine in search",
            "open Fixture Notes and enter apples in search and enter pears in search",
            "open Fixture Notes and enter, apples in search",
            "open Fixture Notes and enter apples\\u202e in search".replace("\\u202e", "\u202e"),
            "افتح المكتبة واكتب كتب ثم افتح فيديو في البحث",
            "افتح المكتبة واكتب كتب وارسل رسالة في البحث",
            "افتح المكتبة واكتب كتب في البحث ثم شغل فيديو"
        )) assertSame(ExplicitLocalSearchEntryParser.Result.Rejected, parser.parse(goal))
    }

    @Test fun distinctSearchConsentDisplaysExactAppQueryAndConsumesOnce() {
        val token = begin()
        val en = requireNotNull(token.reviewText(false))
        assertTrue(en.body.contains("fixture.notes/fixture.notes.MainActivity"))
        assertTrue(en.body.contains("Exact text: \"apples\""))
        assertTrue(en.body.contains("will not issue a submit"))
        assertTrue(en.body.contains("may react to the entered text or use its own network"))
        val ar = requireNotNull(token.reviewText(true))
        assertTrue(ar.body.contains("لن ينفّذ SilentExec أمر إرسال البحث"))
        assertTrue(ar.body.contains("قد يتفاعل التطبيق المحدد"))
        assertFalse(en.toString().contains("apples"))
        assertTrue(token.approve(scope(), true, 110L))
        assertTrue(token.onDialogDismissed(120L))
        assertSame(LocalSearchEntryConfirmation.AfterDismiss.WaitingForHost,
            token.consumeAfterDismiss(scope(), false, null, 130L))
        val result = token.consumeAfterDismiss(scope(), true, stamp, 140L) as LocalSearchEntryConfirmation.AfterDismiss.Consumed
        assertEquals(draft, result.entry.request.exactDraft)
        assertEquals("apples", result.entry.request.literalQuery)
        assertEquals(stamp, result.entry.stamp)
        val sameEntryRewrapped = result.entry
        assertTrue(result.entry.consumeOnce(scope(), 150L))
        assertFalse(sameEntryRewrapped.consumeOnce(scope(), 160L))
        assertFalse(result.toString().contains("apples"))
        assertNull(token.reviewText(false))
        assertSame(LocalSearchEntryConfirmation.AfterDismiss.Rejected, token.consumeAfterDismiss(scope(), true, stamp, 150L))
    }

    @Test fun staleOwnerDraftModeCheckpointServiceAndSignerRejectWithoutReviving() {
        assertNull(LocalSearchEntryConfirmation.begin(scope("open Fixture Notes"), request(), stamp, host, true, 10L))
        assertNull(LocalSearchEntryConfirmation.begin(scope(mode = ExecutionMode.DRY_RUN), request(), stamp, host, true, 10L))
        assertNull(LocalSearchEntryConfirmation.begin(scope(service = false), request(), stamp, host, true, 10L))
        assertNull(LocalSearchEntryConfirmation.begin(scope(checkpoint = LocalLauncherConfirmationScope.Checkpoint.OCCUPIED),
            request(), stamp, host, true, 10L))
        assertNull(LocalSearchEntryConfirmation.begin(scope(), request(), stamp.copy(currentSignerSha256Set = "bad"), host, true, 10L))
        for (changed in listOf(scope(revision = 2), scope(actualOwner = Any()),
            scope("open Fixture Notes and enter pears in search"))) {
            val token = begin()
            assertFalse(token.approve(changed, true, 110L))
            assertFalse(token.approve(scope(), true, 120L))
        }
        for (changed in listOf(stamp.copy(currentSignerSha256Set = "b".repeat(64)),
            stamp.copy(lastUpdateTime = 201), stamp.copy(identity = stamp.identity.copy(activityName = "fixture.notes.Other")))) {
            val token = begin()
            assertTrue(token.approve(scope(), true, 110L))
            assertTrue(token.onDialogDismissed(120L))
            assertSame(LocalSearchEntryConfirmation.AfterDismiss.Rejected, token.consumeAfterDismiss(scope(), true, changed, 130L))
            assertSame(LocalSearchEntryConfirmation.AfterDismiss.Rejected, token.consumeAfterDismiss(scope(), true, stamp, 140L))
        }
    }

    @Test fun onlyActualFreshIssuedEntryCanStartAndDenialConsumesIt() {
        val fabricated = LocalSearchEntryConfirmation.ReviewedEntry(
            request(), stamp, scope(), 140L, Any())
        assertFalse(fabricated.consumeOnce(scope(), 150L))
        fun issued(): LocalSearchEntryConfirmation.ReviewedEntry {
            val token = begin()
            assertTrue(token.approve(scope(), true, 110L))
            assertTrue(token.onDialogDismissed(120L))
            return (token.consumeAfterDismiss(scope(), true, stamp, 140L)
                as LocalSearchEntryConfirmation.AfterDismiss.Consumed).entry
        }
        for (changed in listOf(scope(revision = 1), scope(actualOwner = Any()),
            scope("open Fixture Notes and enter pears in search"), scope(service = false))) {
            val entry = issued()
            assertFalse(entry.consumeOnce(changed, 150L))
            assertFalse(entry.consumeOnce(scope(), 160L))
        }
        val stale = issued()
        assertFalse(stale.consumeOnce(scope(), 2_140L))
        assertFalse(stale.consumeOnce(scope(), 150L))
        val missing = issued()
        assertFalse(missing.consumeOnce(null, 150L))
        assertFalse(missing.consumeOnce(scope(), 160L))
    }

    @Test fun declineWrongFocusExpiryAndDuplicateApprovalAreTerminal() {
        val declined = begin()
        assertFalse(declined.onDialogDismissed(110L))
        assertFalse(declined.approve(scope(), true, 120L))
        val unfocused = begin()
        assertFalse(unfocused.approve(scope(), false, 110L))
        val expired = begin()
        assertFalse(expired.approve(scope(), true, 120_100L))
        val duplicate = begin()
        assertTrue(duplicate.approve(scope(), true, 110L))
        assertFalse(duplicate.approve(scope(), true, 120L))
        assertFalse(duplicate.onDialogDismissed(130L))
        val late = begin()
        assertTrue(late.approve(scope(), true, 110L))
        assertTrue(late.onDialogDismissed(120L))
        assertSame(LocalSearchEntryConfirmation.AfterDismiss.Rejected, late.consumeAfterDismiss(scope(), true, stamp, 2_110L))
    }
}
