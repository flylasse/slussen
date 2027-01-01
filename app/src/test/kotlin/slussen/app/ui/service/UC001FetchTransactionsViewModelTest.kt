package slussen.app.ui.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import slussen.app.ui.MainDispatcherExtension
import slussen.app.ui.UiFixture
import slussen.app.ui.components.FetchButtonUi
import slussen.app.ui.components.FetchResultKind
import slussen.app.ui.components.FetchResultUi
import slussen.app.ui.budget.BudgetViewModel
import slussen.app.ui.budget.RemedyAction
import slussen.app.ui.overview.OverviewViewModel
import slussen.core.port.BackOffCause
import slussen.core.port.CoordinatorMode
import slussen.core.port.ServiceKey
import slussen.core.port.StoredBackOff
import slussen.pluginapi.provider.BankAccountResult
import slussen.pluginapi.provider.DeliveredBankAccount
import slussen.pluginapi.provider.FetchResponse
import slussen.pluginapi.provider.SourceOutcome
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.ExampleData
import slussen.testing.ExampleData.USD
import slussen.testing.ExampleData.amount
import java.time.Duration

/**
 * Fetch Transactions (UC-001), the screens: the Fetch action on a Data Provider's page and the Fetch of
 * all Data Providers on the Overview (`connections.html`, `overview.html`, `budget.html#request-limit-warning`). The
 * rules themselves are tested in `UC001FetchTransactionsTest` of `:core`.
 */
@ExtendWith(MainDispatcherExtension::class)
@DisplayName("UC-001: Fetch Transactions, the screens")
class UC001FetchTransactionsViewModelTest {
    private val fixture = UiFixture()
    private val slice = fixture.slice

    private fun page(service: ServiceKey) = ServicePageViewModel(fixture.services, service).also { it.load() }

    private fun ServicePageViewModel.ui() = state.value!!

    private fun answerFeeds(outcome: SourceOutcome = SourceOutcome.Completed, accounts: Int = 3) {
        val listed = listOf(
            DeliveredBankAccount("acct-4410", "Kestrel Bank", "CHK", "checking", USD, null, BankAccountResult.Read(emptyList(), amount(4140, 50))),
            DeliveredBankAccount("acct-7731", "Kestrel Bank", "Reserve Saver", "savings", USD, null, BankAccountResult.Read(emptyList(), amount(12000))),
            DeliveredBankAccount("acct-1182", "Kestrel Bank", "Rewards", "credit card", USD, null, BankAccountResult.Read(emptyList(), amount(-1268, 400))),
        ).take(accounts)
        slice.feeds.fetchAnswer = { FetchResponse(outcome, emptyList(), listed) }
    }

    /**
     * UC-008 A10, BR-011: the Overview offers the Fetch of all Data Providers only from the first added Bank Account on;
     * here a Bank Account of the File Format, so that no Data Provider's delivery changes.
     */
    private fun aBankAccountIsAdded() = runBlocking {
        val listed = ExampleData.budgetsRead().map { budget ->
            slussen.core.port.BudgetToServe(
                budget.reference, budget.name, budget.currency,
                budget.budgetAccounts.map { slussen.core.port.BudgetAccountToStore(it.reference, it.name, it.balance) },
            )
        }
        slice.connectionStore.serveBudgets(listed, setOf("budget-care"), slice.clock.instant())
        val health = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == "Health Savings" }.id
        slice.connect.addFromTransactionFiles(
            slice.plugins.fileFormats.single().id, slussen.core.port.BankAccountType.Savings,
            slussen.core.port.BankChoice.Named("Harbor Health Trust"), null, health, "Harbor Health Savings", null, ExampleData.USD,
        )
    }

    @Test
    @UseCase(id = "UC-001", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("Step 1: a Data Provider's page offers the Fetch action; the Budget App's page does not; opening a page fetches nothing")
    fun dataProviderPageOffersTheFetch() {
        assertTrue(page(slice.feedsKey).ui().canFetch)
        assertFalse(page(ServiceKey.budgetApp).ui().canFetch)
        assertEquals(0, slice.feeds.fetches)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "Main Success Scenario")
    @DisplayName("Steps 1-6, 11 (P9-16): fetching from the page shows the result of the tap, Fetched with its time, and what was fetched; the page shows the last Fetch")
    fun fetchFromThePageShowsTheResult() {
        runBlocking { slice.enterCredentials() }
        answerFeeds()
        val page = page(slice.feedsKey)
        assertEquals(FetchButtonUi("Fetch Kestrel Feeds", enabled = true, running = false), page.ui().fetchButton)
        assertNull(page.ui().fetchResult)

        page.fetch()

        assertEquals(
            FetchResultUi("Fetched 14:00", "Bank Accounts offered: 3 · not added: 3", FetchResultKind.Fetched, tap = 1),
            page.ui().fetchResult,
        )
        assertEquals("Connected · last Fetch 2026-10-15 14:00", page.ui().status)
        assertEquals(1, slice.feeds.fetches)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A1: Data Provider Asked Slussen to Wait", businessRules = ["BR-004"])
    @DisplayName("A1: a Back-off shows waiting for the provider with the time it ends, and no retry that skips the wait")
    fun backOffIsShown() {
        runBlocking { slice.enterCredentials() }
        answerFeeds()
        slice.importStatusStore.backOffList += StoredBackOff(
            slice.feedsId, null, BackOffCause.RequestToWait, slice.clock.instant(), slice.clock.instant().plus(Duration.ofHours(5)),
        )
        val page = page(slice.feedsKey)

        page.fetch()

        assertEquals(
            FetchResultUi("Not fetched: waiting for the provider until 2026-10-15 19:00", null, FetchResultKind.NotFetched, tap = 1),
            page.ui().fetchResult,
        )
        assertNull(page.ui().fetchWarning)
        assertEquals(0, slice.feeds.fetches)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A2: Within the Fetch Cooldown", businessRules = ["BR-006"])
    @DisplayName("A2 (P9-16): a tap within the Fetch Cooldown gets its own result: not fetched again, the data comes from the last Fetch, fresh until a Fetch contacts the Data Provider again")
    fun cooldownIsShown() {
        runBlocking { slice.enterCredentials() }
        answerFeeds()
        val page = page(slice.feedsKey)
        page.fetch()
        slice.clock.advance(Duration.ofMinutes(20))

        page.fetch()

        assertEquals(
            FetchResultUi(
                "Not fetched again: the Fetch of 14:00 is still fresh until 15:00 (Fetch Cooldown)", null, FetchResultKind.Cooldown, tap = 2,
            ),
            page.ui().fetchResult,
        )
        page.fetch()
        assertEquals(3, page.ui().fetchResult!!.tap)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A3: Request Limit Reached", businessRules = ["BR-007"])
    @DisplayName("A3: at the Request Limit the page shows Request Limit reached with the time it frees up")
    fun requestLimitIsShown() {
        runBlocking { repeat(20) { slice.credentials.enter(slice.feedsKey, slice.input("setupKey" to ExampleData.SETUP_KEY)) } }
        val page = page(slice.feedsKey)

        page.fetch()

        assertEquals(
            FetchResultUi("Not fetched: Request Limit reached · frees up from 2026-10-16 14:00", null, FetchResultKind.NotFetched, tap = 1),
            page.ui().fetchResult,
        )
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A6: Data Provider Does Not Answer Usably", businessRules = ["BR-005"])
    @DisplayName("A6: a failed Fetch is shown with its time, the stored data kept, and Fetch again offered")
    fun failureIsShown() {
        runBlocking { slice.enterCredentials() }
        answerFeeds(SourceOutcome.TransientFailure(FailureKind.Timeout), accounts = 0)
        val page = page(slice.feedsKey)

        page.fetch()

        assertEquals(
            FetchResultUi(
                "Failed 14:00: no answer within the request timeout, an Operator Setting",
                "Stored data unchanged · you can fetch again at any time",
                FetchResultKind.Failed,
                tap = 1,
            ),
            page.ui().fetchResult,
        )
        assertTrue(page.ui().canFetch)
        assertTrue(page.ui().fetchButton!!.enabled)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A7: Data Provider Refuses Slussen's Credentials")
    @DisplayName("A7: refused credentials show credentials refused with the action that enters them again")
    fun refusedCredentialsAreShown() {
        runBlocking { slice.enterCredentials() }
        answerFeeds(SourceOutcome.CredentialsRefused, accounts = 0)
        val page = page(slice.feedsKey)

        page.fetch()

        assertEquals(
            FetchResultUi("Not fetched: credentials refused · enter them again", null, FetchResultKind.Failed, tap = 1),
            page.ui().fetchResult,
        )
        assertEquals("Blocked: credentials refused · Enter credentials", page.ui().blocked)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "Main Success Scenario")
    @DisplayName("Precondition: without credentials the page shows credentials missing; while an Upload Plan awaits confirmation it says why the Fetch is unavailable")
    fun missingCredentialsAndOpenPlanAreShown() {
        val page = page(slice.feedsKey)
        page.fetch()
        assertEquals(
            FetchResultUi("Not fetched: credentials missing · enter them", null, FetchResultKind.NotFetched, tap = 1),
            page.ui().fetchResult,
        )

        runBlocking { slice.enterCredentials() }
        slice.coordinatorStore.mode = CoordinatorMode.PlanOpen
        page.fetch()
        assertEquals(
            FetchResultUi(
                "Unavailable while an Upload Plan awaits confirmation. Confirm or cancel it first.", null, FetchResultKind.NotFetched, tap = 2,
            ),
            page.ui().fetchResult,
        )
        assertEquals(0, slice.feeds.fetches)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A16: Operator Fetches Despite a Request Limit Warning", businessRules = ["BR-015"])
    @DisplayName("A16: during a Request Limit warning the page asks to confirm with the warning, its end and the risk; cancelling sends nothing, confirming fetches")
    fun warningAsksToConfirm() {
        runBlocking { slice.enterCredentials() }
        answerFeeds()
        slice.importStatusStore.backOffList += StoredBackOff(
            slice.feedsId, null, BackOffCause.RequestLimitWarning, slice.clock.instant(), slice.clock.instant().plus(Duration.ofHours(24)),
        )
        val page = page(slice.feedsKey)

        page.fetch()

        val warning = page.ui().fetchWarning!!
        assertEquals("Fetch Kestrel Feeds despite its warning?", warning.title)
        assertEquals(
            "Kestrel Feeds warned at 14:00 that Slussen is near its Request Limit. Scheduled Fetches leave it alone until " +
                "2026-10-16 14:00 (the Request Limit warning pause, an Operator Setting).",
            warning.text,
        )
        assertEquals("Further requests can get Slussen's access to Kestrel Feeds disabled.", warning.risk)
        page.cancelFetch()
        assertNull(page.ui().fetchWarning)
        assertEquals(0, slice.feeds.fetches)

        page.fetch()
        page.confirmFetch()

        assertNull(page.ui().fetchWarning)
        assertEquals(1, slice.feeds.fetches)
        assertEquals(
            FetchResultUi("Fetched 14:00", "Bank Accounts offered: 3 · not added: 3", FetchResultKind.Fetched, tap = 3),
            page.ui().fetchResult,
        )
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A15: Data Provider Warns About Its Request Limit", businessRules = ["BR-015"])
    @DisplayName("A15: a warning during the Fetch is shown with its end and the risk")
    fun warningDuringTheFetchIsShown() {
        runBlocking { slice.enterCredentials() }
        answerFeeds(SourceOutcome.RequestLimitWarning)
        val page = page(slice.feedsKey)

        page.fetch()

        assertEquals(
            FetchResultUi(
                "Fetched 14:00",
                "Bank Accounts offered: 3 · not added: 3 · Kestrel Feeds warned that Slussen is near its Request Limit · " +
                    "Scheduled Fetches leave it alone until 2026-10-16 14:00 · further requests can get Slussen's access " +
                    "to Kestrel Feeds disabled",
                FetchResultKind.Fetched,
                tap = 1,
            ),
            page.ui().fetchResult,
        )
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A11: Fetch of Several Data Providers", businessRules = ["BR-010"])
    @DisplayName("A11: the Overview fetches all Data Providers in use and shows one line per Data Provider")
    fun overviewFetchesAllDataProviders() {
        runBlocking {
            slice.enterCredentials()
            slice.credentials.enter(slice.openBankingKey, slice.input("setupKey" to ExampleData.SETUP_KEY))
        }
        answerFeeds()
        aBankAccountIsAdded()
        val overview = OverviewViewModel(fixture.services).also { it.load() }
        assertTrue(overview.state.value!!.canFetch)

        overview.fetchAll()

        assertEquals(
            listOf(
                FetchResultUi("Kestrel Feeds · Fetched 14:00", "Bank Accounts offered: 3 · not added: 3", FetchResultKind.Fetched, tap = 1),
                // A4 (phase E5): with no Bank Consent and no Bank Account added for it, nothing is sent, and the way on is said.
                FetchResultUi(
                    "Aurora Open Banking · Not fetched: no Bank Account to read through Aurora Open Banking yet",
                    "Grant a Bank Consent on its page, then add its Bank Accounts · nothing was sent",
                    FetchResultKind.NotFetched,
                    tap = 1,
                ),
            ),
            overview.state.value!!.fetchResults,
        )
        assertEquals(0, slice.openBanking.fetches)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A16: Operator Fetches Despite a Request Limit Warning", businessRules = ["BR-015"])
    @DisplayName("A11, A16: a Data Provider that warned asks for confirmation from the Overview too; confirming fetches that Data Provider")
    fun overviewAsksToConfirmAWarning() {
        runBlocking { slice.enterCredentials() }
        answerFeeds()
        slice.importStatusStore.backOffList += StoredBackOff(
            slice.feedsId, null, BackOffCause.RequestLimitWarning, slice.clock.instant(), slice.clock.instant().plus(Duration.ofHours(24)),
        )
        aBankAccountIsAdded()
        val overview = OverviewViewModel(fixture.services).also { it.load() }

        overview.fetchAll()
        assertEquals("Fetch Kestrel Feeds despite its warning?", overview.state.value!!.fetchWarning!!.title)
        overview.confirmFetch()

        assertNull(overview.state.value!!.fetchWarning)
        assertEquals(
            listOf(FetchResultUi("Kestrel Feeds · Fetched 14:00", "Bank Accounts offered: 3 · not added: 3", FetchResultKind.Fetched, tap = 2)),
            overview.state.value!!.fetchResults,
        )
    }
    @Test
    @UseCase(id = "UC-001", scenario = "Main Success Scenario")
    @DisplayName("Step 1 (P9-16, budget.html#fetch-states): while the Fetch runs, its button shows Fetching with the Data Provider, with progress, and is disabled, here and on the Overview; another tap starts nothing; the earlier result goes; afterwards the button is ready again with the result of the tap")
    fun runningFetchIsShownOnItsButton() {
        runBlocking { slice.enterCredentials() }
        answerFeeds()
        aBankAccountIsAdded()
        val gate = CompletableDeferred<Unit>()
        val page = page(slice.feedsKey)
        val overview = OverviewViewModel(fixture.services).also { it.load() }
        page.fetch()
        slice.clock.advance(Duration.ofHours(2))
        slice.feeds.beforeAnswer = { gate.await() }

        page.fetch()

        assertEquals(FetchButtonUi("Fetching Kestrel Feeds…", enabled = false, running = true), page.ui().fetchButton)
        assertNull(page.ui().fetchResult)
        assertEquals(FetchButtonUi("Fetching Kestrel Feeds…", enabled = false, running = true), overview.state.value!!.fetchButton)
        page.fetch()
        overview.fetchAll()
        assertEquals(2, slice.feeds.fetches)

        gate.complete(Unit)

        assertEquals(FetchButtonUi("Fetch Kestrel Feeds", enabled = true, running = false), page.ui().fetchButton)
        assertEquals(FetchButtonUi("Fetch all Data Providers", enabled = true, running = false), overview.state.value!!.fetchButton)
        assertEquals(
            FetchResultUi("Fetched 16:00", "Bank Accounts offered: 3 · not added: 3", FetchResultKind.Fetched, tap = 2),
            page.ui().fetchResult,
        )
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A11: Fetch of Several Data Providers", businessRules = ["BR-010"])
    @DisplayName("A11 (P9-16): while the Overview fetches all Data Providers, its button shows the Data Provider being fetched and is disabled; the results of the tap follow, one per Data Provider")
    fun overviewShowsWhichDataProviderIsFetched() {
        runBlocking { slice.enterCredentials() }
        answerFeeds()
        aBankAccountIsAdded()
        val gate = CompletableDeferred<Unit>()
        slice.feeds.beforeAnswer = { gate.await() }
        val overview = OverviewViewModel(fixture.services).also { it.load() }
        assertEquals(FetchButtonUi("Fetch all Data Providers", enabled = true, running = false), overview.state.value!!.fetchButton)

        overview.fetchAll()

        assertEquals(FetchButtonUi("Fetching Kestrel Feeds…", enabled = false, running = true), overview.state.value!!.fetchButton)
        assertEquals(emptyList<FetchResultUi>(), overview.state.value!!.fetchResults)
        gate.complete(Unit)
        assertEquals(FetchButtonUi("Fetch all Data Providers", enabled = true, running = false), overview.state.value!!.fetchButton)
        assertEquals(
            listOf(FetchResultUi("Kestrel Feeds · Fetched 14:00", "Bank Accounts offered: 3 · not added: 3", FetchResultKind.Fetched, tap = 1)),
            overview.state.value!!.fetchResults,
        )
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A4: Bank Without Valid Bank Consent", businessRules = ["BR-008"])
    @DisplayName("A4, BR-008 (phase E5): the page of a Data Provider that needs a Bank Consent offers its Fetch; without a Bank Consent nothing is sent, and the result says how to go on")
    fun bankConsentProviderFetchSendsNothingWithoutAConsent() {
        runBlocking { slice.credentials.enter(slice.openBankingKey, slice.input("setupKey" to ExampleData.SETUP_KEY)) }
        val page = page(slice.openBankingKey)

        assertTrue(page.ui().canFetch)
        assertNull(page.ui().fetchUnavailable)
        assertEquals("None yet · a Bank Consent of a Bank lists its Bank Accounts here: grant one under Bank Consents", page.ui().offered!!.emptyText)
        page.fetch()
        assertEquals(
            FetchResultUi(
                "Not fetched: no Bank Account to read through Aurora Open Banking yet",
                "Grant a Bank Consent on its page, then add its Bank Accounts · nothing was sent",
                FetchResultKind.NotFetched,
                tap = 1,
            ),
            page.ui().fetchResult,
        )
        assertEquals(0, slice.openBanking.fetches)
        assertNull(page(slice.feedsKey).ui().fetchUnavailable)
    }

    /** UC-007, UC-013: a Bank Consent of Aurora Sparbank granted, and its Bank Account added, mapped into the Summer House Budget. */
    private fun aBankAccountThroughABankConsent(): Long = runBlocking {
        slice.enterCredentials()
        slice.credentials.enter(slice.openBankingKey, slice.input("setupKey" to ExampleData.SETUP_KEY))
        val listed = ExampleData.budgetsRead().map { budget ->
            slussen.core.port.BudgetToServe(
                budget.reference, budget.name, budget.currency,
                budget.budgetAccounts.map { slussen.core.port.BudgetAccountToStore(it.reference, it.name, it.balance) },
            )
        }
        slice.connectionStore.serveBudgets(listed, setOf("budget-summer"), slice.clock.instant())
        slice.bankConsent.startAnswer = { slussen.pluginapi.provider.ConsentStart.Started("https://aurora.example/sca", null) }
        slice.bankConsent.completeAnswer = { _, _ ->
            slussen.pluginapi.provider.ConsentCompletion.Completed(
                slice.clock.instant().plus(Duration.ofDays(90)),
                listOf(DeliveredBankAccount("aurora-household", AURORA, "Household", "current", ExampleData.EUR, null, BankAccountResult.NotRead(slussen.pluginapi.provider.NotReadCause.NotSelected))),
                slussen.pluginapi.provider.ConsentSession("session-aurora"),
            )
        }
        slice.bankConsents.start(slice.openBankingKey, AURORA, browserAvailable = true)
        slice.bankConsents.complete(slussen.testing.ScriptedBankConsent.answer(ExampleData.CONSENT_RETURN_ADDRESS, "code=c&state=${slice.bankConsent.stateTexts().last()}"))
        val bank = slice.connectionStore.bankNamed(AURORA).id
        val current = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == "Current" }.id
        (
            slice.connectionStore.addBankAccount(
                slussen.core.port.NewBankAccount(
                    "00000000-0000-4000-8000-0000000a0001", slussen.core.port.BankChoice.Known(bank), bank, slice.openBankingId, null, null, null,
                    "Household Current", ExampleData.EUR, slussen.core.port.BankAccountType.Checking, "aurora-household", null, slice.clock.instant(), null, current,
                    importIdentifierKey = slussen.core.identity.IdentifierKeys.generated("00000000-0000-4000-8000-0000000a0001"),
                ),
            ) as slussen.core.port.AddOutcome.Added
            ).bankAccountId.also {
            slice.openBanking.fetchAnswer = { FetchResponse(SourceOutcome.Completed, emptyList(), listOf(DeliveredBankAccount("aurora-household", AURORA, null, null, ExampleData.EUR, null, BankAccountResult.Read(emptyList(), null)))) }
        }
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A22: Fetch at a Bank That Counts It as Unattended", businessRules = ["BR-012"], requirements = ["C-006"])
    @DisplayName("A22 (by the pattern of A16): at a Bank that counts the Fetch as unattended the page says so with the Unattended Accesses used and asks; cancelling sends nothing, confirming fetches")
    fun unattendedBankAsksToConfirm() {
        aBankAccountThroughABankConsent()
        slice.bankConsent.presence = { false }
        val page = page(slice.openBankingKey)

        page.fetch()

        val question = page.ui().fetchWarning!!
        assertEquals("Fetch Aurora Open Banking at a Bank that counts it as unattended?", question.title)
        assertEquals(
            "Slussen cannot show $AURORA that you are present, so it counts each read as unattended. Used in the last 24 hours " +
                "of the 4 Unattended Accesses PSD2 allows: Household Current: transactions 0 of 4, balance 0 of 4.",
            question.text,
        )
        assertEquals("The Bank may refuse; Slussen then waits before asking it again.", question.risk)
        page.cancelFetch()
        assertNull(page.ui().fetchWarning)
        assertEquals(0, slice.openBanking.fetches)

        page.fetch()
        page.confirmFetch()

        assertNull(page.ui().fetchWarning)
        assertEquals(1, slice.openBanking.fetches)
        assertEquals("Fetched 14:00", page.ui().fetchResult!!.text)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A22: Fetch at a Bank That Counts It as Unattended", businessRules = ["BR-012"])
    @DisplayName("A11, A22: the Overview asks too before it reads such a Bank; confirming fetches that Data Provider")
    fun overviewAsksBeforeAnUnattendedBank() {
        aBankAccountThroughABankConsent()
        answerFeeds()
        slice.bankConsent.presence = { false }
        val overview = OverviewViewModel(fixture.services).also { it.load() }

        overview.fetchAll()
        assertEquals("Fetch Aurora Open Banking at a Bank that counts it as unattended?", overview.state.value!!.fetchWarning!!.title)
        assertEquals(0, slice.openBanking.fetches)
        overview.confirmFetch()

        assertNull(overview.state.value!!.fetchWarning)
        assertEquals(1, slice.openBanking.fetches)
        assertTrue(overview.state.value!!.fetchResults.any { it.text == "Aurora Open Banking · Fetched 14:00" }, "${overview.state.value!!.fetchResults}")
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A8: Failure for One Bank Account", businessRules = ["BR-010"])
    @DisplayName("A8: a Fetch that delivered the others names the Bank Account the Data Provider reported a failure for, whose stored data stays unchanged")
    fun failureForOneBankAccountIsNamed() {
        runBlocking { slice.enterCredentials() }
        aFeedsBankAccountIsAdded()
        slice.feeds.fetchAnswer = {
            FetchResponse(
                SourceOutcome.Completed,
                emptyList(),
                listOf(DeliveredBankAccount("acct-4410", "Kestrel Bank", "CHK", "checking", USD, null, BankAccountResult.Failed(FailureKind.Timeout))),
            )
        }
        val page = page(slice.feedsKey)

        page.fetch()

        assertEquals(
            FetchResultUi(
                "Fetched 14:00",
                "Bank Accounts offered: 1 · added and identified: 1 · failed: Kestrel Checking, stored data unchanged",
                FetchResultKind.Fetched,
                tap = 1,
            ),
            page.ui().fetchResult,
        )
    }

    /** Kestrel Checking, added from Kestrel Feeds's Offered Bank Account acct-4410 into Household's Checking (UC-013). */
    private fun aFeedsBankAccountIsAdded() = runBlocking {
        val listed = ExampleData.budgetsRead().map { budget ->
            slussen.core.port.BudgetToServe(
                budget.reference, budget.name, budget.currency,
                budget.budgetAccounts.map { slussen.core.port.BudgetAccountToStore(it.reference, it.name, it.balance) },
            )
        }
        slice.connectionStore.serveBudgets(listed, setOf("budget-household"), slice.clock.instant())
        val bank = slice.connectionStore.bankNamed("Kestrel Bank").id
        slice.offeredStore.replaceOffered(
            slice.feedsId, null, listOf(ExampleData.offered("acct-4410", "CHK", "checking", USD, "4410", null, bank, slice.clock.instant())),
        )
        val checking = slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == "Checking" }.id
        slice.connect.add(
            slice.offeredStore.offered().single().id, checking, "Kestrel Checking", slussen.core.port.BankAccountType.Checking,
            slussen.core.port.BankChoice.Known(bank), null,
        )
    }

    private fun answerChecking(result: BankAccountResult, currency: slussen.pluginapi.value.CurrencyCode = USD, accounts: List<DeliveredBankAccount> = emptyList()) {
        slice.feeds.fetchAnswer = {
            FetchResponse(
                SourceOutcome.Completed,
                emptyList(),
                listOf(DeliveredBankAccount("acct-4410", "Kestrel Bank", "CHK", "checking", currency, null, result)) + accounts,
            )
        }
    }

    private fun household() = BudgetViewModel(fixture.services, runBlocking { slice.connectionStore.budgets().single { it.name == "Household" }.id })
        .also { it.load() }.state.value!!

    @Test
    @UseCase(id = "UC-001", scenario = "A19: Selected Bank Account Not Delivered")
    @DisplayName("A19 (budget.html#not-delivered): the Fetch result names the Bank Account not delivered; its card on the Budget tab shows the Blocked Reason not delivered by the Data Provider with the time of the Fetch, the advice to check it there, and Fetch again")
    fun notDeliveredIsShown() {
        runBlocking { slice.enterCredentials() }
        aFeedsBankAccountIsAdded()
        slice.feeds.fetchAnswer = { FetchResponse(SourceOutcome.Completed, emptyList(), emptyList()) }
        val page = page(slice.feedsKey)

        page.fetch()

        assertEquals(
            FetchResultUi(
                "Fetched 14:00",
                "Bank Accounts offered: 0 · not delivered by Kestrel Feeds: Kestrel Checking, stored data unchanged · check at " +
                    "Kestrel Feeds that it is still connected there, then fetch again",
                FetchResultKind.Fetched,
                tap = 1,
            ),
            page.ui().fetchResult,
        )
        val line = household().bankAccounts.single().blocked.single()
        assertEquals("Blocked: Kestrel Checking, not delivered by Kestrel Feeds · 2026-10-15 14:00", line.text)
        assertEquals(
            "Kestrel Feeds answered without this Bank Account; its Bank Transactions and Account Balance are kept unchanged. " +
                "Check at Kestrel Feeds that Kestrel Checking is still connected there, then fetch again.",
            line.advice,
        )
        assertEquals(RemedyAction("Fetch again", available = true, service = slice.feedsKey, note = null), line.action)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A20: Bank's Sign-In at the Data Provider Needed", requirements = ["NFR-012"])
    @DisplayName("A20 (budget.html#sign-in-needed), NFR-012: the Bank's sign-in at the Data Provider is shown in Slussen's words, naming the Data Provider, with the action to sign in there and fetch again; the credentials in Slussen stay as they are")
    fun signInNeededIsShown() {
        runBlocking { slice.enterCredentials() }
        aFeedsBankAccountIsAdded()
        answerChecking(BankAccountResult.SignInNeeded)
        val page = page(slice.feedsKey)

        page.fetch()

        assertEquals(
            "Bank Accounts offered: 1 · added and identified: 1 · the Bank's sign-in at Kestrel Feeds needs you: Kestrel Checking, " +
                "stored data unchanged · sign in to the Bank again at Kestrel Feeds, then fetch again",
            page.ui().fetchResult!!.detail,
        )
        val line = household().bankAccounts.single().blocked.single()
        assertEquals("Blocked: Kestrel Checking, the Bank's sign-in at Kestrel Feeds needs you", line.text)
        assertEquals(
            "Kestrel Feeds cannot read this Bank until you sign in to it again there; its Bank Transactions and Account Balance " +
                "are kept unchanged. Sign in to the Bank of Kestrel Checking again at Kestrel Feeds, then fetch again. Your " +
                "Kestrel Feeds credentials in Slussen stay as they are.",
            line.advice,
        )
        assertEquals(RemedyAction("Fetch again", available = true, service = slice.feedsKey, note = null), line.action)
        assertEquals("Accepted 2026-10-15", page.ui().credentials)
        assertNull(page.ui().blocked)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A21: Balance in Another Currency")
    @DisplayName("A21 (bank-account.html#balance-other-currency): a balance reported in another currency is named with both currencies on the Bank Account, not stored, nothing converted, and nothing is needed now")
    fun balanceInAnotherCurrencyIsShown() {
        runBlocking { slice.enterCredentials() }
        aFeedsBankAccountIsAdded()
        answerChecking(BankAccountResult.Read(emptyList(), amount(4700)), currency = ExampleData.EUR)
        val page = page(slice.feedsKey)

        page.fetch()

        assertEquals(
            "Bank Accounts offered: 1 · added and identified: 1 · Kestrel Checking: balance reported in EUR, expected USD, not stored",
            page.ui().fetchResult!!.detail,
        )
        val card = household().bankAccounts.single()
        assertEquals(
            "Balance reported in EUR, expected USD · at the Fetch of 2026-10-15 14:00 Kestrel Feeds reported it in EUR; it was " +
                "not stored and no amount was converted. Nothing is needed now. If it happens again, check at Kestrel Feeds " +
                "which currency it shows for Kestrel Checking.",
            card.balanceNotice,
        )
        assertTrue(card.blocked.isEmpty())
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A21: Balance in Another Currency")
    @DisplayName("A21 step 2 (bank-account.html#balance-other-currency): the Bank Account's own screen names both currencies and that nothing is needed now, keeps the previous Account Balance with its own time, and shows the Bank Transactions of the Fetch with their statuses as usual")
    fun bankAccountScreenShowsTheBalanceInAnotherCurrency() {
        runBlocking { slice.enterCredentials() }
        aFeedsBankAccountIsAdded()
        answerChecking(BankAccountResult.Read(emptyList(), amount(5071, 100)))
        page(slice.feedsKey).fetch()
        slice.clock.advance(Duration.ofHours(1))
        answerChecking(
            BankAccountResult.Read(
                listOf(slussen.pluginapi.provider.ProviderTransaction.Interpretable("TX-1", java.time.LocalDate.of(2026, 10, 14), amount(-64, 180), USD, "Corner Grocer", null, booked = true)),
                amount(4700),
            ),
            currency = ExampleData.EUR,
        )
        page(slice.feedsKey).fetch()
        val checking = runBlocking { slice.connectionStore.bankAccounts().single().id }

        val ui = slussen.app.ui.bankaccount.BankAccountViewModel(fixture.services, checking).also { it.load() }.state.value.ui!!

        assertEquals(
            "Balance reported in EUR, expected USD · at the Fetch of 2026-10-15 15:00 Kestrel Feeds reported it in EUR; it was " +
                "not stored and no amount was converted. Nothing is needed now. If it happens again, check at Kestrel Feeds " +
                "which currency it shows for Kestrel Checking.",
            ui.balanceNotice,
        )
        assertTrue(ui.balance!!.startsWith("Bank balance 5,071.10 as of 14:00"), ui.balance)
        assertEquals(listOf("Corner Grocer"), ui.weeks.flatMap { it.lines }.map { it.payee })
        assertTrue(ui.blocked.isEmpty())
    }

    @Test
    @UseCase(id = "UC-001", scenario = "Main Success Scenario", requirements = ["NFR-023"])
    @DisplayName("NFR-023 (review 6): a Fetch on a Data Provider's page that stops because the stored data cannot be used says so at the Fetch, with fetching again as the next action, instead of a crash")
    fun fetchThatStopsOnTheStoredData() {
        runBlocking { slice.enterCredentials() }
        val page = page(slice.feedsKey)
        slice.coordinatorStore.failsToRead = true

        page.fetch()

        val result = page.ui().fetchResult!!
        assertEquals("The Fetch stopped: Slussen could not use the data stored on this device", result.text)
        assertEquals("Fetch again; Recent Fetches shows what was stored.", result.detail)
        assertEquals(slussen.app.ui.components.FetchResultKind.Failed, result.kind)
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A8: Failure for One Bank Account", businessRules = ["BR-009"])
    @DisplayName("A8 (S-B-55): a Bank that does not give the fetch period, and a Bank Account its Bank Session could not keep, are each told with a reason of its own; only the period has remedies")
    fun failuresThroughABankConsentHaveTheirReasons() {
        aBankAccountThroughABankConsent()
        listOf(
            FailureKind.PeriodNotGiven to "failed: Household Current (the Bank does not give the fetch period asked for · set a shorter fetch period in Settings, or fetch soon after renewing the Bank Consent), stored data unchanged",
            FailureKind.NotHeldByBankSession to "failed: Household Current (this Bank has more Bank Accounts than Slussen keeps for one Bank Consent, so this one cannot be read), stored data unchanged",
            FailureKind.UnreadableAnswer to "failed: Household Current (its answer could not be read), stored data unchanged",
        ).forEachIndexed { at, (kind, text) ->
            slice.clock.advance(Duration.ofDays(1))
            slice.openBanking.fetchAnswer = { FetchResponse(SourceOutcome.Completed, emptyList(), listOf(DeliveredBankAccount("aurora-household", AURORA, null, null, ExampleData.EUR, null, BankAccountResult.Failed(kind)))) }
            val page = page(slice.openBankingKey)
            page.fetch()
            assertTrue(text in page.ui().fetchResult!!.detail!!, "$at: ${page.ui().fetchResult}")
        }
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A4: Bank Without Valid Bank Consent", businessRules = ["BR-008"])
    @DisplayName("S-B-140: with a Bank Consent granted and its Bank Accounts imported but not mapped, the result says how many and leads to Account Mappings")
    fun importedButNotMappedLeadsToAccountMappings() {
        aBankAccountThroughABankConsent()
        runBlocking { slice.connectionStore.bankAccountList.clear() }
        val page = page(slice.openBankingKey)
        page.fetch()
        assertEquals(
            FetchResultUi(
                "Not fetched: 1 Bank Account is imported, but not mapped yet",
                "Map in Account Mappings, then fetch · nothing was sent",
                FetchResultKind.NotFetched,
                tap = 1,
                leadsToMappings = true,
            ),
            page.ui().fetchResult,
        )
    }

    @Test
    @UseCase(id = "UC-001", scenario = "A4: Bank Without Valid Bank Consent", businessRules = ["BR-008"])
    @DisplayName("S-B-55, S-B-140: with a Bank Consent granted and none of its Bank Accounts imported, the result says to import them on the Data Provider's page, which the Overview names too")
    fun grantedButNoneImportedSaysToImportThem() {
        aBankAccountThroughABankConsent()
        runBlocking {
            slice.connectionStore.bankAccountList.clear()
            slice.connectionStore.leaveOut(listOf(slussen.core.port.NewLeftOutBankAccount(slice.openBankingId, "aurora-household", "Household", slice.clock.instant())))
        }
        val page = page(slice.openBankingKey)
        page.fetch()
        assertEquals(
            FetchResultUi(
                "Not fetched: a Bank Consent is granted, but no Bank Account is mapped or waits to be mapped",
                "Import them under Offered Bank Accounts on the page of Aurora Open Banking · nothing was sent",
                FetchResultKind.NotFetched,
                tap = 1,
            ),
            page.ui().fetchResult,
        )
    }

    private companion object {
        const val AURORA = "Aurora Sparbank (FI)"
    }
}
