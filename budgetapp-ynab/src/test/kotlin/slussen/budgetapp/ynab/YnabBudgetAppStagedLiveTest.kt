package slussen.budgetapp.ynab

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ItemOutcome
import slussen.pluginapi.budgetapp.ReadState
import slussen.pluginapi.testfixtures.UseCase

/**
 * The live tests of ADR-005 §7, E-10 cases 18 to 29 and 32, against the Operator's throwaway YNAB Budget (C-011): the cases of
 * the second review of the Upload protocol (W4-R1 (a) to (g)) and of the audit of Wave 4 ((1) to (5)). Tagged `live`:
 * `gradlew check` never runs them, and no agent runs them (ADR-004 §2). The Operator runs them on his machine, one at a
 * time, with the two properties of ADR-003 §4 set outside the repository:
 *
 * `gradlew :budgetapp-ynab:test -PincludeLive --tests 'slussen.budgetapp.ynab.YnabBudgetAppStagedLiveTest.<method>'`.
 *
 * Every test first checks that the Budget's name contains "throwaway" (the guard of cases 1 to 17). Most need a step in
 * YNAB's own screens, which each prints and waits for; what a case needs before it runs (a Budget Account named for it,
 * case 21 run before case 25) it names when it is missing. Each prints what YNAB answered, which the Operator copies into
 * the checklist (`docs/build_out_plan.md` §7); a fact that would let Slussen write twice fails the test.
 */
@Tag("live")
class YnabBudgetAppStagedLiveTest {
    private val live = YnabLive()

    private fun created(outcome: ItemOutcome): String = (outcome as? ItemOutcome.Created)?.reference ?: fail("expected Created, was $outcome")

    /** A Budget Account of the throwaway Budget made for one case, which the Operator creates in YNAB's screens when it is missing. */
    private fun accountForCase(name: String): String =
        live.openAccountNamed(name) ?: fail("Create an open checking Budget Account named \"$name\" in the throwaway Budget, then run this test again.")

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-005"])
    @DisplayName("E-10 (18, W4-R1 (a)): a match merged by hand is read without a cursor from the read period's first day; which transaction remains, with which import_id, is printed, and a new create with the merged-away Import Identifier is never written a second time")
    fun aMatchMergedByHand() {
        val accounts = live.openAccounts()
        val date = live.today.minusDays(5)
        val amount = live.runAmount(18, 0)
        val memo = "E10 ${live.run} case 18 typed"
        live.typedEntry(accounts.first, amount, date, memo)
        val item = live.item(accounts.first, 18, 1, amount, date = date)
        live.create(item)
        live.waitFor("in YNAB, open the throwaway Budget, find the transaction of ${-amount / 1000.0} with the memo \"$memo\" and approve its match") {
            live.changes(null).transactions.firstOrNull { it.amount.thousandths == amount && it.approved }
        }
        val read = live.changes(null, from = live.today.minusDays(60)).transactions.filter { it.amount.thousandths == amount && it.budgetAccountReference == accounts.first }
        read.forEach { println("E-10 (18): ${it.reference.take(8)}… import_id ${if (it.importIdentifier == item.importIdentifier) "the item's" else it.importIdentifier ?: "none"}: ${it.state::class.simpleName}, approved ${it.approved}") }
        assertEquals(1, read.count { it.state == ReadState.Present }, "one transaction remains after the merge")
        val again = live.create(item).single()
        println("E-10 (18): a new create with the merged-away Import Identifier: $again")
        if (again is ItemOutcome.Created) {
            live.delete(again.reference)
            fail<Unit>("E-10 (18): YNAB created the merged-away Import Identifier again (deleted again)")
        }
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("E-10 (19, W4-R1 (b)): a create list holding an item YNAB matches to a Typed Entry: what data.transactions and duplicate_import_ids hold for it is printed")
    fun aListItemMatchedToATypedEntry() {
        val accounts = live.openAccounts()
        val date = live.today.minusDays(4)
        val amount = live.runAmount(19, 0)
        live.typedEntry(accounts.first, amount, date, "E10 ${live.run} case 19 typed")
        val matched = live.item(accounts.first, 19, 1, amount, date = date)
        val plain = live.item(accounts.first, 19, 2, live.runAmount(19, 2))

        val (status, body) = live.listCreate(matched, plain)

        println("E-10 (19): YNAB answered $status")
        val data = live.data(body)
        data["transactions"]?.jsonArray?.map { it.jsonObject }?.filter { it["import_id"]?.toString()?.contains(matched.importIdentifier) == true }?.forEach {
            println("E-10 (19): data.transactions holds the matched item: matched_transaction_id ${it["matched_transaction_id"]}, approved ${it["approved"]}")
        } ?: println("E-10 (19): data.transactions is absent")
        println("E-10 (19): duplicate_import_ids ${data["duplicate_import_ids"]}")
        assertEquals(201, status)
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("E-10 (20, W4-R1 (c)): case 1 for a linked transfer: a second create through the same transfer payee with the same Import Identifier is refused, and the other Budget Account holds one counterpart, not two")
    fun aLinkedTransferIsNeverCreatedTwice() {
        val accounts = live.openAccounts()
        val amount = live.runAmount(20, 0)
        val item = live.item(accounts.first, 20, 1, amount, other = accounts.second)
        created(live.create(item).single())

        val again = live.create(item).single()

        println("E-10 (20): the second create through the transfer payee: $again")
        val counterparts = live.changes(null).transactions.filter { it.budgetAccountReference == accounts.second && it.amount.thousandths == -amount && it.state == ReadState.Present }
        assertTrue(again !is ItemOutcome.Created, "the second create was written: $again")
        assertEquals(1, counterparts.size, "counterparts in the other Budget Account")
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("E-10 (21, W4-R1 (d)): the Operator moves a created transaction to another Budget Account of the Budget by hand; a read by the saved cursor prints whether it keeps its id and import_id and which Budget Account it names")
    fun aTransactionMovedByHand() {
        val accounts = live.openAccounts()
        val cursor = live.changes(null).next
        val item = live.item(accounts.first, 21, 1, live.runAmount(21, 1))
        val reference = created(live.create(item).single())
        live.save("case21", mapOf("reference" to reference, "importIdentifier" to item.importIdentifier, "account" to accounts.first, "amount" to item.amount.thousandths.toString()))

        live.waitFor("in YNAB, move the transaction of ${-item.amount.thousandths / 1000.0} with the memo \"${item.memo}\" to another Budget Account of the throwaway Budget") {
            live.lookup(reference)?.takeIf { it.budgetAccountReference != accounts.first }
                ?: live.changes(cursor).transactions.firstOrNull { it.amount == item.amount && it.budgetAccountReference != accounts.first }
        }
        live.changes(cursor).transactions.filter { it.amount == item.amount }.forEach {
            println(
                "E-10 (21): ${if (it.reference == reference) "the same id" else "another id"}, import_id ${if (it.importIdentifier == item.importIdentifier) "kept" else it.importIdentifier ?: "none"}, " +
                    "in ${if (it.budgetAccountReference == accounts.first) "the first Budget Account" else "another Budget Account"}: ${it.state::class.simpleName}",
            )
        }
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("E-10 (22, W4-R1 (e)): the Operator deletes a Budget Account the test wrote to, then the second throwaway Budget; what the reads and a create to each answer is printed (run case 17 first)")
    fun aBudgetAccountAndABudgetDeletedByHand() {
        live.openAccounts()
        val account = accountForCase("E10 case 22")
        val other = live.budgetsListed().firstOrNull { it.text("id") != live.budget && it.text("name").contains("throwaway", ignoreCase = true) }
            ?: fail("E-10 (22) needs the second throwaway Budget of case 17; run case 17 first, then this one.")
        val otherAccount = other.getValue("accounts").jsonArray.map { it.jsonObject }.firstOrNull { it["closed"].toString() == "false" && it["deleted"].toString() == "false" }?.text("id")
            ?: fail("E-10 (22): the second throwaway Budget has no open Budget Account.")
        val cursor = live.changes(null).next
        val written = created(live.create(live.item(account, 22, 1, live.runAmount(22, 1))).single())
        println("E-10 (22): a write into the second throwaway Budget answered ${live.singleCreateIn(other.text("id"), live.item(otherAccount, 22, 4, live.runAmount(22, 4))).first}")

        live.waitFor("in YNAB, delete the Budget Account \"E10 case 22\" of the throwaway Budget (if YNAB does not let you delete one that holds transactions, note that and stop this test)") {
            live.accounts().firstOrNull { it.text("id") == account }.let { if (it == null || it["deleted"].toString() == "true") true else null }
        }
        println("E-10 (22): the Budget Accounts read lists it ${live.accounts().firstOrNull { it.text("id") == account }?.let { "with deleted ${it["deleted"]}" } ?: "no more"}")
        println("E-10 (22): the read by cursor reports the transaction written: ${live.changes(cursor).transactions.firstOrNull { it.reference == written }?.state ?: "not at all"}")
        println("E-10 (22): a create to the deleted Budget Account: ${live.singleCreate(live.item(account, 22, 2, live.runAmount(22, 2))).first}")

        live.waitFor("in YNAB, delete the whole second throwaway Budget \"${other.text("name")}\"") {
            live.budgetsListed().none { it.text("id") == other.text("id") }.takeIf { it }
        }
        println("E-10 (22): a create to the deleted Budget: ${live.singleCreateIn(other.text("id"), live.item(otherAccount, 22, 3, live.runAmount(22, 3))).first}")
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A9: Budget App Rejects Transactions")
    @DisplayName("E-10 (23, W4-R1 (f)): a linked transfer whose other side is a closed Budget Account: YNAB's answer is printed")
    fun aTransferToAClosedBudgetAccount() {
        val accounts = live.openAccounts()
        val closed = live.accounts().firstOrNull { it["closed"].toString() == "true" && it["deleted"].toString() == "false" }?.text("id")
            ?: fail("Close one Budget Account of the throwaway Budget in YNAB's screens (as case 13 needs), then run this test again.")

        val outcome = live.create(live.item(accounts.first, 23, 1, live.runAmount(23, 1), other = closed)).single()

        println("E-10 (23): a linked transfer to a closed Budget Account: $outcome")
        if (outcome is ItemOutcome.Created) live.delete(outcome.reference)
    }

    /** Case 24 is run only when the Operator's YNAB subscription shows as lapsed; otherwise it is recorded as not run. */
    @Test
    @UseCase(id = "UC-006", scenario = "A9: Budget App Rejects Transactions")
    @DisplayName("E-10 (24, W4-R1 (g)): with the YNAB subscription lapsed, whether the read of the Budget Accounts is refused with the same code as a create (run only when it is lapsed)")
    fun aLapsedSubscription() {
        live.openAccounts()
        val (readStatus, readBody) = live.accountsAnswer()
        val item = live.item(live.openAccounts().first, 24, 1, live.runAmount(24, 1))
        val (createStatus, createBody) = live.singleCreate(item)
        if (createStatus == 201) {
            runCatching { live.delete(live.data(createBody).getValue("transaction").jsonObject.text("id")) }
            Assumptions.abort<Unit>("E-10 (24): the subscription is not lapsed; record case 24 as not run.")
        }
        fun code(body: String) = body.substringAfter("\"id\":\"", "?").substringBefore('"')
        println("E-10 (24): the read of the Budget Accounts answered $readStatus (code ${code(readBody)}); a create answered $createStatus (code ${code(createBody)})")
    }

    @Test
    @UseCase(id = "UC-006", scenario = "A8: Outcome Unknown", businessRules = ["BR-007"])
    @DisplayName("E-10 (25, the audit of Wave 4 (1)): after case 21's move by hand, a create with the same import_id into the original Budget Account: whether YNAB refuses or accepts it is printed")
    fun theMovedImportIdentifierAgain() {
        live.openAccounts()
        val moved = live.saved("case21") ?: fail("Run case 21 (aTransactionMovedByHand) first; it saves what this case needs under build/live-e10/.")
        val item = live.item(moved.getProperty("account"), 25, 1, moved.getProperty("amount").toLong()).copy(importIdentifier = moved.getProperty("importIdentifier"))

        val outcome = live.create(item).single()

        println("E-10 (25): a create with the moved transaction's import_id into its original Budget Account: $outcome")
        if (outcome is ItemOutcome.Created) live.delete(outcome.reference)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-016"])
    @DisplayName("E-10 (26, the audit of Wave 4 (2)): a linked transfer created and deleted between two reads by cursor, and one whose sent side's payee the Operator changes: whether both sides are reported each time, and whether the deleted ones keep import_id and the link, is printed")
    fun transfersChangedBetweenTwoReads() {
        val accounts = live.openAccounts()
        val first = live.changes(null).next
        val deleted = live.item(accounts.first, 26, 1, live.runAmount(26, 1), other = accounts.second)
        live.delete(created(live.create(deleted).single()))
        live.changes(first).transactions.filter { it.amount == deleted.amount || it.amount.thousandths == -deleted.amount.thousandths }.forEach {
            println("E-10 (26) deleted: ${it.state::class.simpleName} in ${if (it.budgetAccountReference == accounts.first) "the sent side" else "the other side"}, import_id ${it.importIdentifier?.let { "kept" } ?: "none"}, link ${it.transferLink?.let { "kept" } ?: "none"}")
        }

        val second = live.changes(null).next
        val changed = live.item(accounts.first, 26, 2, live.runAmount(26, 2), other = accounts.second)
        val reference = created(live.create(changed).single())
        val payeeBefore = live.lookup(reference)?.payee
        live.waitFor("in YNAB, change the payee of the transfer of ${-changed.amount.thousandths / 1000.0} in the first Budget Account to any other payee") {
            live.lookup(reference)?.takeIf { it.payee != payeeBefore || it.transferLink == null }
        }
        live.changes(second).transactions.filter { it.amount == changed.amount || it.amount.thousandths == -changed.amount.thousandths }.forEach {
            println("E-10 (26) payee changed: ${it.state::class.simpleName} in ${if (it.budgetAccountReference == accounts.first) "the sent side" else "the other side"}, link ${it.transferLink?.let { "kept" } ?: "none"}")
        }
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-011"])
    @DisplayName("E-10 (27, the audit of Wave 4 (3)): a linked transfer, then an ordinary create of the same amount and date into the Budget Account holding its Transfer Counterpart: whether YNAB matches it onto the counterpart or keeps both is printed")
    fun aCreateBesideATransferCounterpart() {
        val accounts = live.openAccounts()
        val amount = live.runAmount(27, 1)
        val date = live.today.minusDays(3)
        created(live.create(live.item(accounts.first, 27, 1, amount, date = date, other = accounts.second)).single())

        val ordinary = live.create(live.item(accounts.second, 27, 2, -amount, date = date)).single()

        println("E-10 (27): the ordinary create: $ordinary")
        live.rawTransactions(date.minusDays(1)).filter { it.text("account_id") == accounts.second && it["amount"].toString() == (-amount).toString() }.forEach {
            println("E-10 (27): in the counterpart's Budget Account: transfer ${it["transfer_account_id"].toString() != "null"}, matched_transaction_id ${it["matched_transaction_id"]}, import_id ${if (it["import_id"].toString() == "null") "none" else "set"}")
        }
    }

    @Test
    @UseCase(id = "UC-006", scenario = "Main Success Scenario", businessRules = ["BR-011"])
    @DisplayName("E-10 (28, the audit of Wave 4 (4)), S-B-119: a Transfer Counterpart the test created, settled by the Operator in YNAB's screens: the read of one transaction, which the core makes right before marking it, reads it cleared, so no clearing is sent to it; marked Cleared anyway, whether it keeps its settled state is printed, and the other side is unchanged")
    fun markingASettledCounterpartCleared() {
        val accounts = live.openAccounts()
        val reference = created(live.create(live.item(accounts.first, 28, 1, live.runAmount(28, 1), other = accounts.second)).single())
        val counterpart = live.lookup(reference)?.transferLink?.transactionReference ?: fail("E-10 (28): the leg carries no link")
        live.waitFor("in YNAB, reconcile the second Budget Account of the throwaway Budget so that the transfer of ${-live.runAmount(28, 1) / 1000.0} is part of it") {
            live.rawTransaction(counterpart).text("cleared").takeIf { it == "reconciled" }
        }
        val otherBefore = live.rawTransaction(reference)
        // S-B-119: the core reads the counterpart right before markCleared and sends none to one that reads cleared; reconciled must read cleared.
        assertEquals(true, live.lookup(counterpart)?.cleared, "the read of one transaction does not read the reconciled counterpart as cleared")

        val result = live.markCleared(counterpart)

        println("E-10 (28): marking the settled counterpart Cleared answered $result; it is now \"${live.rawTransaction(counterpart).text("cleared")}\"")
        assertEquals(otherBefore, live.rawTransaction(reference), "the other side changed")
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-004", "BR-016"])
    @DisplayName("E-10 (29, the audit of Wave 4 (5)): the Operator deletes a Budget Account the test wrote to; the reads without a cursor and by the saved cursor print whether it is absent and its transactions reported deleted")
    fun aBudgetAccountDeletedByHandIsRead() {
        live.openAccounts()
        val account = accountForCase("E10 case 29")
        val cursor = live.changes(null).next
        val written = created(live.create(live.item(account, 29, 1, live.runAmount(29, 1))).single())
        live.save("case29", mapOf("cursor" to cursor.value))

        live.waitFor("in YNAB, delete the Budget Account \"E10 case 29\" of the throwaway Budget") {
            live.accounts().firstOrNull { it.text("id") == account }.let { if (it == null || it["deleted"].toString() == "true") true else null }
        }
        println("E-10 (29): the Budget Accounts read lists it ${live.accounts().firstOrNull { it.text("id") == account }?.let { "with deleted ${it["deleted"]}" } ?: "no more"}")
        println("E-10 (29): without a cursor: ${live.changes(null).transactions.firstOrNull { it.reference == written }?.state ?: "not reported"}")
        println("E-10 (29): by the saved cursor: ${live.changes(ChangeCursor(cursor.value)).transactions.firstOrNull { it.reference == written }?.state ?: "not reported"}")
        live.stage("case29").delete()
    }

    /** Sets up what cases 8 and 32 wait for, so that the Operator can approve both in one visit to YNAB's screens. */
    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-003", "BR-005"])
    @DisplayName("E-10 (8, 32), set up: a payment and a linked transfer, each matched by YNAB to one typed by hand, wait for the Operator's approval in YNAB's screens")
    fun matchesToApprove() {
        listOf(8, 32).forEach { println("E-10 ($it): ${live.whatToApprove(live.matchToApprove(it))}") }
    }

    /**
     * E-10 (32), the audit A1's finding 5: Slussen keeps the Transfer Counterpart it recorded first. That would name a
     * hidden transaction only if the matched import had another side of its own. It passes when, before and after the
     * approval in YNAB's screens, the typed other side is the only one, still linked to the typed transfer.
     */
    @Test
    @UseCase(id = "UC-005", scenario = "Main Success Scenario", businessRules = ["BR-009", "BR-010"])
    @DisplayName("E-10 (32, the audit A1's finding 5): a linked transfer matched to one typed by hand, the match approved in YNAB's screens: every transaction of it is printed, and the typed transfer's other side is the only Transfer Counterpart before and after")
    fun aMatchedTransferApprovedByHand() {
        val match = live.matchToApprove(32)
        val amount = match.getProperty("amount").toLong()
        val typed = match.getProperty("typed")
        val typedSide = match.getProperty("typedSide")
        val sent = match.getProperty("sent")
        val names = mapOf(typed to "the typed leg", typedSide to "the typed other side", sent to "the sent leg")

        fun check(state: String) {
            val byCursor = live.changes(ChangeCursor(match.getProperty("cursor"))).transactions
            val full = live.changes(null).transactions
            listOf("by cursor" to byCursor, "without a cursor" to full).forEach { (read, transactions) ->
                val rows = transactions.filter { it.reference in names || (it.amount.thousandths == amount || it.amount.thousandths == -amount) && it.date.toString() == match.getProperty("date") }
                rows.forEach {
                    println(
                        "E-10 (32), $state, $read: ${names[it.reference] ?: "ANOTHER transaction"} in the ${if (it.budgetAccountReference == match.getProperty("account")) "first" else "second"} Budget Account: ${it.state::class.simpleName}, approved ${it.approved}, cleared ${it.cleared}, " +
                            "Import Identifier ${if (it.importIdentifier == match.getProperty("importIdentifier")) "the import's" else if (it.importIdentifier == null) "none" else "another"}, " +
                            "matched to ${it.matchedReference?.let { r -> names[r] ?: "another transaction" } ?: "none"}, linked to ${it.transferLink?.let { l -> names[l.transactionReference] ?: "another transaction" } ?: "none"}",
                    )
                }
                assertTrue(rows.all { it.reference in names }, "$state, $read: a transaction of this transfer beside the three known ones")
            }
            assertEquals(null, byCursor.firstOrNull { it.reference == sent }?.transferLink, "$state: the sent leg holds a link of its own")
            assertEquals(typedSide, full.firstOrNull { it.reference == typed }?.transferLink?.transactionReference, "$state: the typed leg's link")
            assertEquals(ReadState.Present, full.firstOrNull { it.reference == typedSide }?.state, "$state: the typed other side")
        }

        fun approved() = live.changes(ChangeCursor(match.getProperty("cursor"))).transactions.firstOrNull { it.amount.thousandths == amount && it.approved }
        if (approved() == null) check("pending")
        live.waitFor(live.whatToApprove(match)) { approved() }
        check("approved in YNAB's screens")
        live.stage("case32").delete()
    }
}
