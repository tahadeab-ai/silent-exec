package com.silentexec.android

import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.ModelsSection
import com.silentexec.android.ui.ProviderFeedbackKind
import org.junit.Assert.*
import org.junit.Test

/** Local state regression; no HTTP or credential receipt is fabricated. */
class ProviderSetupNavigationStateTest {
    private val needsTest = "Test provider settings before activation."

    @Test fun setupOpensProvidersButOrdinaryEntryStillDefaultsToInstalled() {
        val state = AgentUiState()
        val revision = state.providerDraftRevision
        val discovery = state.providerDiscoveryRevision
        state.openProviderSetup(needsTest)
        assertEquals(AgentTab.MODELS, state.activeTab)
        assertEquals(ModelsSection.PROVIDERS, state.modelsSection)
        assertEquals(ProviderFeedbackKind.NEEDS_TEST, state.providerFeedbackKind)
        assertEquals(needsTest, state.connectionTestMessage)
        assertFalse(state.canActivateProvider)
        assertEquals(revision, state.providerDraftRevision)
        assertEquals(discovery, state.providerDiscoveryRevision)
        assertFalse(state.storedCloudVerified)
        assertEquals(InferenceSource.OFFLINE, state.inferenceSource)

        // An explicit setup route also works when Models is already visible.
        state.modelsSection = ModelsSection.DISCOVER
        state.openProviderSetup(needsTest)
        assertEquals(ModelsSection.PROVIDERS, state.modelsSection)
        state.activeTab = AgentTab.CHAT
        state.activeTab = AgentTab.MODELS
        assertEquals(ModelsSection.INSTALLED, state.modelsSection)
    }

    @Test fun retainedOwnerHydratesProviderDraftOnlyOnceAndKeepsExactTest() {
        val state = AgentUiState()
        state.hydrateProviderDraftOnce("GEMINI", "https://saved.fixture.invalid/v1",
            "saved-model", "synthetic-saved-key")
        assertEquals("GEMINI", state.selectedPresetId)
        assertEquals("https://saved.fixture.invalid/v1", state.apiBaseUrl)
        assertEquals("saved-model", state.apiModel)
        assertEquals("synthetic-saved-key", state.apiKey)
        assertFalse(state.canActivateProvider)

        // Normal provider and endpoint changes still clear the old key.
        state.selectedPresetId = "OPENAI"
        assertEquals("", state.apiKey)
        state.apiKey = "synthetic-before-endpoint-change"
        state.apiBaseUrl = "https://draft.fixture.invalid/v1"
        assertEquals("", state.apiKey)
        state.apiModel = "unsaved-model"
        state.apiKey = "synthetic-draft-key"
        val ticket = checkNotNull(state.beginProviderTest())
        state.setProviderFeedback(ProviderFeedbackKind.TESTING, "Test output limit: 4096 tokens.")
        val draftRevision = state.providerDraftRevision
        val discoveryRevision = state.providerDiscoveryRevision

        // A replaced Activity must not reload the saved tuple while a ticket
        // is pending or after a completed successful test.
        state.hydrateProviderDraftOnce("GEMINI", "https://saved.fixture.invalid/v1",
            "saved-model", "synthetic-saved-key")
        assertTrue(state.isTestingCurrentProviderDraft)
        assertFalse(state.canActivateProvider)
        assertTrue(state.completeProviderTest(ticket, success = true))
        val tested = "Chat test passed at this limit. Test output limit: 4096 tokens."
        state.setProviderFeedback(ProviderFeedbackKind.TEST_PASSED, tested)
        state.hydrateProviderDraftOnce("GEMINI", "https://saved.fixture.invalid/v1",
            "saved-model", "synthetic-saved-key")
        assertEquals("OPENAI", state.selectedPresetId)
        assertEquals("https://draft.fixture.invalid/v1", state.apiBaseUrl)
        assertEquals("unsaved-model", state.apiModel)
        assertEquals("synthetic-draft-key", state.apiKey)
        assertEquals(draftRevision, state.providerDraftRevision)
        assertEquals(discoveryRevision, state.providerDiscoveryRevision)
        assertEquals(ProviderFeedbackKind.TEST_PASSED, state.providerFeedbackKind)
        assertEquals(tested, state.connectionTestMessage)
        assertTrue(state.canActivateProvider)
        assertFalse(state.storedCloudVerified)
        assertEquals(InferenceSource.OFFLINE, state.inferenceSource)

        state.apiModel = "different-unsaved-model"
        assertFalse(state.canActivateProvider)
        assertNull(state.connectionTestMessage)
        assertTrue(state.providerDraftRevision > draftRevision)
    }

    @Test fun freshOwnerLoadsStoredTupleButDoesNotInheritUnsavedCredentialOrTest() {
        val old = AgentUiState()
        old.hydrateProviderDraftOnce("GEMINI", "https://saved.fixture.invalid/v1",
            "saved-model", "")
        old.apiKey = "synthetic-unsaved-key"
        val ticket = checkNotNull(old.beginProviderTest())
        assertTrue(old.completeProviderTest(ticket, success = true))
        assertTrue(old.canActivateProvider)

        val fresh = AgentUiState()
        fresh.hydrateProviderDraftOnce("OPENAI", "https://new-saved.fixture.invalid/v1",
            "new-saved-model", "synthetic-new-saved-key")
        assertEquals("OPENAI", fresh.selectedPresetId)
        assertEquals("https://new-saved.fixture.invalid/v1", fresh.apiBaseUrl)
        assertEquals("new-saved-model", fresh.apiModel)
        assertEquals("synthetic-new-saved-key", fresh.apiKey)
        assertFalse(fresh.canActivateProvider)
        assertFalse(fresh.isTestingConnection)
        assertNull(fresh.connectionTestMessage)
        assertEquals("synthetic-unsaved-key", old.apiKey)
        assertTrue(old.canActivateProvider)
    }

    @Test fun missingStoredReceiptDoesNotDowngradeVerifiedDraftOrBudget() {
        val state = AgentUiState()
        state.apiModel = "synthetic-model"
        val ticket = checkNotNull(state.beginProviderTest())
        assertTrue(state.completeProviderTest(ticket, success = true))
        val verifiedMessage = "Chat test passed at this limit. Test output limit: 4096 tokens."
        state.setProviderFeedback(ProviderFeedbackKind.TEST_PASSED, verifiedMessage)
        val revision = state.providerDraftRevision
        val discovery = state.providerDiscoveryRevision
        state.openProviderSetup(needsTest)
        assertEquals(ModelsSection.PROVIDERS, state.modelsSection)
        assertTrue(state.canActivateProvider)
        assertEquals(ProviderFeedbackKind.TEST_PASSED, state.providerFeedbackKind)
        assertEquals(verifiedMessage, state.connectionTestMessage)
        assertEquals(revision, state.providerDraftRevision)
        assertEquals(discovery, state.providerDiscoveryRevision)
        assertFalse(state.storedCloudVerified)
        assertEquals(InferenceSource.OFFLINE, state.inferenceSource)

        // Verified draft may have a secure-storage failure; preserve its
        // actionable message rather than falsely telling the user to test again.
        val activationFailure = "Could not securely store the key."
        state.setProviderFeedback(ProviderFeedbackKind.ACTIVATION_FAILED, activationFailure)
        state.openProviderSetup(needsTest)
        assertTrue(state.canActivateProvider)
        assertEquals(ProviderFeedbackKind.ACTIVATION_FAILED, state.providerFeedbackKind)
        assertEquals(activationFailure, state.connectionTestMessage)
    }

    @Test fun setupPreservesCurrentPendingBudgetAndAllowsOnlyItsExactCompletion() {
        val state = AgentUiState()
        state.apiModel = "synthetic-model"
        val ticket = checkNotNull(state.beginProviderTest())
        val budget = "Test output limit: 4096 tokens."
        state.setProviderFeedback(ProviderFeedbackKind.TESTING, budget)
        val revision = state.providerDraftRevision
        val discovery = state.providerDiscoveryRevision
        state.openProviderSetup(needsTest)
        assertEquals(ModelsSection.PROVIDERS, state.modelsSection)
        assertTrue(state.isTestingCurrentProviderDraft)
        assertFalse(state.canActivateProvider)
        assertNull(state.beginProviderTest())
        assertEquals(ProviderFeedbackKind.TESTING, state.providerFeedbackKind)
        assertEquals(budget, state.connectionTestMessage)
        assertEquals(revision, state.providerDraftRevision)
        assertEquals(discovery, state.providerDiscoveryRevision)
        assertTrue(state.completeProviderTest(ticket, success = true))
        assertTrue(state.canActivateProvider)
        assertFalse(state.storedCloudVerified)
    }

    @Test fun setupAlsoPreservesFailedCurrentDraftDetails() {
        val state = AgentUiState()
        state.apiModel = "synthetic-model"
        val ticket = checkNotNull(state.beginProviderTest())
        assertTrue(state.completeProviderTest(ticket, success = false))
        val failed = "HTTP 404. Test output limit: 4096 tokens."
        state.setProviderFeedback(ProviderFeedbackKind.TEST_FAILED, failed)
        state.openProviderSetup(needsTest)
        assertEquals(ModelsSection.PROVIDERS, state.modelsSection)
        assertFalse(state.canActivateProvider)
        assertEquals(ProviderFeedbackKind.TEST_FAILED, state.providerFeedbackKind)
        assertEquals(failed, state.connectionTestMessage)
    }

    @Test fun stalePendingResultCannotSupplyFeedbackOrVerificationForEditedDraft() {
        val state = AgentUiState()
        state.apiModel = "old-synthetic-model"
        val ticket = checkNotNull(state.beginProviderTest())
        state.setProviderFeedback(ProviderFeedbackKind.TESTING, "old draft budget")
        state.apiModel = "new-synthetic-model"
        assertTrue(state.isTestingConnection)
        assertFalse(state.isTestingCurrentProviderDraft)
        assertNull(state.connectionTestMessage)
        val revision = state.providerDraftRevision
        state.openProviderSetup(needsTest)
        assertEquals(ModelsSection.PROVIDERS, state.modelsSection)
        assertEquals(ProviderFeedbackKind.NEEDS_TEST, state.providerFeedbackKind)
        assertEquals(needsTest, state.connectionTestMessage)
        assertFalse(state.completeProviderTest(ticket, success = true))
        assertFalse(state.isTestingConnection)
        assertFalse(state.canActivateProvider)
        assertEquals(revision, state.providerDraftRevision)
        assertEquals(needsTest, state.connectionTestMessage)
    }
}
