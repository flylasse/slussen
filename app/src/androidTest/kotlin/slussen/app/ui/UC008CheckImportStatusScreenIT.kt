package slussen.app.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import de.mannodermaus.junit5.compose.createComposeExtension
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import slussen.app.ui.budget.BankAccountListed
import slussen.app.ui.budget.BlockedLine
import slussen.app.ui.budget.BudgetScreen
import slussen.app.ui.budget.BudgetUi
import slussen.app.ui.budget.SentBeforeTheMoveCard
import slussen.app.ui.budget.RemedyAction
import slussen.app.ui.budget.SourceCard
import slussen.app.ui.overview.OverviewScreen
import slussen.app.ui.overview.OverviewViewModel
import slussen.app.ui.theme.SlussenTheme
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.ServiceKey
import slussen.pluginapi.testfixtures.UseCase

@OptIn(ExperimentalTestApi::class)
@DisplayName("UC-008: Check Import Status, the screen on a device")
class UC008CheckImportStatusScreenIT {
    @JvmField
    @RegisterExtension
    val compose = createComposeExtension()

    @Test
    @UseCase(id = "UC-008", scenario = "A8: First Upload Matching Open", businessRules = ["BR-009", "BR-006"])
    @DisplayName("A8, A9 (P9-17, overview.html#first-added): First Upload Matching is shown with its explanation and reason line, and Start First Upload Matching is available and opens it")
    fun firstUploadMatchingIsShownAndStarts() = compose.use {
        val fixture = ScreenFixture()
        aBankAccountIsAdded(fixture)
        fixture.slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.NewInstallation, fixture.slice.clock.instant())
        val viewModel = OverviewViewModel(fixture.services)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        var started = false
        setContent {
            SlussenTheme {
                viewModel.state.collectAsState().value?.let {
                    OverviewScreen(it, onBudget = {}, onOpenSettings = {}, onStartFirstUploadMatching = { started = true }, onRecentFetches = {},
                        onFetchAll = {}, onConfirmFetch = {}, onCancelFetch = {})
                }
            }
        }

        // The banner and each Budget card both say it (BR-009, `overview.html#recovery`).
        onAllNodesWithText("Uploads wait for First Upload Matching", substring = true).onFirst().assertExists()
        onNodeWithText("Before Slussen uploads anything", substring = true).assertExists()
        onNodeWithText("This is a new installation.", substring = true).assertExists()
        onNodeWithText("comes with Uploads in a later version", substring = true).assertDoesNotExist()
        onNodeWithText("Start First Upload Matching").assertIsEnabled().performClick()
        assertEquals(true, started)
        // P9-14: the Fetch stays offered, and the explanation says that fetching works as usual.
        onNodeWithText("Fetch all Data Providers").assertIsEnabled()
        onNodeWithText("etching works as usual", substring = true).assertExists()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", businessRules = ["BR-012"], requirements = ["NFR-005"])
    @DisplayName("A1, BR-012, A7 (overview.html#damaged, #backup-warning, issue #26): each part that could not be read is named with what it started from and the next action or that none is needed; the backup warning says that no action makes it smaller and none is needed")
    fun noticesNameTheNextAction() = compose.use {
        val fixture = ScreenFixture(
            unreadableParts = listOf(
                slussen.core.port.UnreadablePart(slussen.core.port.StoredPart.DecisionJournal, startedFromLastGoodCopy = false),
                slussen.core.port.UnreadablePart(slussen.core.port.StoredPart.CredentialsConsentsAndOfferedBankAccounts, startedFromLastGoodCopy = false),
            ),
        )
        aBankAccountIsAdded(fixture)
        fixture.slice.backupSize.bytes = (21.3 * 1024 * 1024).toLong()
        val viewModel = OverviewViewModel(fixture.services)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        setContent {
            SlussenTheme {
                viewModel.state.collectAsState().value?.let {
                    OverviewScreen(it, onBudget = {}, onOpenSettings = {}, onStartFirstUploadMatching = {}, onRecentFetches = {},
                        onFetchAll = {}, onConfirmFetch = {}, onCancelFetch = {})
                }
            }
        }

        onNodeWithText("Stored data could not be read: Decision Journal").assertExists()
        onNodeWithText("Started empty: the Decision Journal has no last good copy", substring = true).assertExists()
        onNodeWithText("nothing else is affected, no action is needed", substring = true).assertExists()
        onNodeWithText("Stored data could not be read: service credentials, Bank Consents and Offered Bank Accounts").assertExists()
        onNodeWithText("enter the credentials of each service again in Settings", substring = true).assertExists()
        onNodeWithText("last good copy, made at an earlier start", substring = true).assertDoesNotExist()
        onNodeWithText("Uploads wait for First Upload Matching", substring = true).assertDoesNotExist()
        onNodeWithText("Backed-up data nears Android's backup limit").assertExists()
        // S-B-114 (proposed): the warning says what a lost phone then loses since the last backup.
        onNodeWithText("a lost phone then loses everything changed since the last backup", substring = true).assertExists()
        onNodeWithText("Slussen has no action that makes it smaller", substring = true).assertExists()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A10: No Bank Account Added Yet", businessRules = ["BR-011", "BR-012"])
    @DisplayName("A1, A10, BR-011, BR-012 (review 1): stored data that could not be read is named above the first-run card, also with no Bank Account added")
    fun noticeAboveTheFirstRunCard() = compose.use {
        val fixture = ScreenFixture(
            startKind = slussen.core.port.StartKind.LastGoodCopy,
            unreadableParts = listOf(
                slussen.core.port.UnreadablePart(slussen.core.port.StoredPart.TransactionsDecisionsAndSettings, startedFromLastGoodCopy = false),
            ),
        )
        val viewModel = OverviewViewModel(fixture.services)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        setContent {
            SlussenTheme {
                viewModel.state.collectAsState().value?.let {
                    OverviewScreen(it, onBudget = {}, onOpenSettings = {}, onStartFirstUploadMatching = {}, onRecentFetches = {},
                        onFetchAll = {}, onConfirmFetch = {}, onCancelFetch = {})
                }
            }
        }

        onNodeWithText("Stored data could not be read: stored transactions, decisions and settings").assertExists()
        onNodeWithText("set Slussen up again with the card below", substring = true).assertExists()
        onNodeWithText("Set up Slussen in Settings").assertExists()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A10: No Bank Account Added Yet", businessRules = ["BR-011"])
    @DisplayName("A10: with no Bank Account added, the Overview shows only the card that leads to Settings and names the next thing")
    fun firstStartShowsOnlyTheCard() = compose.use {
        val fixture = ScreenFixture()
        fixture.slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.NewInstallation, fixture.slice.clock.instant())
        var settingsOpened = false
        val viewModel = OverviewViewModel(fixture.services)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        setContent {
            SlussenTheme {
                viewModel.state.collectAsState().value?.let {
                    OverviewScreen(it, onBudget = {}, onOpenSettings = { settingsOpened = true }, onStartFirstUploadMatching = {}, onRecentFetches = {},
                        onFetchAll = {}, onConfirmFetch = {}, onCancelFetch = {})
                }
            }
        }

        onNodeWithText("Set up Slussen in Settings").assertExists()
        onNodeWithText("Next: enter the ${slussen.testing.ExampleData.BUDGET_APP_NAME} credentials").assertExists()
        onNodeWithText("Uploads wait for First Upload Matching").assertDoesNotExist()
        onNodeWithText("Fetch all Data Providers").assertDoesNotExist()
        onNodeWithText("Open Settings").performClick()
        org.junit.jupiter.api.Assertions.assertTrue(settingsOpened)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-003"])
    @DisplayName("BR-003 (S-B-126, budget.html#sent-before-the-move): a send counted in this Budget whose Bank Account is mapped elsewhere now stands on a card of its own naming both")
    fun aSendCountedAfterTheMoveIsShown() = compose.use {
        val ui = BudgetUi(
            title = "Household",
            subtitle = "Budget · USD",
            sources = emptyList(),
            bankAccounts = emptyList(),
            sentBeforeTheMove = listOf(SentBeforeTheMoveCard(1, "Kestrel Checking", "Now mapped into Summer House", "Eligible 1 · waiting for a decision 0", "Sent to Household before.")),
        )
        setContent { SlussenTheme { BudgetScreen(ui, onRemedy = {}, onStartFirstUploadMatching = {}) } }

        onNodeWithText("Kestrel Checking").assertExists()
        onNodeWithText("Now mapped into Summer House · Eligible 1 · waiting for a decision 0").assertExists()
        onNodeWithText("Sent to Household before.").assertExists()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-006", "BR-013"])
    @DisplayName("Steps 5-8, BR-013 (budget.html#household, S-B-137): the entry of a Bank Account is one button that opens it, wherever it is tapped, while its remedy and the entry to what waits keep their own taps")
    fun theWholeEntryOpensTheBankAccount() = compose.use {
        val taps = mutableListOf<String>()
        val ui = BudgetUi(
            title = "Household", subtitle = "Budget · USD", waiting = WaitingEntryUi("Waiting for your decision · 1", "including Guessed Transfers: 1"), sources = emptyList(),
            bankAccounts = listOf(
                BankAccountListed(
                    bankAccountId = 7, name = "Kestrel Checking",
                    chips = listOf(CardChip("Guessed Transfer 1", ChipTone.Attention)),
                    balance = "5,135.28",
                    blocked = listOf(BlockedLine("Blocked: Kestrel Checking, Fetch failed", RemedyAction("Fetch again", true, ServiceKey.dataProvider(1), null))),
                ),
            ),
        )
        setContent {
            SlussenTheme {
                BudgetScreen(ui, onRemedy = { taps += it.title }, onStartFirstUploadMatching = {}, onBankAccount = { taps += "Bank Account $it" }, onWaiting = { taps += "Waiting" })
            }
        }

        onNode(hasScrollAction()).performScrollToNode(hasText("Kestrel Checking"))
        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        onNode(hasText("Kestrel Checking") and hasText("5,135.28") and button).assertExists()
        assertEquals("open this Bank Account", onNodeWithText("Kestrel Checking").fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        onNodeWithText("Kestrel Checking", useUnmergedTree = true).performClick()
        onNodeWithText("5,135.28", useUnmergedTree = true).performClick()
        onNodeWithText("Guessed Transfer 1", useUnmergedTree = true).performClick()
        assertEquals(List(3) { "Bank Account 7" }, taps)
        taps.clear()
        onNodeWithText("Fetch again").performClick()
        onNodeWithText("Waiting for your decision · 1").performClick()
        assertEquals(listOf("Fetch again", "Waiting"), taps)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A6: Operator Takes the Remedy", businessRules = ["BR-006"])
    @DisplayName("A6: a Blocked Reason shows its remedy; entering credentials and fetching again are available, granting a Bank Consent is not and says so plainly (P9-13)")
    fun remediesAreShown() = compose.use {
        var opened: ServiceKey? = null
        val ui = BudgetUi(
            title = "Household",
            subtitle = "Budget · USD",
            sources = listOf(
                SourceCard(
                    name = "Kestrel Feeds",
                    kind = "Data Provider",
                    health = "Source Health: no Fetch yet",
                    freshness = "Freshness: no data yet",
                    blocked = listOf(
                        BlockedLine("Blocked: Kestrel Feeds, credentials missing", RemedyAction("Enter credentials", true, ServiceKey.dataProvider(1), null)),
                        BlockedLine("Blocked: Kestrel Feeds, Fetch failed", RemedyAction("Fetch again", true, ServiceKey.dataProvider(1), null)),
                        BlockedLine("Blocked: Aurora Current, missing Bank Consent", RemedyAction("Grant Bank Consent", true, ServiceKey.dataProvider(2), null)),
                    ),
                ),
            ),
            bankAccounts = emptyList(),
        )
        setContent { SlussenTheme { BudgetScreen(ui, onRemedy = { opened = it.service }, onStartFirstUploadMatching = {}) } }

        onNodeWithText("Grant Bank Consent").assertIsEnabled()
        onNodeWithText("Nothing is uploaded in this version", substring = true).assertDoesNotExist()
        onNodeWithText("Fetch again").assertIsEnabled()
        onNodeWithText("Enter credentials").performClick()
        assertEquals(ServiceKey.dataProvider(1), opened)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", requirements = ["NFR-023"])
    @DisplayName("Step 1, NFR-023 (FR-040, UC-003, budget.html#ynab-read-states): the Overview's line of the Budget App offers Read again; tapped, it answers on the line with the time of the read, and the Budget shows its statuses as of it")
    fun overviewReadsTheBudgetAppAgain() = compose.use {
        val fixture = ScreenFixture()
        aBankAccountIsAdded(fixture)
        val name = slussen.testing.ExampleData.BUDGET_APP_NAME
        val viewModel = OverviewViewModel(fixture.services)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        setContent {
            SlussenTheme {
                viewModel.state.collectAsState().value?.let {
                    OverviewScreen(it, onBudget = {}, onOpenSettings = {}, onStartFirstUploadMatching = {}, onRecentFetches = {},
                        onFetchAll = {}, onConfirmFetch = {}, onCancelFetch = {}, onReadAgain = viewModel::readAgain)
                }
            }
        }

        onNodeWithText("$name · not read yet").assertExists()
        onNodeWithText("Read $name again").assertIsEnabled().performClick()
        waitUntil(5_000) { onAllNodesWithText("$name read 14:00 · statuses as of 14:00").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("$name · read 14:00").assertExists()
        onNodeWithText("Statuses as of 14:00").assertExists()
        onNodeWithText("Read $name again").assertIsEnabled()
        assertEquals(0, fixture.slice.feeds.fetches)
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", requirements = ["NFR-023"])
    @DisplayName("Step 5, NFR-023 (UC-003 A1, budget.html#budget-app-unreadable, #first-read-failed): a Budget tab whose read failed says so on its line of the Budget App with the time, keeps its statuses from the last successful read, and names the read as the remedy")
    fun budgetTabShowsAFailedRead() = compose.use {
        val fixture = ScreenFixture()
        aBankAccountIsAdded(fixture)
        val name = slussen.testing.ExampleData.BUDGET_APP_NAME
        val care = kotlinx.coroutines.runBlocking { fixture.slice.connectionStore.budgets().single { it.served }.id }
        val viewModel = slussen.app.ui.budget.BudgetViewModel(fixture.services, care)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        setContent {
            SlussenTheme {
                viewModel.state.collectAsState().value?.let {
                    BudgetScreen(it, onRemedy = {}, onStartFirstUploadMatching = {}, onReadAgain = viewModel::readAgain)
                }
            }
        }

        // A successful read first, then one an hour later that fails.
        onNodeWithText("Read $name again").performClick()
        waitUntil(5_000) { onAllNodesWithText("$name read 14:00 · statuses as of 14:00").fetchSemanticsNodes().isNotEmpty() }
        fixture.slice.clock.advance(java.time.Duration.ofHours(1))
        fixture.slice.budgetApp.reader.changesAnswer = {
            slussen.pluginapi.budgetapp.ReadResult.TransientFailure(slussen.pluginapi.request.FailureKind.ServiceUnavailable)
        }
        onNodeWithText("Read $name again").performClick()
        waitUntil(5_000) { onAllNodesWithText("$name not read 15:00", substring = true).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("$name · last read 14:00 · read failed 15:00").assertExists()
        onNodeWithText(
            "Statuses as of 14:00, its last successful read · the read of 15:00 failed: the service is unavailable",
        ).assertExists()
        onNodeWithText("Read $name again to bring them up to date; nothing else is needed.").assertExists()
    }

    /** The Bank Account screen of [bankAccountId], wired as `SlussenScreens` wires it. */
    private fun bankAccountScreen(fixture: ScreenFixture, bankAccountId: Long): slussen.app.ui.bankaccount.BankAccountViewModel {
        val viewModel = slussen.app.ui.bankaccount.BankAccountViewModel(fixture.services, bankAccountId)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        return viewModel
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario")
    @DisplayName("Steps 4-5 (budget.html → bank-account.html#checking-by-date, review 4a): the Bank Account entry of the Budget tab opens its screen, whose list shows each Bank Transaction newest first under week headings with its status; a tap opens its details over the list, which system back and Close each close again; Details opens what the Bank Account is")
    fun bankAccountListAndOneSheet() = compose.use {
        val fixture = ScreenFixture()
        val scenario = slussen.testing.EveryStatusScenario(fixture.slice)
        kotlinx.coroutines.runBlocking { scenario.compareEveryStatus() }
        val household = kotlinx.coroutines.runBlocking { fixture.slice.connectionStore.budgets().single { it.name == "Household" }.id }
        val budget = slussen.app.ui.budget.BudgetViewModel(fixture.services, household)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { budget.load() }
        val viewModel = bankAccountScreen(fixture, scenario.bankAccount("Kestrel Checking"))
        var opened: Long? = null
        var onBankAccount by androidx.compose.runtime.mutableStateOf(false)
        setContent {
            SlussenTheme {
                if (!onBankAccount) {
                    budget.state.collectAsState().value?.let {
                        BudgetScreen(it, onRemedy = {}, onStartFirstUploadMatching = {}, onBankAccount = { id -> opened = id; onBankAccount = true })
                    }
                } else {
                    slussen.app.ui.bankaccount.BankAccountScreen(
                        viewModel.state.collectAsState().value, onBack = {}, onOpen = viewModel::open, onStatuses = viewModel::openStatuses,
                        onClose = viewModel::close,
                    )
                }
            }
        }

        // S-B-137: a tap on the card opens it, wherever it lands; here on its first line, its name.
        onNode(hasScrollAction()).performScrollToNode(hasText("Kestrel Checking"))
        onNodeWithText("Bank Transactions and their statuses", substring = true).assertDoesNotExist()
        onNodeWithText("Kestrel Checking", useUnmergedTree = true).performClick()
        assertEquals(scenario.bankAccount("Kestrel Checking"), opened)
        onNodeWithText("Household → Budget Account Checking · Kestrel Bank · Kestrel Feeds").assertExists()
        // BR-014: the dates it covers, its Source Health and the rest are in the info overlay.
        onNodeWithText("Newest first · 2026-09-29 to 2026-10-16").assertDoesNotExist()
        onNodeWithText("Details ›").performClick()
        waitUntil(5_000) { onAllNodesWithText("Newest first · 2026-09-29 to 2026-10-16").fetchSemanticsNodes().isNotEmpty() }
        androidx.test.espresso.Espresso.pressBack()
        waitUntil(5_000) { onAllNodesWithText("Newest first · 2026-09-29 to 2026-10-16").fetchSemanticsNodes().isEmpty() }
        onNode(hasScrollAction()).performScrollToNode(hasText("This week · from Monday 10-12".uppercase()))
        onNodeWithText("This week · from Monday 10-12".uppercase()).assertExists()
        onNode(hasScrollAction()).performScrollToNode(hasText("Northwind Power"))
        onNodeWithText("Northwind Power").assertExists()
        onNodeWithText("A possible pairing with your Typed Entry; nothing paired or written yet").assertExists()
        onAllNodesWithText("Match For Typed Entry").onFirst().assertExists()
        onNodeWithText("Northwind Power").performClick()
        waitUntil(5_000) { onAllNodesWithText("Northwind Power · −88.40 USD").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("1 · Northwind 2026-10-11 −88.40 in Budget Account Checking").assertExists()
        androidx.test.espresso.Espresso.pressBack()
        waitUntil(5_000) { onAllNodesWithText("Northwind Power · −88.40 USD").fetchSemanticsNodes().isEmpty() }
        // NFR-024: the list is where it was.
        onNodeWithText("Northwind Power").performClick()
        waitUntil(5_000) { onAllNodesWithText("Close").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Close").performScrollTo().performClick()
        waitUntil(5_000) { onAllNodesWithText("Close").fetchSemanticsNodes().isEmpty() }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario")
    @DisplayName("Step 5 (bank-account.html#fetched-empty, review 2b): a Bank Account whose Fetch succeeded without Bank Transactions says so with the Fetch, not as a failure")
    fun bankAccountFetchedButEmpty() = compose.use {
        val fixture = ScreenFixture()
        val scenario = slussen.testing.EveryStatusScenario(fixture.slice)
        val saver = kotlinx.coroutines.runBlocking {
            scenario.serve()
            scenario.addBankAccount("Bonus Saver", "Reserve Savings", slussen.core.port.BankAccountType.Savings)
        }
        fixture.slice.importStatusStore.fetches += slussen.core.port.StoredFetch(
            77, fixture.slice.feedsId, fixture.slice.clock.instant().minus(java.time.Duration.ofMinutes(15)), slussen.core.port.StartedBy.Operator,
            slussen.core.port.FetchOutcome.Fetched,
            listOf(slussen.core.port.StoredFetchResult(saver, slussen.core.port.FetchResultOutcome.Fetched, 0)),
        )
        val viewModel = bankAccountScreen(fixture, saver)
        setContent {
            SlussenTheme {
                slussen.app.ui.bankaccount.BankAccountScreen(viewModel.state.collectAsState().value, onBack = {}, onOpen = {}, onStatuses = {}, onClose = {})
            }
        }

        onNodeWithText("No Bank Transactions: the Fetch of 2026-10-15 13:45 by Kestrel Feeds succeeded", substring = true).assertExists()
        onNodeWithText("Nothing is wrong and no action is needed", substring = true).assertExists()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-003", "BR-013", "BR-014"], requirements = ["NFR-025"])
    @DisplayName("NFR-025: a Budget where all is well has one line for its Source, one entry with balance and a quiet match for its Bank Account, and no card for decisions, Transfers or an Upload; on the Bank Account screen a New and an Already In Budget App line say no more than their status")
    fun nothingThatSaysOnlyThatAllIsWell() = compose.use {
        val fixture = ScreenFixture()
        val scenario = slussen.testing.EveryStatusScenario(fixture.slice)
        kotlinx.coroutines.runBlocking { scenario.compareEveryStatus() }
        val viewModel = bankAccountScreen(fixture, scenario.bankAccount("Kestrel Checking"))
        val ui = BudgetUi(
            title = "Household", subtitle = "Budget · USD", nothingToUpload = "Nothing to upload", listTimes = "Bank Accounts · checked 13:20",
            sources = listOf(SourceCard("Kestrel Feeds", "Data Provider", "Source Health: Fetched", "Freshness: data as of 13:20", emptyList(), healthy = "Fetched 13:20 · data as of 13:20")),
            bankAccounts = List(8) { BankAccountListed(it.toLong(), "Bank Account $it", "100.00", DifferenceShown("✓ 0.00", DifferenceTone.Match)) },
        )
        var onBudget by androidx.compose.runtime.mutableStateOf(true)
        setContent {
            SlussenTheme {
                if (onBudget) {
                    BudgetScreen(ui, onRemedy = {}, onStartFirstUploadMatching = {})
                } else {
                    slussen.app.ui.bankaccount.BankAccountScreen(viewModel.state.collectAsState().value, onBack = {}, onOpen = {}, onStatuses = {}, onClose = {})
                }
            }
        }

        onNodeWithText("Fetched 13:20 · data as of 13:20").assertExists()
        onNodeWithText("Source Health", substring = true).assertDoesNotExist()
        onNodeWithText("Eligible", substring = true).assertDoesNotExist()
        onNodeWithText("Waiting for your decision", substring = true).assertDoesNotExist()
        onNodeWithText("Last Upload", substring = true).assertDoesNotExist()
        // The whole list fits together without scrolling (the plan's density goal).
        onNodeWithText("Bank Account 7").assertIsDisplayed()

        onBudget = false
        onNode(hasScrollAction()).performScrollToNode(hasText("Already In Budget App"))
        onNodeWithText("already holds it under Slussen's own Import Identifier", substring = true).assertDoesNotExist()
        onNodeWithText("No match in", substring = true).assertDoesNotExist()
    }

    /** The Recent Fetches of [viewModel], wired as `SlussenScreens` wires them. */
    @androidx.compose.runtime.Composable
    private fun RecentFetches(
        viewModel: slussen.app.ui.fetches.RecentFetchesViewModel,
        onRemedy: (RemedyAction) -> Unit = {},
        onFetchAll: () -> Unit = {},
    ) = slussen.app.ui.fetches.RecentFetchesScreen(
        state = viewModel.state.collectAsState().value,
        onBack = {},
        onOpen = viewModel::open,
        onClose = viewModel::close,
        onFetchAll = onFetchAll,
        onRemedy = onRemedy,
    )

    @Test
    @UseCase(id = "UC-008", scenario = "A5: Recent Fetch Outcomes", businessRules = ["BR-008"])
    @DisplayName("A5, UC-001 A19, A20 (fetch-history.html#list, #fetch-detail): a Fetch that delivered one Bank Account and not the others says so in its line and that something is still needed now; a tap opens the outcome of each Bank Account with the action that leads to its remedy, which Close and system back close again")
    fun recentFetchDetail() = compose.use {
        val fixture = ScreenFixture()
        val scenario = slussen.testing.EveryStatusScenario(fixture.slice)
        kotlinx.coroutines.runBlocking {
            scenario.serve()
            scenario.addBankAccount("Kestrel Checking", "Checking")
            scenario.addBankAccount("Kestrel Reserve", "Reserve Savings", slussen.core.port.BankAccountType.Savings)
        }
        fixture.slice.importStatusStore.fetches += slussen.core.port.StoredFetch(
            77, fixture.slice.feedsId, fixture.slice.clock.instant().minus(java.time.Duration.ofMinutes(30)), slussen.core.port.StartedBy.Operator,
            slussen.core.port.FetchOutcome.Fetched,
            listOf(
                slussen.core.port.StoredFetchResult(scenario.bankAccount("Kestrel Checking"), slussen.core.port.FetchResultOutcome.Fetched, 2),
                slussen.core.port.StoredFetchResult(scenario.bankAccount("Kestrel Reserve"), slussen.core.port.FetchResultOutcome.NotDelivered, 0),
            ),
        )
        val viewModel = slussen.app.ui.fetches.RecentFetchesViewModel(fixture.services)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        var remedy: RemedyAction? = null
        setContent { SlussenTheme { RecentFetches(viewModel, onRemedy = { remedy = it }) } }

        onNodeWithText("2026-10-15 13:30 · Kestrel Feeds · started by you").assertExists()
        onNodeWithText("Bank Accounts fetched: 1 of 2 · Kestrel Reserve: not delivered").assertExists()
        onNodeWithText("Still needed now: Kestrel Reserve, not delivered by Kestrel Feeds (13:30): fetch again").assertExists()
        onNodeWithText("2026-10-15 13:30 · Kestrel Feeds · started by you").performClick()
        onNodeWithText("Fetch of 2026-10-15 13:30").assertExists()
        onNodeWithText("Kestrel Checking").assertExists()
        onNodeWithText("Still needed: Kestrel Reserve, not delivered by Kestrel Feeds (13:30): fetch again").assertExists()
        onNodeWithText("Fetch again").performClick()
        assertEquals(ServiceKey.dataProvider(fixture.slice.feedsId), remedy?.service)
        androidx.test.espresso.Espresso.pressBack()
        onNodeWithText("Fetch of 2026-10-15 13:30").assertDoesNotExist()
        onNodeWithText("2026-10-15 13:30 · Kestrel Feeds · started by you").performClick()
        onNodeWithText("Close").performClick()
        onNodeWithText("Fetch of 2026-10-15 13:30").assertDoesNotExist()
    }

    @Test
    @UseCase(id = "UC-008", scenario = "A5: Recent Fetch Outcomes", businessRules = ["BR-008"])
    @DisplayName("A5 (fetch-history.html#empty): without a Fetch the screen says why it is empty and its action leads to the Overview")
    fun recentFetchesEmpty() = compose.use {
        val fixture = ScreenFixture()
        val viewModel = slussen.app.ui.fetches.RecentFetchesViewModel(fixture.services)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.load() }
        var overview = false
        setContent { SlussenTheme { RecentFetches(viewModel, onFetchAll = { overview = true }) } }

        onNodeWithText("No Fetches yet").assertExists()
        onNodeWithText("an Operator Setting (60 now)", substring = true).assertExists()
        onNodeWithText("Fetch all Data Providers on the Overview").performClick()
        assertEquals(true, overview)
    }

    /** UC-008 A10, BR-011: the overview is shown from the first added Bank Account on; here one of the File Format. */
    private fun aBankAccountIsAdded(fixture: ScreenFixture) = kotlinx.coroutines.runBlocking {
        val slice = fixture.slice
        slice.enterCredentials()
        val read = slice.connect.readBudgets() as slussen.core.connection.BudgetsRead.Listed
        slice.connect.chooseBudgets(read.budgets, setOf("budget-care"))
        val health = slice.connectionStore.budgets().single { it.served }.budgetAccounts.single().id
        slice.connect.addFromTransactionFiles(
            slice.plugins.fileFormats.single().id, slussen.core.port.BankAccountType.Savings,
            slussen.core.port.BankChoice.Named("Harbor Health Trust"), null, health, "Harbor Health Savings", null, slussen.testing.ExampleData.USD,
        )
    }
}
