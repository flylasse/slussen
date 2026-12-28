package slussen.core.settings

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.comparison.ComparisonRules
import slussen.core.comparison.ComparisonWindows
import slussen.core.port.NumberSetting
import slussen.core.port.OperatorSettings
import slussen.core.port.SettingChange
import slussen.core.port.SettingFollowUp
import slussen.core.port.SettingValue
import slussen.core.port.TransactionStatus
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.EntryKind
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.ExampleData.amount
import slussen.testing.FakeBudgetApp
import slussen.testing.InMemoryOperatorSettingsStore
import java.time.LocalDate

/**
 * The Matching Date Window as an Operator Setting (UC-010 BR-012; S-B-113, proposed): its default and floor are the
 * value the Budget App's part declares, never a number of the core; a lower value is refused and nothing is stored; with
 * none set the declared value applies; raising it lengthens the read period of UC-003 BR-016, so it owes a read of the
 * Budget App before any Upload Plan, and lowering it gives the statuses again from stored data. Run with the test
 * Budget App's own declaration and with a test double that declares another value. Every name, amount and identifier is
 * invented (C-005).
 */
@DisplayName("UC-010: Adjust Settings, the Matching Date Window")
class UC010MatchingDateWindowTest {
    private val today: LocalDate = LocalDate.of(2026, 10, 15)

    /** A Budget App part that declares a Matching Date Window of 14 days, a value no Budget App states here (test double). */
    private val declaresFourteen = FakeBudgetApp.PROFILE.copy(matchingDateWindowDays = 14)

    /** The read of Household's period since no cursor, from the earliest reads asked after [before]. */
    private fun firstReadFrom(fixture: StoredStatusesFixture, before: Int = 0): LocalDate? =
        fixture.slice.budgetApp.reader.changeReads.drop(before).first { it.budgetReference == "budget-household" && it.since == null }.from

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-001", "BR-002", "BR-012"])
    @DisplayName("BR-012: a Budget App part that declares 14 days gets 14 as the default and the floor: shown as 14 of 14 to 366, 13 refused with that range and nothing stored, and with none set the first read reaches back the read period and 14 days")
    fun aPartDeclaringAnotherValueGetsThatDefaultAndFloor() = runTest {
        val fixture = StoredStatusesFixture(declaresFourteen)
        val settings = fixture.slice.generalSettings

        assertEquals(NumberSettingShown(NumberSetting.MatchingDateWindow, 14, 14, 14..366), settings.shown().number(NumberSetting.MatchingDateWindow))
        assertEquals(SettingOutcome.OutsideRange(14..366), settings.change(NumberSetting.MatchingDateWindow, 13))
        assertNull(fixture.slice.settings.settings.matchingDateWindowDays)
        assertTrue(fixture.slice.journalRecorder.entries.isEmpty())

        fixture.readOnce()

        assertEquals(today.minusDays(60 + 14), firstReadFrom(fixture))
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("BR-012: a value stored lower than the declared value, as a later build may meet it, is used as the declared value; one above it is used as it is")
    fun aStoredValueBelowTheDeclaredOneIsNeverUsed() {
        val lower = OperatorSettings.DEFAULT.copy(matchingDateWindowDays = 10)
        val higher = OperatorSettings.DEFAULT.copy(matchingDateWindowDays = 20)

        assertEquals(14, lower.matchingDateWindowOf(14))
        assertEquals(20, higher.matchingDateWindowOf(14))
        assertEquals(14, OperatorSettings.DEFAULT.matchingDateWindowOf(14))
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("BR-012, UC-003 BR-016: a damaged stored value above the range is held at the range's top, 366 days, in the window and in the read period")
    fun aStoredValueAboveTheRangeIsHeldAtItsTop() {
        val damaged = OperatorSettings.DEFAULT.copy(matchingDateWindowDays = 900)

        assertEquals(366, damaged.matchingDateWindowOf(14))
        assertEquals(60 + 366, ComparisonRules.readBackDays(damaged, 14))
        assertEquals(366, ComparisonWindows.of(damaged, 14, today, slussen.core.comparison.CashPositionMoves.NONE).matchingDateWindowDays)
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("BR-012, UC-003 BR-006, BR-016: a stored value below the declared one, as a later build may meet it, is used as the declared one by the Comparison: the first read reaches back the read period and the declared window, and a Typed Entry 5 days from a Bank Transaction, outside 3 days, is a Match For Typed Entry")
    fun theComparisonNeverUsesAStoredValueBelowTheDeclaredOne() = runTest {
        val fixture = StoredStatusesFixture()
        val declared = fixture.slice.plugins.budgetApp.profile.matchingDateWindowDays
        fixture.slice.settings.settings = OperatorSettings.DEFAULT.copy(matchingDateWindowDays = 3)
        fixture.householdAnswer = { ReadResult.Answered(ChangeSet(listOf(typedEntry(fixture.oct13.minusDays(5))), ChangeCursor("h-${it.since?.value}"))) }

        val (recent, _, _) = fixture.readOnce(TransactionStatus.MatchForTypedEntry)

        assertEquals(today.minusDays(60L + declared), firstReadFrom(fixture))
        assertEquals(TransactionStatus.MatchForTypedEntry, fixture.status(recent))
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("BR-012: a Bank Account's transactions show the Matching Date Window in effect, the Operator's raised value, among their boundaries and in a Typed Entry's reason")
    fun theBankAccountShowsTheWindowInEffect() = runTest {
        val fixture = StoredStatusesFixture()
        val slice = fixture.slice
        val raised = slice.plugins.budgetApp.profile.matchingDateWindowDays + 4
        slice.settings.settings = OperatorSettings.DEFAULT.copy(matchingDateWindowDays = raised)
        val typed = typedEntry(fixture.oct13.minusDays(12))
        fixture.householdAnswer = { ReadResult.Answered(ChangeSet(listOf(typed), ChangeCursor("h-${it.since?.value}"))) }
        val (recent, _, _) = fixture.readOnce(TransactionStatus.MatchForTypedEntry)
        val checking = slice.importStatusStore.bankTransactions.single { it.id == recent }.bankAccountId

        val view = slice.bankAccountTransactions.of(checking)

        assertEquals(raised, view.boundaries.matchingDateWindowDays)
        assertEquals(TransactionStatus.MatchForTypedEntry, fixture.status(recent))
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("BR-012, O-13: a change of the Matching Date Window reaches the store with the declared value as its floor")
    fun theChangeCarriesTheDeclaredFloor() = runTest {
        val fixture = StoredStatusesFixture(declaresFourteen)

        fixture.slice.generalSettings.change(NumberSetting.MatchingDateWindow, 20)

        assertEquals(listOf(14), fixture.slice.settings.changes.map { it.matchingDateWindowFloor })
    }

    /** A Typed Entry of 12.00 out of Checking on [date], read from Household. */
    private fun typedEntry(date: LocalDate) = BudgetAppTransactionRead(
        "ynab-typed", "ba-checking", date, amount(-12), "PLANTED-PAYEE", null, null, EntryKind.Typed, null,
        ReadState.Present, true, true,
    )

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("BR-012, O-13: the store refuses a Matching Date Window below the floor the change carries, or one with no floor at all, and keeps the value it had; other settings need no floor")
    fun theStoreHoldsTheFloor() = runTest {
        val store = InMemoryOperatorSettingsStore()

        val below = runCatching { store.store(SettingChange(SettingValue.Number(NumberSetting.MatchingDateWindow, 13), SettingFollowUp.None, matchingDateWindowFloor = 14)) }
        val noFloor = runCatching { store.store(SettingChange(SettingValue.Number(NumberSetting.MatchingDateWindow, 20), SettingFollowUp.None)) }
        store.store(SettingChange(SettingValue.Number(NumberSetting.MatchingDateWindow, 14), SettingFollowUp.None, matchingDateWindowFloor = 14))
        store.store(SettingChange(SettingValue.Number(NumberSetting.UploadWindow, 10), SettingFollowUp.None))

        assertTrue(below.exceptionOrNull() is IllegalStateException, "$below")
        assertTrue(noFloor.exceptionOrNull() is IllegalStateException, "$noFloor")
        assertEquals(OperatorSettings.DEFAULT.copy(matchingDateWindowDays = 14, uploadWindowDays = 10), store.current())
    }

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("BR-012, UC-003 BR-016: raising the Matching Date Window above the declared value owes a read of every Budget read before and gives no status from stored data; the read reaches back the read period and the new window; a Typed Entry 12 days from a Bank Transaction is then a Match For Typed Entry, and lowering the window to the declared value gives the statuses again: New")
    fun raisingOwesTheReadAndLoweringGivesTheStatusesAgain() = runTest {
        val fixture = StoredStatusesFixture()
        val slice = fixture.slice
        val declared = slice.plugins.budgetApp.profile.matchingDateWindowDays
        val raised = declared + 4
        // A Typed Entry of the same amount 12 days before the Bank Transaction TX-RECENT of 2026-10-13: outside the declared window, inside the raised one.
        val typed = BudgetAppTransactionRead(
            "ynab-typed", "ba-checking", fixture.oct13.minusDays(12), amount(-12), "PLANTED-PAYEE", null, null, EntryKind.Typed, null,
            ReadState.Present, true, true,
        )
        fixture.householdAnswer = { ReadResult.Answered(ChangeSet(listOf(typed), ChangeCursor("h-${it.since?.value}"))) }
        val (recent, _, _) = fixture.readOnce()
        assertEquals(TransactionStatus.New, fixture.status(recent))
        val before = fixture.statuses()
        val reads = slice.budgetApp.reader.changeReads.size

        val outcome = slice.generalSettings.change(NumberSetting.MatchingDateWindow, raised)

        assertEquals(SettingOutcome.Stored(raised, SettingEffect.PeriodReadOwed(listOf("Household", "Care Fund"))), outcome)
        assertTrue(slice.copyStore.periodReadOwed(fixture.budgetId("Household")))
        assertEquals(before, fixture.statuses())
        assertFalse(slice.copyStore.pending)
        assertEquals("Matching Date Window changed from $declared to $raised days", slice.journalRecorder.entries.last().details)

        fixture.compare()

        assertEquals(today.minusDays(60L + raised), firstReadFrom(fixture, reads))
        assertFalse(slice.copyStore.periodReadOwed(fixture.budgetId("Household")))
        assertEquals(TransactionStatus.MatchForTypedEntry, fixture.status(recent))

        val lowered = slice.generalSettings.change(NumberSetting.MatchingDateWindow, declared)

        assertEquals(SettingOutcome.Stored(declared, SettingEffect.StatusesGiven()), lowered)
        assertEquals(TransactionStatus.New, fixture.status(recent))
    }
}
