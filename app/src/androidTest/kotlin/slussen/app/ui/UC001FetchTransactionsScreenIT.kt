package slussen.app.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import de.mannodermaus.junit5.compose.createComposeExtension
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import slussen.app.ui.service.ServicePageViewModel
import slussen.app.ui.theme.SlussenTheme
import slussen.pluginapi.provider.BankAccountResult
import slussen.pluginapi.provider.ConsentCompletion
import slussen.pluginapi.provider.ConsentSession
import slussen.pluginapi.provider.ConsentStart
import slussen.pluginapi.provider.DeliveredBankAccount
import slussen.pluginapi.provider.FetchResponse
import slussen.pluginapi.provider.NotReadCause
import slussen.pluginapi.provider.SourceOutcome
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.ExampleData
import slussen.testing.ScriptedBankConsent

/** Fetch Transactions (UC-001): the Fetch on a Data Provider's page, on a device or emulator. */
@OptIn(ExperimentalTestApi::class)
@DisplayName("UC-001: Fetch Transactions, the screens on a device")
class UC001FetchTransactionsScreenIT {
    @JvmField
    @RegisterExtension
    val compose = createComposeExtension()

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    @Test
    @UseCase(id = "UC-001", scenario = "Main Success Scenario")
    @DisplayName("Steps 1-6, 11: pressing Fetch on the Data Provider's page shows the Offered Bank Accounts delivered")
    fun fetchFromTheDataProvidersPage() = compose.use {
        val fixture = ScreenFixture()
        runBlocking { fixture.slice.enterCredentials() }
        fixture.slice.feeds.fetchAnswer = {
            FetchResponse(
                SourceOutcome.Completed,
                emptyList(),
                listOf(
                    DeliveredBankAccount(
                        "acct-4410", "Kestrel Bank", "CHK", "checking", ExampleData.USD, null,
                        BankAccountResult.Read(emptyList(), ExampleData.amount(4140, 50)),
                    ),
                ),
            )
        }
        val viewModel = ServicePageViewModel(fixture.services, fixture.slice.feedsKey)
        onMain { viewModel.load() }
        setContent {
            SlussenTheme {
                ServicePage(viewModel)
            }
        }

        onNodeWithText("Fetch Kestrel Feeds").performClick()

        // P9-16: the result of the tap, marked, with what was fetched.
        onNodeWithText("Fetched 14:00").assertExists()
        onNodeWithText("Bank Accounts offered: 1 · not added: 1").assertExists()
        onNodeWithText("Connected · last Fetch 2026-10-15 14:00").assertExists()
    }
    @Test
    @UseCase(id = "UC-001", scenario = "A4: Bank Without Valid Bank Consent", businessRules = ["BR-008"])
    @DisplayName("A4, BR-008 (phase E5): the page of a Data Provider that needs a Bank Consent offers its Fetch, and no text says its Bank Accounts are not read")
    fun bankConsentProviderOffersItsFetch() = compose.use {
        val fixture = ScreenFixture()
        runBlocking { fixture.slice.credentials.enter(fixture.slice.openBankingKey, fixture.slice.input("setupKey" to ExampleData.SETUP_KEY)) }
        val viewModel = ServicePageViewModel(fixture.services, fixture.slice.openBankingKey)
        onMain { viewModel.load() }
        setContent {
            SlussenTheme {
                ServicePage(viewModel)
            }
        }

        onNodeWithText("Fetch Aurora Open Banking").assertIsEnabled()
        onNodeWithText("not read in this build yet", substring = true).assertDoesNotExist()
        org.junit.jupiter.api.Assertions.assertEquals(0, fixture.slice.openBanking.fetches)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A4: Bank Without Valid Bank Consent", businessRules = ["BR-008"])
    @DisplayName("S-B-140: a Fetch with the Bank Accounts imported but not mapped says so, and its button opens Account Mappings")
    fun importedButNotMappedOpensAccountMappings() = compose.use {
        val fixture = ScreenFixture()
        val slice = fixture.slice
        runBlocking {
            slice.credentials.enter(slice.openBankingKey, slice.input("setupKey" to ExampleData.SETUP_KEY))
            slice.bankConsent.startAnswer = { ConsentStart.Started("https://aurora.example/sca", null) }
            slice.bankConsent.completeAnswer = { _, _ ->
                ConsentCompletion.Completed(
                    slice.clock.instant().plus(java.time.Duration.ofDays(90)),
                    listOf(DeliveredBankAccount("aurora-household", AURORA, "Household", "current", ExampleData.EUR, null, BankAccountResult.NotRead(NotReadCause.NotSelected))),
                    ConsentSession("session-aurora"),
                )
            }
            slice.bankConsents.start(slice.openBankingKey, AURORA, browserAvailable = true)
            slice.bankConsents.complete(ScriptedBankConsent.answer(ExampleData.CONSENT_RETURN_ADDRESS, "code=c&state=${slice.bankConsent.stateTexts().last()}"))
        }
        var mappings = 0
        val viewModel = ServicePageViewModel(fixture.services, slice.openBankingKey)
        onMain { viewModel.load() }
        setContent {
            SlussenTheme {
                ServicePage(viewModel, onMap = { mappings++ })
            }
        }

        onNode(hasScrollAction()).performScrollToNode(hasText("Fetch Aurora Open Banking"))
        onNodeWithText("Fetch Aurora Open Banking").performClick()
        onNodeWithText("Not fetched: 1 Bank Account is imported, but not mapped yet").assertExists()
        onNodeWithText("Open Account Mappings").performScrollTo().performClick()
        org.junit.jupiter.api.Assertions.assertEquals(1, mappings)
        org.junit.jupiter.api.Assertions.assertEquals(0, slice.openBanking.fetches)
    }

    private companion object {
        const val AURORA = "Aurora Sparbank (FI)"
    }
}
