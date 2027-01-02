package slussen.app.ui.decisions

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
import slussen.app.ui.bankaccount.BankAccountTexts
import slussen.app.ui.bankaccount.BankAccountViewModel
import slussen.app.ui.budget.BudgetViewModel
import slussen.app.ui.transfers.TransfersViewModel
import slussen.core.port.ReviewChoice
import slussen.core.port.TransferDecision
import slussen.core.status.TransactionKey
import slussen.core.transfer.TransferChoice
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.EveryStatusScenario
import slussen.testing.ExampleData.amount
import java.time.LocalDate

@ExtendWith(MainDispatcherExtension::class)
@DisplayName("UC-005: Review Transfers, the Budget's list of what waits for a decision")
class UC005WaitingForYourDecisionViewModelTest {
    private val fixture = UiFixture()
    private val slice = fixture.slice
    private val scenario = EveryStatusScenario(slice)
    private val household get() = runBlocking { slice.connectionStore.budgets().single { it.name == "Household" }.id }

    private fun list() = DecisionsViewModel(fixture.services, household).also { it.load() }

    private fun DecisionsViewModel.line(name: String) = state.value.ui!!.lines.single { it.line.key.id == scenario.transaction(name) && !it.line.key.unreadable }

    @Test
    @UseCase(id = "UC-005", scenario = "Main Success Scenario", businessRules = ["BR-017"], requirements = ["NFR-025"])
    @DisplayName("BR-017: the list holds the doubtful Bank Transactions and the Transfer Legs of the Guessed Transfers of the Budget, as many as its entry on the Budget tab counts, newest first with their Bank Accounts; a Guessed Transfer opens its Transfer, any other its Review Decision")
    fun theListHoldsWhatTheEntryCounts() {
        runBlocking { scenario.compareEveryStatus() }

        val ui = list().state.value.ui!!

        assertEquals("Household · 8", ui.subtitle)
        assertEquals("Waiting for your decision · ${ui.lines.size}", BudgetViewModel(fixture.services, household).also { it.load() }.state.value!!.waiting!!.title)
        assertTrue(ui.lines.all { it.waits })
        assertNull(ui.nothingWaits)
        assertEquals(setOf("Kestrel Checking", "Pinecrest Rewards Card"), ui.lines.map { it.bankAccountName }.toSet())
        assertTrue(list().line("guessed-pay").line.opensTransfer)
        assertFalse(list().line("possible").line.opensTransfer)
    }

    @Test
    @UseCase(id = "UC-005", scenario = "Main Success Scenario", businessRules = ["BR-017"], requirements = ["NFR-024"])
    @DisplayName("Step 7 (UC-004 step 9): what is decided stays in its place with its new Transaction Status while the list is open, and is gone when the list is opened again")
    fun aDecidedLineStaysInPlace() {
        runBlocking { scenario.compareEveryStatus() }
        val screen = list()
        val before = screen.state.value.ui!!.lines.map { it.line.key }

        runBlocking {
            slice.transferDecisions.decide(scenario.transaction("guessed-pay"), TransferChoice.Confirm)
            slice.review.decide(scenario.transaction("possible"), ReviewChoice.Defer)
        }

        assertEquals(before, screen.state.value.ui!!.lines.map { it.line.key })
        assertEquals("Household · 5", screen.state.value.ui!!.subtitle)
        assertEquals("Transfer Leg", screen.line("guessed-pay").line.status)
        assertEquals("Deferred", screen.line("possible").line.status)
        assertFalse(screen.line("possible").waits)
        screen.load(returning = true)
        assertEquals(before, screen.state.value.ui!!.lines.map { it.line.key })
        screen.load()
        assertEquals(5, screen.state.value.ui!!.lines.size)
    }

    @Test
    @UseCase(id = "UC-005", scenario = "A4: Lonely Transfer", businessRules = ["BR-005", "BR-017"])
    @DisplayName("BR-005: a Lonely Transfer the Operator decided on has no date it is expected by; the list and its Bank Account's screen show it with its other side still to come, and can be read")
    fun aDecidedLonelyTransferIsShown() {
        runBlocking { scenario.compareEveryStatus() }
        val screen = list()
        val reserve = runBlocking { slice.connectionStore.budgets().flatMap { it.budgetAccounts }.single { it.name == "Reserve Savings" }.id }

        runBlocking { slice.transferDecisions.decide(scenario.transaction("guessed-alone"), TransferChoice.ChooseBudgetAccount(reserve, true)) }

        assertNull(screen.state.value.failure)
        assertEquals("Lonely Transfer from Reserve Savings; its other side joins it when it arrives", screen.line("guessed-alone").line.reason)
        val card = BankAccountViewModel(fixture.services, scenario.bankAccount("Pinecrest Rewards Card")).also { it.load() }
        assertNull(card.state.value.failure)
        assertTrue(card.state.value.ui!!.weeks.isNotEmpty())
    }

    @Test
    @UseCase(id = "UC-005", scenario = "Main Success Scenario", businessRules = ["BR-017"])
    @DisplayName("BR-017: with nothing that waits, the Budget tab has no entry and the list says so")
    fun nothingWaits() {
        runBlocking { scenario.serve() }

        assertEquals(DecisionsViewModel.NOTHING_WAITS, list().state.value.ui!!.nothingWaits)
        assertNull(BudgetViewModel(fixture.services, household).also { it.load() }.state.value!!.waiting)
    }

    @Test
    @UseCase(id = "UC-005", scenario = "A9: Transfer With a Doubtful Transfer Leg", businessRules = ["BR-013", "BR-017"])
    @DisplayName("A9 steps 1-2: the Transfer Leg that waits offers its Review Decision and, beside it, Split, which one tap stores and closes")
    fun aDoubtfulTransferLegCanBeSplitInPlace() {
        runBlocking {
            scenario.compareEveryStatus()
            scenario.store("doubtful-out", scenario.bankAccount("Kestrel Checking"), LocalDate.of(2026, 10, 12), amount(-60), "INTERNET TRANSFER TO RESERVE", reference = null)
            scenario.store("doubtful-in", scenario.bankAccount("Kestrel Reserve"), LocalDate.of(2026, 10, 12), amount(60), "INTERNET TRANSFER FROM CHECKING")
            slice.comparison.readAgain()
        }
        val screen = BankAccountViewModel(fixture.services, scenario.bankAccount("Kestrel Checking"))
        screen.load(TransactionKey(unreadable = false, id = scenario.transaction("doubtful-out")))
        val review = screen.state.value.ui!!.sheet!!.review!!
        assertEquals(listOf("Import Anyway", "Defer"), review.choices.map { it.title })
        assertEquals("Split", review.split!!.title)

        screen.splitTransfer()

        assertNull(screen.state.value.ui!!.sheet)
        assertEquals("Transfer Decision stored: Split", screen.state.value.answer)
        val transfer = slice.importStatusStore.bankTransactions.single { it.id == scenario.transaction("doubtful-out") }.transferId
        assertEquals(TransferDecision.Split, slice.copyStore.transfers.single { it.id == transfer }.decision)
    }

    @Test
    @UseCase(id = "UC-005", scenario = "Main Success Scenario", businessRules = ["BR-017"], requirements = ["NFR-023"])
    @DisplayName("BR-017, NFR-023: a Transfer, or a Bank Transaction, that is no longer stored when its overlay opens is answered, and no overlay stays open without content")
    fun whatIsNoLongerThereIsAnswered() {
        runBlocking { scenario.compareEveryStatus() }

        val transfers = TransfersViewModel(fixture.services, household).also { it.load(selectLeg = 424242) }
        val review = BankAccountViewModel(fixture.services, scenario.bankAccount("Kestrel Checking")).also { it.load(TransactionKey(unreadable = false, id = 424242)) }

        assertNull(transfers.state.value.ui!!.sheet)
        assertTrue(transfers.state.value.ui!!.notListed != null)
        assertNull(review.state.value.ui!!.sheet)
        assertEquals(BankAccountTexts.NO_LONGER_LISTED, review.state.value.answer)
    }
}
