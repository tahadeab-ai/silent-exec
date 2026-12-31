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
