package slussen.core.upload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.ReviewChoice
import slussen.core.port.StoredBankTransaction
import slussen.core.port.StoredReviewDecision
import slussen.core.port.TransactionStatus
import slussen.core.status.NotYetUploaded
import slussen.core.status.SentBeforeTheMove
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.FakeBudgetApp

/**
 * UC-008 BR-003 with UC-003 BR-014, BR-017 and UC-001 BR-014: a Bank Transaction that is Outcome Unknown is counted in
 * the Budget of its Sent Record's Budget Account, as eligible when the Upload Plan would send it again and as waiting for
 * a decision when it waits for the Operator's Review Decision; the New Transaction Notification counts it alike. The
 * Outcome Unknown is made as the force-stop of §7 D3 made it: the process ended after the plan's confirmation, and the
 * start gave the statuses again at once (S-B-121).
 */
abstract class OutcomeUnknownCountsFixture(refuses: Boolean) :
    UploadWritingFixture(FakeBudgetApp.PROFILE.copy(refusesReusedImportIdentifier = refuses)) {

    /** Corner Grocer's transaction, sent by a confirmed plan whose Upload the process's end cut short, now Outcome Unknown. */
    protected suspend fun unknownSend(): StoredBankTransaction {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        slice.uploadStore.interrupt = { reached -> if (reached == "confirmPlan:after") throw ProcessEnded(reached) }
        assertThrows(ProcessEnded::class.java) { kotlinx.coroutines.runBlocking { confirm(plan.id) } }
        requireNotNull(restarted())
        assertEquals(TransactionStatus.OutcomeUnknown, slice.importStatusStore.bankTransactions.single { it.id == grocer.id }.status)
        return grocer
    }

    protected suspend fun budgetCounts(name: String): NotYetUploaded =
        slice.status.overview().budgets.single { it.name == name }.notYetUploaded

    protected suspend fun lineCounts(budget: String, bankAccountId: Long): NotYetUploaded? =
        slice.status.workspace(budget(budget).id).bankAccounts.firstOrNull { it.bankAccountId == bankAccountId }?.notYetUploaded

    protected suspend fun beforeTheMove(budget: String): List<SentBeforeTheMove> = slice.status.workspace(budget(budget).id).sentBeforeTheMove

    protected suspend fun assertTotalIsTheSumOfItsLines(budget: String) {
        val workspace = slice.status.workspace(budget(budget).id)
        val lines = workspace.bankAccounts.map { it.notYetUploaded } + workspace.sentBeforeTheMove.map { it.notYetUploaded }
        assertEquals(workspace.summary.notYetUploaded, NotYetUploaded(lines.sumOf { it.eligible }, lines.sumOf { it.waitingForDecision }), budget)
    }
}

class UC008OutcomeUnknownCountsTest : OutcomeUnknownCountsFixture(refuses = true) {

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-003"])
    @DisplayName("UC-008 BR-003, UC-003 BR-014, BR-017: with a Budget App that refuses a reused Import Identifier, an Outcome Unknown send is counted eligible in its Budget, on its Bank Account's line and in the New Transaction Notification, before any read")
    fun retriedOnItsOwnCountsEligible() = runTest {
        val grocer = unknownSend()

        assertEquals(NotYetUploaded(1, 0), budgetCounts("Household"))
        assertEquals(NotYetUploaded(1, 0), lineCounts("Household", grocer.bankAccountId))
        assertEquals(1, slice.status.newTransactionNumber())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-003"])
    @DisplayName("UC-004 A13: an Outcome Unknown send that cannot be retried (its Bank Account a Retired Account) is counted neither eligible nor waiting, and the notification leaves it out")
    fun cannotBeRetriedIsNotCounted() = runTest {
        val grocer = unknownSend()
        slice.connectionStore.bankAccountList.replaceAll { if (it.id == grocer.bankAccountId) it.copy(retired = true) else it }

        assertEquals(NotYetUploaded(0, 0), budgetCounts("Household"))
        assertEquals(0, slice.status.newTransactionNumber())
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-003"])
    @DisplayName("UC-008 BR-003, G-54: after its Bank Account is mapped into another Budget, an Outcome Unknown send stays counted only in its Sent Record's Budget, on a line of its own there that names the Bank Account and the Budget it is now mapped into, so that the total equals the sum of the lines (S-B-126)")
    fun countedInItsSentRecordsBudget() = runTest {
        val grocer = unknownSend()
        val elsewhere = budgetAccountId("Health Savings")
        slice.connectionStore.bankAccountList.replaceAll { if (it.id == grocer.bankAccountId) it.copy(mapping = it.mapping?.copy(budgetAccountId = elsewhere)) else it }

        assertEquals(NotYetUploaded(1, 0), budgetCounts("Household"))
        assertEquals(null, lineCounts("Household", grocer.bankAccountId))
        assertEquals(NotYetUploaded(0, 0), budgetCounts("Care Fund"))
        assertEquals(NotYetUploaded(0, 0), lineCounts("Care Fund", grocer.bankAccountId))
        assertEquals(1, slice.status.newTransactionNumber())
        assertEquals(listOf(SentBeforeTheMove(grocer.bankAccountId, "Kestrel Checking", "Care Fund", NotYetUploaded(1, 0))), beforeTheMove("Household"))
        assertEquals(emptyList<SentBeforeTheMove>(), beforeTheMove("Care Fund"))
        listOf("Household", "Care Fund").forEach { assertTotalIsTheSumOfItsLines(it) }
    }

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-003"])
    @DisplayName("UC-008 BR-003 (S-B-126): the line of its own names a Budget that is not served, and none when the Bank Account is mapped into none; while the Bank Account is still mapped into the Budget there is no such line")
    fun theLineNamesWhereTheBankAccountIsNow() = runTest {
        val grocer = unknownSend()
        assertEquals(emptyList<SentBeforeTheMove>(), beforeTheMove("Household"))
        val elsewhere = budgetAccountId("Health Savings")
        slice.connectionStore.bankAccountList.replaceAll { if (it.id == grocer.bankAccountId) it.copy(mapping = it.mapping?.copy(budgetAccountId = elsewhere)) else it }
        slice.connectionStore.budgetList.replaceAll { if (it.name == "Care Fund") it.copy(served = false) else it }
        assertEquals("Care Fund", beforeTheMove("Household").single().mappedInto)
        assertTotalIsTheSumOfItsLines("Household")

        slice.connectionStore.bankAccountList.replaceAll { if (it.id == grocer.bankAccountId) it.copy(mapping = null) else it }

        assertEquals(listOf(SentBeforeTheMove(grocer.bankAccountId, "Kestrel Checking", null, NotYetUploaded(1, 0))), beforeTheMove("Household"))
        assertTotalIsTheSumOfItsLines("Household")
    }
}

class UC008OutcomeUnknownCountsWithoutRefusalTest : OutcomeUnknownCountsFixture(refuses = false) {

    @Test
    @UseCase(id = "UC-008", scenario = "Main Success Scenario", businessRules = ["BR-003"])
    @DisplayName("UC-001 BR-014, UC-004 BR-008: with a Budget App that does not refuse a reused Import Identifier, an Outcome Unknown send waits for a decision; an Import Anyway decided after the send makes it eligible, one decided before it does not, and Defer holds it back from both counts")
    fun waitsForTheOperatorsDecision() = runTest {
        val grocer = unknownSend()
        assertEquals(NotYetUploaded(0, 1), budgetCounts("Household"))
        assertEquals(NotYetUploaded(0, 1), lineCounts("Household", grocer.bankAccountId))
        assertEquals(1, slice.status.newTransactionNumber())

        val sentAt = requireNotNull(record(grocer.id)?.sentAt)
        fun decided(choice: ReviewChoice, at: java.time.Instant) {
            slice.copyStore.reviewDecisions.removeAll { it.storedBankTransaction == grocer.id }
            slice.copyStore.reviewDecisions += StoredReviewDecision(grocer.id, choice, null, at)
        }

        decided(ReviewChoice.ImportAnyway, sentAt.plusSeconds(60))
        assertEquals(NotYetUploaded(1, 0), budgetCounts("Household"))
        assertEquals(1, slice.status.newTransactionNumber())

        decided(ReviewChoice.ImportAnyway, sentAt.minusSeconds(60))
        assertEquals(NotYetUploaded(0, 1), budgetCounts("Household"))

        decided(ReviewChoice.Defer, sentAt.plusSeconds(60))
        assertEquals(NotYetUploaded(0, 0), budgetCounts("Household"))
        assertEquals(0, slice.status.newTransactionNumber())
        assertTrue(slice.copyStore.reviewDecisions.any { it.choice == ReviewChoice.Defer })
    }
}
