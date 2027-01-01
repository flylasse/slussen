package slussen.core.upload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.CoordinatorMode
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.JournalEventKind
import slussen.core.port.NewConsentRequest
import slussen.core.port.SentRecordOutcome
import slussen.core.port.StartedBy
import slussen.core.port.TransactionStatus
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.FakeBudgetApp
import java.time.Duration

/**
 * UC-006 steps 1 to 3 on the slice (ADR-007 §3, S-B-61; the C4 review's owed checks): each condition that refuses a
 * preparation before the Budget App is read, the read of the plan's one Budget and its Comparison, A15 when that read
 * fails, A1, the Decision Journal's entry, and eligibility fixed on the date of the preparation (BR-018).
 */
class UC006PreparationConditionsTest : UploadsFixture() {

    private suspend fun prepare() = slice.uploads.prepare(UploadScope.WholeBudget(household()))

    private fun nothingRead() = assertTrue(slice.budgetApp.reader.changeReads.isEmpty(), "the Budget App is not read")

    private fun noPlan() {
        assertTrue(slice.uploadStore.plans.none { it.state == UploadPlanState.AwaitingConfirmation })
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002", "BR-005"])
    @DisplayName("Step 2: the plan's one Budget is read and compared first, the plan prepared from that Comparison, recorded in the Decision Journal, and other work paused")
    fun readsTheOneBudgetThenPrepares() = runTest {
        val grocer = oneNew()

        val prepared = prepared()

        assertEquals(1, readsOf("budget-household").size)
        assertTrue(readsOf("budget-summer").isEmpty() && readsOf("budget-care").isEmpty())
        assertEquals(TransactionStatus.New, status(grocer))
        assertEquals(grocer.id, prepared.items.single().storedBankTransaction)
        assertEquals(UploadWriteKind.Create, prepared.items.single().kind)
        assertEquals(CoordinatorMode.PlanOpen, slice.coordinatorStore.mode)
        val header = slice.uploadStore.headerOf(prepared.plan.id)!!
        assertEquals(slice.copyStore.cursors[household()], header.changeCursor)
        assertEquals(slice.stateVersion.value, header.stateVersion)
        assertEquals(now.plus(Duration.ofMinutes(10)), prepared.plan.expiresAt)
        val entry = slice.journalRecorder.entries.last { it.eventKind == JournalEventKind.UploadPlan }
        assertTrue(entry.details.startsWith("Upload Plan prepared for the Budget Household: 1 to create"), entry.details)
        assertTrue("PLANTED-PAYEE" !in entry.details)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("BR-001: origin Schedule never prepares an Upload Plan: refused by its type, nothing read")
    fun scheduleIsRefused() = runTest {
        oneNew()

        assertEquals(Preparation.Refused(PreparationRefusal.NotByTheOperator), slice.uploads.prepare(UploadScope.WholeBudget(household()), StartedBy.Schedule))

        nothingRead()
        noPlan()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A13: First Upload Matching Open", businessRules = ["BR-017"])
    @DisplayName("A13: while a First Upload Matching is open, or whether one is cannot be read, no plan is prepared and the Budget App is not read")
    fun firstUploadMatchingOpen() = runTest {
        oneNew()
        slice.firstUploadMatchingStore.open(FirstUploadMatchingCause.RestoredBackup, now.minus(Duration.ofHours(1)))

        assertEquals(Preparation.Refused(PreparationRefusal.FirstUploadMatchingOpen), prepare())

        slice.firstUploadMatchingStore.checks.clear()
        slice.firstUploadMatchingStore.failsToRead = true
        assertEquals(Preparation.Refused(PreparationRefusal.FirstUploadMatchingOpen), prepare())
        nothingRead()
        noPlan()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("ADR-007 §3: while a Consent Request is unanswered and within its lifetime no plan is prepared; once its lifetime ended one is")
    fun consentRequestUnanswered() = runTest {
        oneNew()
        slice.consentStore.startRequest(NewConsentRequest("bank-example", slice.openBankingId, now, now.plus(Duration.ofMinutes(5)), "digest-example", null))

        assertEquals(Preparation.Refused(PreparationRefusal.ConsentRequestUnanswered), prepare())
        nothingRead()

        slice.clock.advance(Duration.ofMinutes(6))
        assertTrue(prepare() is Preparation.Prepared)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("ADR-007 §3a (B-04): a Comparison interrupted between O-4 and O-5 refuses the preparation until O-5 is committed")
    fun comparisonPending() = runTest {
        oneNew()
        slice.copyStore.pending = true
        slice.copyStore.failsToConclude = true

        assertEquals(Preparation.Refused(PreparationRefusal.ComparisonPending), prepare())
        nothingRead()
        noPlan()

        slice.copyStore.failsToConclude = false
        assertTrue(prepare() is Preparation.Prepared)
        assertEquals(false, slice.copyStore.pending)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A14: Read of the Read Period Owed", businessRules = ["BR-005"])
    @DisplayName("A14: while the Budget owes a read of its read period, no plan is prepared and the Budget App is not read for one")
    fun periodReadOwed() = runTest {
        oneNew()
        slice.copyStore.cursors[household()] = slussen.pluginapi.budgetapp.ChangeCursor("c-planted")
        slice.copyStore.owePeriodRead(household())

        assertEquals(Preparation.Refused(PreparationRefusal.PeriodReadOwed), prepare())
        nothingRead()
        noPlan()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A15: Budget App Cannot Be Read Before the Plan")
    @DisplayName("A15: the read fails, or the credentials are refused: no plan, nothing written, the previous statuses kept")
    fun readFails() = runTest {
        val grocer = oneNew()
        failing += "budget-household"

        assertEquals(Preparation.Refused(PreparationRefusal.BudgetAppNotRead(FailureKind.ServiceUnavailable)), prepare())
        noPlan()
        assertNull(status(grocer))

        failing.clear()
        refusesCredentials = true
        assertEquals(Preparation.Refused(PreparationRefusal.CredentialsRefused), prepare())
        noPlan()
        assertNull(status(grocer))
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A15: Budget App Cannot Be Read Before the Plan")
    @DisplayName("NFR-023: stored data that cannot be read refuses the preparation with its reason; nothing is prepared")
    fun storedDataUnreadable() = runTest {
        oneNew()
        slice.settings.failsToRead = true

        assertEquals(Preparation.Refused(PreparationRefusal.StoredDataUnreadable), prepare())
        noPlan()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A1: Nothing to Upload")
    @DisplayName("A1: nothing eligible: no plan is prepared and the pause does not start")
    fun nothingToUpload() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        stored(checking, null, -1_000)

        assertEquals(Preparation.NothingToUpload, prepare())
        noPlan()
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-018"])
    @DisplayName("BR-018: eligibility is fixed on the date of the preparation: a change of date leaves the items as they are, while the expiry still applies")
    fun eligibilityFixedAtPreparation() = runTest {
        ready()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val edge = stored(checking, "edge-1", -9_900, date = java.time.LocalDate.of(2026, 10, 8))
        val prepared = prepared()

        slice.clock.advance(Duration.ofDays(1))

        assertEquals(listOf(edge.id), slice.uploadStore.itemsOf(prepared.plan.id).map { it.storedBankTransaction })
        assertEquals(PlanEnd.Ended(UploadPlanState.Expired), slice.uploads.expireIfDue(prepared.plan.id))
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-002"])
    @DisplayName("BR-002: a plan of one Bank Account reads its Budget and holds only that Bank Account's transactions")
    fun planOfOneBankAccount() = runTest {
        oneNew()
        val savings = bankAccount("Kestrel Savings", "Reserve Savings")
        val own = stored(savings, "save-1", -3_000)

        val prepared = prepared(UploadScope.OneBankAccount(savings))

        assertEquals(listOf(own.id), prepared.items.map { it.storedBankTransaction })
        assertEquals(savings, prepared.plan.bankAccountId)
        assertEquals(1, readsOf("budget-household").size)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("ADR-007 §9: a plan with a retry and a new send together, prepared after the read")
    fun retryAndNewSendTogether() = runTest {
        val grocer = oneNew()
        val checking = grocer.bankAccountId
        val unsettled = stored(checking, "old-1", -12_000, date = java.time.LocalDate.of(2026, 8, 1))
        val record = sent(unsettled, budgetAccountId("Checking"), SentRecordOutcome.Unknown)

        val prepared = prepared()

        assertEquals(TransactionStatus.OutcomeUnknown, status(unsettled))
        assertEquals(setOf(grocer.id, unsettled.id), prepared.items.map { it.storedBankTransaction }.toSet())
        assertEquals(record.id, prepared.items.single { it.storedBankTransaction == unsettled.id }.reusedSentRecordId)
        assertEquals(2, prepared.plan.newCount)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("A Budget Slussen does not serve is not prepared")
    fun budgetNotServed() = runTest {
        oneNew()
        slice.connectionStore.budgetList.replaceAll { if (it.name == "Household") it.copy(served = false) else it }

        assertEquals(Preparation.Refused(PreparationRefusal.BudgetNotServed), prepare())
        nothingRead()
    }
}

/** ADR-001 §4.2.4, ADR-008 §6: a Budget App part whose declarations fail the composition checks has every Upload refused. */
class UC006CompositionCheckTest : UploadsFixture(FakeBudgetApp.PROFILE.copy(importIdentifierMaxLength = 30)) {
    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("ADR-008 §6: a Budget App that accepts fewer characters than the Import Identifier has every Upload refused, before anything is read")
    fun unfitPartRefusesEveryUpload() = runTest {
        oneNew()

        assertEquals(
            Preparation.Refused(PreparationRefusal.BudgetAppPartUnfit(listOf(CompositionProblem.ImportIdentifierTooShort))),
            slice.uploads.prepare(UploadScope.WholeBudget(household())),
        )
        assertTrue(slice.budgetApp.reader.changeReads.isEmpty())
        assertEquals(
            listOf(CompositionProblem.PayeeLength, CompositionProblem.MemoLength, CompositionProblem.MatchingDateWindow),
            BudgetAppCompositionCheck.problems(FakeBudgetApp.PROFILE.copy(payeeMaxLength = 0, memoMaxLength = 0, matchingDateWindowDays = -1)),
        )
        assertTrue(BudgetAppCompositionCheck.problems(FakeBudgetApp.PROFILE).isEmpty())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-001"])
    @DisplayName("UC-010 BR-012 (S-B-113, proposed), ADR-001 §4.2.4: the Matching Date Window a Budget App's part declares is the setting's default and floor, so the composition check accepts any whole number of days from 1 to the top of the setting's range, 366, and refuses 0, a negative number and anything above 366")
    fun theDeclaredMatchingDateWindowIsChecked() {
        fun problems(days: Int) = BudgetAppCompositionCheck.problems(FakeBudgetApp.PROFILE.copy(matchingDateWindowDays = days))

        listOf(1, 14, 366).forEach { assertTrue(problems(it).isEmpty(), "$it days") }
        listOf(-1, 0, 367).forEach { assertEquals(listOf(CompositionProblem.MatchingDateWindow), problems(it), "$it days") }
    }
}
