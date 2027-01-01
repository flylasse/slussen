package slussen.core.upload

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import slussen.core.port.BankAccountType
import slussen.core.port.CoordinatorMode
import slussen.core.port.ReviewChoice
import slussen.core.port.SentRecordOutcome
import slussen.core.port.ServiceKey
import slussen.core.port.StoredReviewDecision
import slussen.core.port.UploadPlanState
import slussen.core.port.UploadWriteKind
import slussen.pluginapi.budgetapp.ItemOutcome
import slussen.pluginapi.testfixtures.UseCase
import slussen.testing.FakeBudgetApp
import slussen.testing.ScriptedBudgetAppWriter.CallRefusal
import slussen.testing.ScriptedBudgetAppWriter.Script
import java.time.Duration

/**
 * Steps 7 to 9 and 13 of UC-006 with A8 and A9 (ADR-007 §6 step 7, O-8): each outcome of the Budget App for each kind of
 * transaction-send item, stored at once; a retry of a send whose outcome is not known, a retry of a Rejected send after a
 * move of its Account Mapping, a retry with a new send, failures kept within one Budget Account, a refusal stopping the
 * Upload, and the outcome read back from what is stored. Invented data only (C-005).
 */
class UC006WritingOutcomesTest : UploadWritingFixture() {

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Created", "AlreadyPresent", "Rejected", "NotReceived", "WrittenAnswerLost", "NotSent"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006", "BR-007"])
    @DisplayName("Steps 8, 9, A8, A9, S-B-85: each answer to a new send is stored at once, and none is written twice")
    fun eachOutcomeOfANewSend(answer: String) = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        writer.script = { item ->
            when (answer) {
                "Created" -> Script.Answers(ItemOutcome.Created("ref-${item.importIdentifier}"))
                "AlreadyPresent" -> Script.Answers(ItemOutcome.AlreadyPresent("ref-earlier"))
                "Rejected" -> Script.Answers(ItemOutcome.Rejected("PLANTED-REASON"))
                "NotReceived" -> Script.NotReceived
                "WrittenAnswerLost" -> Script.WrittenAnswerLost
                else -> Script.Answers(ItemOutcome.NotSent("PLANTED-NOT-SENT"))
            }
        }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        val result = written.items.single().result
        val record = record(grocer.id)
        when (answer) {
            "Created" -> {
                assertEquals(ItemResult.Written, result)
                assertEquals(SentRecordOutcome.Written, record?.outcome)
                assertEquals("ref-${grocer.importIdentifier}", record?.budgetAppReference)
            }
            "AlreadyPresent" -> {
                assertEquals(ItemResult.AlreadyPresent, result)
                assertEquals(SentRecordOutcome.AlreadyPresent, record?.outcome)
                assertEquals("ref-earlier", record?.budgetAppReference)
            }
            "Rejected" -> {
                assertEquals(ItemResult.Rejected("PLANTED-REASON", null), result)
                assertEquals("PLANTED-REASON", (result as ItemResult.Rejected).reason)
                assertEquals(SentRecordOutcome.Rejected, record?.outcome)
            }
            "NotReceived" -> {
                assertEquals(ItemResult.Unknown(), result)
                assertEquals(SentRecordOutcome.Unknown, record?.outcome)
            }
            "WrittenAnswerLost" -> {
                assertEquals(ItemResult.Unknown(), result)
                assertEquals(1, copiesHeld("ba-checking", grocer.importIdentifier))
                // UC-006 BR-013 with UC-003 BR-017: the Comparison after finds it in its Budget Account and settles it Written.
                assertEquals(SentRecordOutcome.Written, record?.outcome)
            }
            else -> {
                assertEquals(ItemResult.NotSent("PLANTED-NOT-SENT"), result)
                // S-B-85: a new send's Sent Record is deleted, so that it is eligible again as a first send.
                assertNull(record)
                assertEquals(listOf(ReadBackOutcome.NotSent), uploads.outcome(household())?.items?.map { it.second })
            }
        }
        assertTrue(written.items.single().stored)
        assertTrue(noneWrittenTwice())
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertTrue(slice.journalRecorder.entries.none { it.details.contains("PLANTED-REASON") || it.details.contains("PLANTED-PAYEE") })
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Created", "Rejected", "NotSent"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007", "BR-020"])
    @DisplayName("BR-007, BR-020, S-B-85: a retry of an unknown send is Written once created, stays Unknown with the reason when refused, and is restored when not sent")
    fun eachOutcomeOfARetry(answer: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val unsettled = stored(checking, "old-1", -12_000)
        val earlier = sent(unsettled, budgetAccountId("Checking"), SentRecordOutcome.Unknown)
        val plan = preparedNow()
        assertEquals(earlier.id, plan.items.single().reusedSentRecordId)
        writer.script = { item ->
            when (answer) {
                "Created" -> Script.Answers(ItemOutcome.Created("ref-${item.importIdentifier}"))
                "Rejected" -> Script.Answers(ItemOutcome.Rejected("PLANTED-REASON"))
                else -> Script.Answers(ItemOutcome.NotSent("PLANTED-NOT-SENT"))
            }
        }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.plan.id))

        val record = requireNotNull(record(unsettled.id))
        assertEquals(earlier.id, record.id)
        assertEquals(budgetAccountId("Checking"), record.budgetAccountId)
        when (answer) {
            "Created" -> assertEquals(SentRecordOutcome.Written, record.outcome)
            "Rejected" -> {
                // UC-006 BR-020: its earlier request may have been stored, so the refusal leaves it unknown, with the reason shown.
                assertEquals(ItemResult.Unknown("PLANTED-REASON"), written.items.single().result)
                assertEquals(SentRecordOutcome.Unknown, record.outcome)
            }
            else -> {
                assertEquals(SentRecordOutcome.Unknown, record.outcome)
                // S-B-129: the time of the earlier send comes back too, and the read back says that nothing was sent now.
                assertEquals(earlier.sentAt, record.sentAt)
                assertEquals(listOf(ReadBackOutcome.NotSentStillUnknown), uploads.outcome(household())?.items?.map { it.second })
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Created", "NotSent"])
    @UseCase(id = "UC-006", scenario = "A9: Budget App Rejects Transactions", businessRules = ["BR-020"])
    @DisplayName("BR-020, O-P2-34: a Rejected send after a move of its Account Mapping is sent to the new Budget Account, first_sent_at set there; NotSent restores Rejected with the item's Budget Account")
    fun rejectedRetryFollowsTheMovedMapping(answer: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val refused = stored(checking, "refused-1", -3_000)
        val earlier = sent(refused, budgetAccountId("Checking"), SentRecordOutcome.Rejected)
        val rewards = budgetAccountId("Rewards Card")
        slice.connectionStore.bankAccountList.replaceAll { account ->
            if (account.id == checking) account.copy(mapping = account.mapping?.copy(budgetAccountId = rewards, firstSentAt = null)) else account
        }
        val plan = preparedNow()
        assertEquals(rewards, plan.items.single().budgetAccountId)
        if (answer == "NotSent") writer.script = { Script.Answers(ItemOutcome.NotSent("PLANTED-NOT-SENT")) }

        confirm(plan.plan.id)

        val record = requireNotNull(record(refused.id))
        assertEquals(earlier.id, record.id)
        assertEquals(rewards, record.budgetAccountId)
        val firstSentAt = slice.connectionStore.bankAccountList.single { it.id == checking }.mapping?.firstSentAt
        if (answer == "Created") {
            assertNotNull(firstSentAt)
            assertEquals(SentRecordOutcome.Written, record.outcome)
            assertEquals("ba-rewards", writer.written.single().budgetAccountReference)
        } else {
            assertEquals(SentRecordOutcome.Rejected, record.outcome)
            assertTrue(writer.written.isEmpty())
            // S-B-129: nothing was sent through the new Account Mapping, and the read back says so.
            assertNull(firstSentAt)
            assertEquals(earlier.sentAt, record.sentAt)
            assertEquals(listOf(ReadBackOutcome.NotSent), uploads.outcome(household())?.items?.map { it.second })
        }
    }

    @ParameterizedTest(name = "the other transaction {0}")
    @ValueSource(strings = ["Created", "Rejected", "NotReceived", "NotSent"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006", "BR-007"])
    @DisplayName("S-B-129: first_sent_at set by a plan stays while anything of it was in a request through that Account Mapping, and is empty again when nothing was; an earlier time is never touched")
    fun firstSentAtComesBackOnlyWhenNothingWasSent(other: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val notSent = stored(checking, "a-1", -1_000)
        stored(checking, "b-1", -2_000)
        val plan = preparedNow()
        writer.script = { item ->
            when {
                item.importIdentifier == notSent.importIdentifier || other == "NotSent" -> Script.Answers(ItemOutcome.NotSent("PLANTED-NOT-SENT"))
                other == "Created" -> Script.Answers(ItemOutcome.Created("ref-${item.importIdentifier}"))
                other == "Rejected" -> Script.Answers(ItemOutcome.Rejected("PLANTED-REASON"))
                else -> Script.NotReceived
            }
        }

        confirm(plan.plan.id)

        fun firstSentAt() = slice.connectionStore.bankAccountList.single { it.id == checking }.mapping?.firstSentAt
        val first = firstSentAt()
        assertEquals(other == "NotSent", first == null)
        slice.clock.advance(Duration.ofMinutes(30))
        writer.script = { Script.Answers(ItemOutcome.NotSent("PLANTED-NOT-SENT")) }
        confirm(preparedNow().plan.id)
        assertEquals(first, firstSentAt())
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Created", "NotReceived", "NotSent"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007", "BR-019"])
    @DisplayName("S-B-129, BR-019: a retry is read back by whether it was in a request, also when the device's clock was set between the earlier send, the plan and its confirmation")
    fun aMovedClockDoesNotChangeTheReadBack(answer: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val unsettled = stored(checking, "old-1", -12_000)
        val earlier = sent(unsettled, budgetAccountId("Checking"), SentRecordOutcome.Unknown)
        // The earlier send was stamped by a clock an hour ahead of the plan's; the confirmation's clock is five minutes behind it.
        val ahead = slice.clock.instant().plus(Duration.ofHours(1))
        slice.copyStore.sentRecords.replaceAll { if (it.id == earlier.id) it.copy(sentAt = ahead) else it }
        val plan = preparedNow()
        slice.clock.advance(Duration.ofMinutes(-5))
        val confirmedAt = slice.clock.instant()
        writer.script = { item ->
            when (answer) {
                "Created" -> Script.Answers(ItemOutcome.Created("ref-${item.importIdentifier}"))
                "NotReceived" -> Script.NotReceived
                else -> Script.Answers(ItemOutcome.NotSent("PLANTED-NOT-SENT"))
            }
        }

        confirm(plan.plan.id)

        val outcome = requireNotNull(uploads.outcome(household()))
        val expected = when (answer) {
            "Created" -> ReadBackOutcome.Written
            "NotReceived" -> ReadBackOutcome.Unknown
            else -> ReadBackOutcome.NotSentStillUnknown
        }
        assertEquals(listOf(expected), outcome.items.map { it.second })
        assertEquals(confirmedAt.takeIf { answer != "NotSent" }, outcome.confirmedAt)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007", "BR-019"])
    @DisplayName("S-B-129, BR-019: a retry that was not sent and whose earlier send the Budget App turns out to hold is read back as not sent and found since, never as still unknown")
    fun aRetryNotSentAndFoundSinceIsReadBackSo() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val unsettled = stored(checking, "old-1", -12_000)
        sent(unsettled, budgetAccountId("Checking"), SentRecordOutcome.Unknown)
        val plan = preparedNow()
        writer.script = {
            heldInBudgetApp("ba-checking", unsettled.importIdentifier, -12_000)
            Script.Answers(ItemOutcome.NotSent("PLANTED-NOT-SENT"))
        }

        confirm(plan.plan.id)

        assertEquals(SentRecordOutcome.Written, record(unsettled.id)?.outcome)
        assertEquals(listOf(ReadBackOutcome.NotSentFoundSince), uploads.outcome(household())?.items?.map { it.second })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006", "BR-007"])
    @DisplayName("ADR-007 §9: a plan with a retry and a new send together writes each once, in one call for their Budget Account")
    fun retryWithANewSend() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val unsettled = stored(checking, "old-1", -12_000)
        sent(unsettled, budgetAccountId("Checking"), SentRecordOutcome.Unknown)
        val fresh = stored(checking, "new-1", -5_000)
        val plan = preparedNow()
        assertEquals(2, plan.items.size)

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.plan.id))

        assertEquals(listOf(ItemResult.Written, ItemResult.Written), written.items.map { it.result })
        assertEquals(SentRecordOutcome.Written, outcomeOf(unsettled.id))
        assertEquals(SentRecordOutcome.Written, outcomeOf(fresh.id))
        assertEquals(1, writer.createCalls.size)
        assertTrue(noneWrittenTwice())
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-012"])
    @DisplayName("BR-012: each Budget Account is written in its own call, and a lost answer in one leaves the other written")
    fun failuresStayWithinOneBudgetAccount() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val card = bankAccount("Kestrel Card", "Rewards Card", BankAccountType.CreditCard)
        val lost = stored(checking, "lost-1", -1_000)
        val kept = stored(card, "kept-1", -2_000)
        val plan = preparedNow().plan
        writer.script = { item ->
            if (item.budgetAccountReference == "ba-checking") Script.NotReceived else Script.Answers(ItemOutcome.Created("ref-${item.importIdentifier}"))
        }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertEquals(2, writer.createCalls.size)
        assertTrue(writer.createCalls.all { call -> call.items.map { it.budgetAccountReference }.distinct().size == 1 })
        assertEquals(SentRecordOutcome.Unknown, outcomeOf(lost.id))
        assertEquals(SentRecordOutcome.Written, outcomeOf(kept.id))
        assertNull(written.stopped)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["CredentialsRefused", "StoppedByGate"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-012"])
    @DisplayName("S-B-125: a call refused before it held items sends nothing more, and neither its items nor those of the Budget Accounts not reached were in a request: they are not sent, their Sent Records removed, and they are eligible again")
    fun refusalStopsTheUpload(refusal: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val card = bankAccount("Kestrel Card", "Rewards Card", BankAccountType.CreditCard)
        val first = stored(checking, "first-1", -1_000)
        val second = stored(card, "second-1", -2_000)
        val plan = preparedNow().plan
        writer.callRefusal = CallRefusal.valueOf(refusal)

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertEquals(UploadStop.valueOf(refusal), written.stopped)
        assertEquals(1, writer.createCalls.size)
        assertTrue(writer.written.isEmpty())
        assertTrue(writer.sent.isEmpty())
        assertNull(record(first.id))
        assertNull(record(second.id))
        assertEquals(listOf(ItemResult.NotSent(null), ItemResult.NotSent(null)), written.items.map { it.result })
        assertEquals(refusal == "CredentialsRefused", slice.refusals.isRefused(ServiceKey.budgetApp))
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertEquals(listOf(ReadBackOutcome.NotSent, ReadBackOutcome.NotSent), uploads.outcome(household())?.items?.map { it.second })
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006", "BR-012"])
    @DisplayName("A8: a call that fails in a way the contract does not name is Unknown, sends nothing more, and the Upload is ended")
    fun unexpectedFailureOfACall() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val card = bankAccount("Kestrel Card", "Rewards Card", BankAccountType.CreditCard)
        val first = stored(checking, "first-1", -1_000)
        val second = stored(card, "second-1", -2_000)
        val plan = preparedNow().plan
        writer.afterWrite = { throw IllegalStateException("The invented part failed after writing.") }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertEquals(UploadStop.Failed, written.stopped)
        assertEquals(1, writer.createCalls.size)
        assertEquals(listOf(ItemResult.Unknown(), ItemResult.NotSent(null)), written.items.map { it.result })
        assertTrue(outcomeOf(first.id) in setOf(SentRecordOutcome.Unknown, SentRecordOutcome.Written))
        assertNull(record(second.id))
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-006"])
    @DisplayName("O-8, O-9: an outcome that cannot be stored, with no Comparison after to settle it, leaves the send Unknown, never Written, and nothing is sent again")
    fun outcomeNotStored() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        slice.uploadStore.failsToRecordOutcomes = true
        failsAfterTheFirstRead()

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertFalse(written.items.single().stored)
        assertFalse(written.compared)
        assertEquals(1, writer.written.size)
        assertEquals(1, writer.createCalls.size)
        assertEquals(SentRecordOutcome.Unknown, outcomeOf(grocer.id))
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    /** Every read of the Budget App's changes after the check before O-7 fails: the Comparison after cannot read (A12). */
    private fun failsAfterTheFirstRead() {
        var reads = 0
        val answer = slice.budgetApp.reader.changesAnswer
        slice.budgetApp.reader.changesAnswer = { asked ->
            if (++reads > 1) slussen.pluginapi.budgetapp.ReadResult.TransientFailure(slussen.pluginapi.request.FailureKind.ServiceUnavailable) else answer(asked)
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["written", "nothing written"])
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("BR-005, ADR-007 §2: a Scheduled Fetch deferred while the plan was open starts once its confirmation has left the lane, written or not")
    fun deferredScheduledFetchAfterTheConfirmation(ending: String) = runTest {
        serve()
        grocer()
        val plan = preparedNow().plan
        slice.fetch.scheduledFetch()
        assertTrue(slice.coordinatorStore.scheduledFetchDeferred)
        if (ending == "nothing written") slice.stateVersion.raise()

        val confirmation = confirm(plan.id)

        if (ending == "written") assertInstanceOf(Confirmation.Written::class.java, confirmation)
        else assertEquals(Confirmation.NotWritten(NotWrittenReason.ChangedBeforeWriting), confirmation)
        assertEquals(1, slice.coordinatorStore.scheduledFetchStarts)
        assertFalse(slice.coordinatorStore.scheduledFetchDeferred)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A7: Sent Record Cannot Be Stored", businessRules = ["BR-006"])
    @DisplayName("A7: when whether O-7 committed cannot be read, nothing is sent and O-9 ends the Upload: the mode Normal, the send Unknown")
    fun commitOfO7NotReadable() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        slice.uploadStore.failsAfterConfirming = true
        slice.uploadStore.interrupt = { if (it == "confirmPlan:after") slice.uploadStore.failsToReadPlans = true }

        val confirmation = confirm(plan.id)

        slice.uploadStore.failsToReadPlans = false
        assertEquals(Confirmation.NotWritten(NotWrittenReason.SentRecordNotStored), confirmation)
        assertEquals(0, writer.calls)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
        assertEquals(SentRecordOutcome.Unknown, outcomeOf(grocer.id))
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-001", "BR-006"])
    @DisplayName("C5b review: a call refused by a failed check before the Budget App part is told as not sent, never as one that may have arrived")
    fun failedCheckBeforeTheCall() = runTest {
        serve()
        val grocer = grocer()
        val plan = preparedNow().plan
        slice.uploadStore.interrupt = { if (it == "confirmPlan:after") slice.uploadStore.failsToReadPlans = true }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        slice.uploadStore.failsToReadPlans = false
        assertEquals(UploadStop.NotAdmitted, written.stopped)
        assertEquals(listOf(ItemResult.NotSent(null)), written.items.map { it.result })
        assertEquals(0, writer.calls)
        assertNull(record(grocer.id))
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A7: Sent Record Cannot Be Stored", businessRules = ["BR-006"])
    @DisplayName("A7 (C5b review): O-7 refuses a plan with two items that send one Bank Transaction, and nothing is sent")
    fun twoSendsOfOneBankTransaction() = runTest {
        serve()
        val once = grocer()
        val plan = planted(household(), listOf(sendItem(1, once, budgetAccountId("Checking")), sendItem(2, once, budgetAccountId("Reserve Savings"))))

        assertEquals(Confirmation.NotWritten(NotWrittenReason.SentRecordNotStored), confirm(plan.id))

        assertEquals(0, writer.calls)
        assertNull(record(once.id))
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-006", "BR-010"])
    @DisplayName("ADR-002 §3: the in-memory O-8 and O-14 raise state_version whenever they change a row and leave it when they change none, as slussen.db does")
    fun o8AndO14RaiseTheStateVersion() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val leg = stored(checking, "move-1", -100_000)
        val plan = planted(household(), listOf(sendItem(1, leg, budgetAccountId("Checking"), UploadWriteKind.LinkedTransfer, budgetAccountId("Reserve Savings"), true)))
        val store = slice.uploadStore
        store.confirmPlan(plan.id, slice.clock.instant(), true)
        val version = { slice.stateVersion.value }

        var before = version()
        store.recordOutcomes(plan.id, budgetAccountId("Checking"), listOf(slussen.core.port.OutcomeToStore.Written(1, "ref-1")))
        assertTrue(version() > before, "O-8 changed a Sent Record")
        before = version()
        store.recordOutcomes(plan.id, budgetAccountId("Checking"), listOf(slussen.core.port.OutcomeToStore.Unknown(1)))
        assertEquals(before, version(), "O-8 changed no row: the send is settled already")
        store.recordClearing(slussen.core.port.ClearingToStore.NewCounterpart(plan.id, 1, budgetAccountId("Reserve Savings"), "cp-1", false, slice.clock.instant()))
        assertTrue(version() > before, "O-14 stored a Transfer Counterpart")
        before = version()
        val counterpart = slice.copyStore.transferCounterparts.single()
        store.recordClearing(slussen.core.port.ClearingToStore.Cleared(counterpart.id, slice.clock.instant()))
        assertTrue(version() > before, "O-14 marked it Cleared")
        before = version()
        store.recordClearing(slussen.core.port.ClearingToStore.Cleared(counterpart.id, slice.clock.instant()))
        assertEquals(before, version(), "O-14 changed no row: it is Cleared already")
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["unchanged", "changed"])
    @UseCase(id = "UC-006", scenario = "A7: Sent Record Cannot Be Stored", businessRules = ["BR-006"])
    @DisplayName("ADR-002 O-7 step 2: a retry is stored only while its Sent Record's outcome is the one captured at preparation; otherwise nothing is sent")
    fun reusedRecordChangedBeforeO7(change: String) = runTest {
        serve()
        val retried = grocer()
        val rejected = sent(retried, budgetAccountId("Checking"), SentRecordOutcome.Rejected)
        val plan = planted(household(), listOf(sendItem(1, retried, budgetAccountId("Checking"), reused = rejected)))
        // Changed behind the plan's back, without a raise of state_version: only O-7's own guard can see it.
        if (change == "changed") slice.copyStore.sentRecords.replaceAll { if (it.id == rejected.id) it.copy(outcome = SentRecordOutcome.Unknown) else it }

        val confirmation = confirm(plan.id)

        if (change == "changed") {
            assertEquals(Confirmation.NotWritten(NotWrittenReason.SentRecordNotStored), confirmation)
            assertEquals(0, writer.calls)
            assertEquals(SentRecordOutcome.Unknown, outcomeOf(retried.id))
        } else {
            assertInstanceOf(Confirmation.Written::class.java, confirmation)
            assertEquals(1, writer.createCalls.size)
            assertEquals(SentRecordOutcome.Written, outcomeOf(retried.id))
        }
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("O-9: when the end cannot be stored at the first try it is tried again, so that the pause does not outlast the Upload")
    fun finishTriedAgain() = runTest {
        serve()
        grocer()
        val plan = preparedNow().plan
        slice.uploadStore.failsToFinish = 1

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertTrue(written.finished)
        assertEquals(CoordinatorMode.Normal, slice.coordinatorStore.mode)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A10: Budget App Cannot Link a Transfer", businessRules = ["BR-007", "BR-009"])
    @DisplayName("S-B-81: a retry is recorded as sent as a linked transfer when its item sends it as one")
    fun retryRecordsSentAsTransfer() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val leg = stored(checking, "leg-1", -20_000)
        val earlier = sent(leg, budgetAccountId("Checking"), SentRecordOutcome.Unknown)
        val plan = planted(household(), listOf(sendItem(1, leg, budgetAccountId("Checking"), UploadWriteKind.LinkedTransfer, budgetAccountId("Reserve Savings"), false, earlier)))

        assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        val record = requireNotNull(record(leg.id))
        assertTrue(record.sentAsTransfer)
        assertEquals(SentRecordOutcome.Written, record.outcome)
        assertEquals("ba-reserve", writer.written.single().transferBudgetAccountReference)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-019"])
    @DisplayName("BR-019, S-B-74: the outcome is read back from the latest confirmed plan until the next plan of the Budget is prepared")
    fun outcomeReadBack() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val written = stored(checking, "w-1", -1_000)
        val notSent = stored(checking, "n-1", -2_000)
        val plan = preparedNow().plan
        writer.script = { item ->
            if (item.importIdentifier == notSent.importIdentifier) Script.Answers(ItemOutcome.NotSent("PLANTED-NOT-SENT"))
            else Script.Answers(ItemOutcome.Created("ref-${item.importIdentifier}"))
        }
        confirm(plan.id)

        val readBack = requireNotNull(uploads.outcome(household()))

        assertEquals(plan.id, readBack.plan.id)
        assertEquals(
            mapOf(written.id to ReadBackOutcome.Written, notSent.id to ReadBackOutcome.NotSent),
            readBack.items.associate { it.first.storedBankTransaction to it.second },
        )
        preparedNow()
        assertNull(uploads.outcome(household()))
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007", "BR-012"])
    @DisplayName("S-B-125: credentials refused to the request that held the items leave them Outcome Unknown; an item the part never put in it, and those of the Budget Accounts not reached, are not sent")
    fun credentialsRefusedToTheRequestThatHeldTheItems() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val card = bankAccount("Kestrel Card", "Rewards Card", BankAccountType.CreditCard)
        val inTheRequest = stored(checking, "first-1", -1_000)
        val heldBack = stored(checking, "first-2", -1_500)
        val notReached = stored(card, "second-1", -2_000)
        val plan = preparedNow().plan
        writer.callRefusal = CallRefusal.CredentialsRefusedOnSending
        writer.script = { item ->
            if (item.importIdentifier == heldBack.importIdentifier) Script.Answers(ItemOutcome.NotSent("PLANTED-NOT-SENT"))
            else Script.Answers(ItemOutcome.Created("ref-${item.importIdentifier}"))
        }

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertEquals(UploadStop.CredentialsRefused, written.stopped)
        assertTrue(slice.refusals.isRefused(ServiceKey.budgetApp))
        assertEquals(1, writer.createCalls.size)
        val results = written.items.associate { it.item.storedBankTransaction to it.result }
        assertEquals(ItemResult.Unknown(), results[inTheRequest.id])
        assertEquals(ItemResult.NotSent("PLANTED-NOT-SENT"), results[heldBack.id])
        assertEquals(ItemResult.NotSent(null), results[notReached.id])
        assertEquals(SentRecordOutcome.Unknown, outcomeOf(inTheRequest.id))
        assertNull(record(heldBack.id))
        assertNull(record(notReached.id))
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Unknown", "Rejected"])
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007", "BR-020"])
    @DisplayName("S-B-125: a retry the Upload stopped before sending has its earlier outcome back, Unknown or Rejected, and a second Upload sends it once")
    fun aRetryTheUploadStoppedBeforeKeepsItsEarlierOutcome(before: String) = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val again = stored(checking, "old-1", -12_000)
        val earlier = sent(again, budgetAccountId("Checking"), SentRecordOutcome.valueOf(before))
        val plan = preparedNow().plan
        writer.callRefusal = CallRefusal.StoppedByGate

        val written = assertInstanceOf(Confirmation.Written::class.java, confirm(plan.id))

        assertEquals(listOf(ItemResult.NotSent(null)), written.items.map { it.result })
        assertEquals(earlier.id, record(again.id)?.id)
        assertEquals(SentRecordOutcome.valueOf(before), outcomeOf(again.id))
        writer.callRefusal = null
        assertInstanceOf(Confirmation.Written::class.java, confirm(preparedNow().plan.id))
        assertEquals(SentRecordOutcome.Written, outcomeOf(again.id))
        assertEquals(1, writer.sent.size)
    }
}

/** S-B-106 at the confirmation, with a Budget App that does not refuse a reused Import Identifier (UC-004 BR-008). */
class UC006ResendAtConfirmationTest : UploadWritingFixture(FakeBudgetApp.PROFILE.copy(refusesReusedImportIdentifier = false)) {

    @Test
    @UseCase(id = "UC-006", scenario = "A7: Sent Record Cannot Be Stored", businessRules = ["BR-007"])
    @DisplayName("S-B-106: a resend of an unsettled send is confirmed only while an Import Anyway decided after its sent_at holds")
    fun importAnywayBeforeTheSendRefusesTheResend() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val unsettled = stored(checking, "old-1", -12_000)
        val earlier = sent(unsettled, budgetAccountId("Checking"), SentRecordOutcome.Unknown)
        slice.copyStore.reviewDecisions += StoredReviewDecision(unsettled.id, ReviewChoice.ImportAnyway, null, requireNotNull(earlier.sentAt).minus(Duration.ofHours(1)))
        val plan = planted(household(), listOf(sendItem(1, unsettled, budgetAccountId("Checking"), reused = earlier)))

        assertEquals(Confirmation.NotWritten(NotWrittenReason.SentRecordNotStored), confirm(plan.id))

        assertEquals(0, writer.calls)
        assertEquals(SentRecordOutcome.Unknown, outcomeOf(unsettled.id))
        assertEquals(UploadPlanState.Cancelled, slice.uploadStore.plan(plan.id)?.state)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("S-B-106: an Import Anyway decided after the send allows one resend")
    fun importAnywayAfterTheSendAllowsOneResend() = runTest {
        serve()
        val checking = bankAccount("Kestrel Checking", "Checking")
        val unsettled = stored(checking, "old-1", -12_000)
        sent(unsettled, budgetAccountId("Checking"), SentRecordOutcome.Unknown)
        assertEquals(Preparation.NothingToUpload, uploads.prepare(UploadScope.WholeBudget(household())))
        slice.clock.advance(Duration.ofMinutes(1))
        assertTrue(slice.review.decide(unsettled.id, slussen.core.port.ReviewChoice.ImportAnyway) is slussen.core.review.ReviewOutcome.Stored)
        val plan = preparedNow()

        assertInstanceOf(Confirmation.Written::class.java, confirm(plan.plan.id))

        assertEquals(1, writer.written.size)
        assertEquals(SentRecordOutcome.Written, outcomeOf(unsettled.id))
    }
}
