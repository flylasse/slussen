package slussen.budgetapp.ynab

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import slussen.pluginapi.budgetapp.BudgetAppWriter
import slussen.pluginapi.budgetapp.ClearResult
import slussen.pluginapi.budgetapp.CreateItem
import slussen.pluginapi.budgetapp.CreateResult
import slussen.pluginapi.budgetapp.ItemOutcome
import slussen.pluginapi.diagnostic.LogEvent
import slussen.pluginapi.diagnostic.LogFact
import slussen.pluginapi.diagnostic.SlussenLog
import slussen.pluginapi.request.Admission
import slussen.pluginapi.request.FailureKind
import slussen.pluginapi.request.RefusalReason
import slussen.pluginapi.request.RequestContext
import slussen.pluginapi.request.RequestKind
import slussen.pluginapi.request.RequestSummary
import kotlin.coroutines.cancellation.CancellationException

/** What the YNAB writer logs (ADR-006 §1): closed events with counts, statuses and closed kinds only. */
internal enum class YnabWriteEvent : LogEvent {
    /** A list was answered; facts: its status and the number of items it carried. */
    ListAnswered,

    /** A list was refused as a whole and each of its items is sent alone (Q-08); fact: the number of items. */
    ListSentAgainOneByOne,

    /** A single send was answered; fact: its status. */
    SingleAnswered,

    /** A request got no answer, so every item it carried is Unknown; fact: how it ended. */
    AnswerLost,

    /** Items were settled without being sent; fact: how many, each NotSent. */
    SettledUnsent,

    /** A clearing was answered; fact: its status. */
    ClearingAnswered,
}

/** How a request that got no answer ended; only its name is ever logged. */
internal enum class Lost { Timeout, ConnectionLost, CancelledAfterItLeft, CancelledBeforeItLeft, StoppedByGate }

/**
 * The YNAB writer (ADR-001 §4.2.4, §4.2.5): it sends exactly the items it is handed, each at most once in a list and at
 * most once alone, every request admitted by the gate first, and reports one outcome per item. It decides nothing
 * about what to send: an item it cannot send as it is handed (an amount it cannot send exactly, a payee or memo longer
 * than YNAB accepts, which the core shortens (ADR-001 §4.2.4), an Import Identifier
 * YNAB cannot hold, a transfer it cannot link, a Budget Account not in the Budget or closed there) is in no request and is `NotSent`
 * with the reason (S-B-85); an item whose request got no
 * answer is `Unknown` and is never sent again, by this writer or by its HTTP library (no redirect followed, no retry).
 *
 * A call cancelled while it runs returns its outcomes all the same, every item not answered yet `Unknown`, or `NotSent`
 * when no request that held it had left (S-B-125), so that the
 * caller can record them before its own cancellation takes effect at its next suspension (ADR-001 §4.0).
 */
internal class YnabWriter(
    private val base: HttpUrl,
    private val http: OkHttpClient,
    private val log: SlussenLog,
    private val importIdentifierMaxLength: Int,
    private val payeeMaxLength: Int,
    private val memoMaxLength: Int,
) : BudgetAppWriter {

    override suspend fun create(budgetReference: String, items: List<CreateItem>, context: RequestContext): CreateResult {
        requireNotNull(context.credential) { "The core contacts YNAB only with stored credentials." }
        if (items.isEmpty()) return CreateResult.Answered(emptyList())
        val outcomes = arrayOfNulls<ItemOutcome>(items.size)
        // W4-R1 item 7 (S-B-85): an item the writer's own checks refuse is in no request, so it is NotSent, never Rejected.
        items.forEachIndexed { index, item -> refusalBeforeSending(item)?.let { outcomes[index] = ItemOutcome.NotSent(it) } }

        val payees = mutableMapOf<Int, String>()
        when (val read = readBudgetAccounts(budgetReference, context)) {
            is AccountsRead.Read -> items.indices.filter { outcomes[it] == null }.forEach { index ->
                val item = items[index]
                // UC-006 BR-007: an item whose Budget Account is not in the Budget named, as read in this call, is never sent and is NotSent, never Rejected (S-B-79, S-B-85).
                if (!read.holds(item.budgetAccountReference)) {
                    outcomes[index] = ItemOutcome.NotSent(NOT_IN_THE_BUDGET)
                    return@forEach
                }
                // S-B-117: YNAB accepts a create into a closed Budget Account (E-10 (13)), so the writer never sends one; NotSent, never Rejected.
                if (read.isClosed(item.budgetAccountReference)) {
                    outcomes[index] = ItemOutcome.NotSent(CLOSED_IN_THE_BUDGET)
                    return@forEach
                }
                val other = item.transferBudgetAccountReference ?: return@forEach
                // UC-006 BR-009: A Transfer is written as one linked transfer through the other Budget Account's transfer payee.
                when (val payee = read.payeeOf(other)) {
                    is TransferPayee.Found -> payees[index] = payee.id
                    is TransferPayee.Unusable -> outcomes[index] = ItemOutcome.NotSent(payee.reason)
                }
            }
            AccountsRead.TokenRefused -> return CreateResult.CredentialsRefused
            is AccountsRead.Stopped -> return CreateResult.StoppedByGate(read.reason)
            // S-B-79: without the Budget Accounts of the Budget no item can be checked, so none is sent: each is NotSent (S-B-85).
            AccountsRead.Unusable -> return CreateResult.Answered(outcomes.map { it ?: ItemOutcome.NotSent(ACCOUNTS_NOT_READ) })
            // S-B-125: a cancellation before any item was in a request: each is NotSent.
            AccountsRead.Cancelled -> return notSent(outcomes)
        }

        val toSend = items.indices.filter { outcomes[it] == null }
        val unsent = items.size - toSend.size
        if (unsent > 0) {
            // Every item settled before the send is NotSent: the writer's own checks and the read of the Budget Accounts (S-B-85).
            log.event(YnabWriteEvent.SettledUnsent, LogFact.Count(outcomes.count { it is ItemOutcome.NotSent }.toLong()))
        }
        if (toSend.isEmpty()) return answered(outcomes)

        val body = JsonObject(mapOf("transactions" to JsonArray(toSend.map { transactionOf(items[it], payees[it]) })))
        when (val attempt = attempt(context, createRequest(budgetReference, body, context))) {
            is Attempt.Stopped -> return CreateResult.StoppedByGate(attempt.reason)
            is Attempt.NoAnswer -> {
                lost(attempt.how)
                // S-B-125: a list cancelled before it left held nothing that was sent.
                if (attempt.how == Lost.CancelledBeforeItLeft) return notSent(outcomes)
            }
            is Attempt.Answered -> {
                log.event(YnabWriteEvent.ListAnswered, LogFact.Count(attempt.answer.status.toLong()), LogFact.Count(toSend.size.toLong()))
                val refusal = attempt.answer.refusal()
                when {
                    attempt.answer.status == 201 -> listOutcomes(attempt.answer.body, items, toSend)?.forEach { (index, outcome) -> outcomes[index] = outcome }
                    // ADR-001 §4.2.4: Refused credentials to a request that held items: Unknown for each that was in it (S-B-125).
                    refusal == Refusal.OfTheToken -> return CreateResult.CredentialsRefusedOnSending(answered(outcomes).outcomes)
                    attempt.answer.status in LIST_REFUSALS || refusal == Refusal.ByTheBudgetApp -> {
                        log.event(YnabWriteEvent.ListSentAgainOneByOne, LogFact.Count(toSend.size.toLong()))
                        sendOneByOne(budgetReference, items, toSend, payees, outcomes, context)
                    }
                    else -> Unit
                }
            }
        }
        return answered(outcomes)
    }

    /**
     * Q-08 (ADR-001 §4.2.5 A refused list, sent again one by one): each item of the refused list alone, in order, at
     * most once, each through the gate. Only an item YNAB refuses by itself is `Rejected`; the first answer that is not
     * one of the defined answers of a single send ends the sending, and that item and every item not sent yet are
     * `Unknown`.
     */
    private suspend fun sendOneByOne(
        budgetReference: String,
        items: List<CreateItem>,
        toSend: List<Int>,
        payees: Map<Int, String>,
        outcomes: Array<ItemOutcome?>,
        context: RequestContext,
    ) {
        for ((position, index) in toSend.withIndex()) {
            val item = items[index]
            val body = JsonObject(mapOf("transaction" to transactionOf(item, payees[index])))
            val outcome: ItemOutcome? = when (val attempt = attempt(context, createRequest(budgetReference, body, context))) {
                is Attempt.Stopped -> null.also { lost(Lost.StoppedByGate) }
                is Attempt.NoAnswer -> null.also { lost(attempt.how) }
                is Attempt.Answered -> {
                    log.event(YnabWriteEvent.SingleAnswered, LogFact.Count(attempt.answer.status.toLong()))
                    singleOutcome(attempt.answer, item)
                }
            }
            // UC-006 BR-007: An item whose outcome is unknown is never sent again by the writer, nor is any item after it in this call.
            if (outcome == null) {
                toSend.drop(position).forEach { outcomes[it] = ItemOutcome.Unknown }
                return
            }
            outcomes[index] = outcome
        }
    }

    /** The one outcome of a single send's answer (ADR-001 §4.2.5), or null when the answer ends the sending. */
    private fun singleOutcome(answer: HttpAnswer.Answered, item: CreateItem): ItemOutcome? {
        val refusal = answer.refusal()
        return when {
            answer.status == 201 -> parsedOrNull {
                val saved = Json.parseToJsonElement(answer.body).jsonObject.getValue("data").jsonObject.getValue("transaction").jsonObject
                val reference = saved.text("id")
                // W4-0 review item 8: a single transaction's answer counts as created only when it carries the item's own Import Identifier.
                if (saved.textOrNull("import_id") == item.importIdentifier && saved.textOrNull("account_id") == item.budgetAccountReference) {
                    ItemOutcome.Created(reference)
                } else {
                    ItemOutcome.Unknown
                }
            }
            answer.status == 409 -> ItemOutcome.AlreadyPresent(null)
            // S-B-79: a refusal of the Budget App for a reason of its own carries that reason's kind.
            answer.status == 400 || refusal == Refusal.ByTheBudgetApp -> ItemOutcome.Rejected(answer.errorDetail() ?: UNREADABLE_REASON, answer.refusalKind())
            // ADR-001 §4.2.4: an item refused because its Budget Account may not be in the Budget named is Unknown, never Rejected.
            answer.status == 404 -> ItemOutcome.Unknown
            else -> null
        }
    }

    /**
     * The outcomes of YNAB's `201` to a list, item by item by Import Identifier, or null when the answer cannot be read
     * (then every item stays `Unknown`). An item is `Created` only when exactly one saved transaction of its own Budget
     * Account carries its Import Identifier and the answer does not also name it a duplicate; `AlreadyPresent(null)`
     * only when it is named a duplicate and none of its Budget Account was saved with it; every other item, and every
     * item whose Import Identifier another item of the list shares, cannot be told apart and is `Unknown`.
     */
    private fun listOutcomes(body: String, items: List<CreateItem>, sent: List<Int>): Map<Int, ItemOutcome>? = parsedOrNull {
        val data = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonObject
        require("transactions" in data || "duplicate_import_ids" in data) { "neither saved transactions nor duplicates" }
        val saved = (data["transactions"]?.jsonArray ?: JsonArray(emptyList())).map { it.jsonObject }
            .map { Triple(it.text("id"), it.textOrNull("import_id"), it.text("account_id")) }
        val duplicates = (data["duplicate_import_ids"]?.jsonArray ?: JsonArray(emptyList())).map { it.jsonPrimitive.content }.toSet()
        val shared = sent.groupBy { items[it].importIdentifier }.filterValues { it.size > 1 }.keys
        sent.associateWith { index ->
            val item = items[index]
            val matches = saved.filter { (_, importIdentifier, account) -> importIdentifier == item.importIdentifier && account == item.budgetAccountReference }
            val duplicate = item.importIdentifier in duplicates
            when {
                item.importIdentifier in shared -> ItemOutcome.Unknown
                matches.size == 1 && !duplicate -> ItemOutcome.Created(matches.single().first)
                matches.isEmpty() && duplicate -> ItemOutcome.AlreadyPresent(null)
                else -> ItemOutcome.Unknown
            }
        }
    }

    /**
     * Why [item] cannot be sent exactly as it is handed, or null. The reason is shown to the Operator (UC-006 A9) and
     * names no value of the item.
     */
    private fun refusalBeforeSending(item: CreateItem): String? = when {
        // C-009: YNAB takes milliunits, the thousandths of Amount; RFC 8259 §6: only a whole number within ±(2^53 − 1) is held exactly by every reader of JSON.
        item.amount.thousandths !in -EXACT_LIMIT..EXACT_LIMIT -> "The amount is too large to be sent to YNAB exactly, so it was not sent."
        item.importIdentifier.isBlank() -> "The transaction has no Import Identifier, so it was not sent."
        item.importIdentifier.length > importIdentifierMaxLength -> "The Import Identifier is longer than YNAB accepts, so it was not sent."
        item.transferBudgetAccountReference == item.budgetAccountReference -> "A transfer to its own Budget Account cannot be linked in YNAB, so it was not sent."
        // UC-006 BR-015: the core shortens payee and memo (ADR-001 §4.2.4); the writer cuts nothing, so a longer text is not sent.
        (item.payee?.length ?: 0) > payeeMaxLength -> "The payee is longer than YNAB accepts, so the transaction was not sent."
        (item.memo?.length ?: 0) > memoMaxLength -> "The memo is longer than YNAB accepts, so the transaction was not sent."
        else -> null
    }

    /**
     * One transaction of a create request, its keys in this order (ADR-001 §4.2.5 Creating a list): `account_id`,
     * `date`, `amount` in milliunits, `payee_name` (or null) for an ordinary item or `payee_id` the other Budget
     * Account's transfer payee for a linked transfer, `memo` (or null), `cleared`, `approved` false, `import_id`. No
     * category, flag or split.
     */
    private fun transactionOf(item: CreateItem, transferPayee: String?): JsonObject = buildJsonObject {
        put("account_id", item.budgetAccountReference)
        put("date", item.date.toString())
        put("amount", item.amount.thousandths)
        if (transferPayee != null) put("payee_id", transferPayee) else put("payee_name", item.payee)
        put("memo", item.memo)
        put("cleared", if (item.cleared) "cleared" else "uncleared")
        // UC-006 BR-008: Every created transaction waits for the Operator's approval; nothing is ever sent approved.
        put("approved", false)
        // UC-006 BR-007: The Import Identifier is sent exactly as handed, so that YNAB refuses it once it holds it.
        put("import_id", item.importIdentifier)
    }

    override suspend fun markCleared(budgetReference: String, counterpartReference: String, context: RequestContext): ClearResult {
        requireNotNull(context.credential) { "The core contacts YNAB only with stored credentials." }
        // UC-006 BR-011: Marking a Transfer Counterpart Cleared changes nothing of it but its cleared marker.
        val body = JsonObject(mapOf("transactions" to JsonArray(listOf(JsonObject(mapOf("id" to JsonPrimitive(counterpartReference), "cleared" to JsonPrimitive("cleared")))))))
        val request = authorized(base.ofBudget(budgetReference, "transactions"), context)
            .patch(body.toString().toRequestBody(JSON)).build()
        return when (val attempt = attempt(context, request)) {
            is Attempt.Stopped -> ClearResult.NotCleared.also { lost(Lost.StoppedByGate) }
            is Attempt.NoAnswer -> {
                lost(attempt.how)
                if (attempt.how == Lost.CancelledBeforeItLeft) ClearResult.NotCleared else ClearResult.Unknown
            }
            is Attempt.Answered -> {
                log.event(YnabWriteEvent.ClearingAnswered, LogFact.Count(attempt.answer.status.toLong()))
                when {
                    attempt.answer.status == 200 -> parsedOrNull { clearedIn(attempt.answer.body, counterpartReference) } ?: ClearResult.Unknown
                    attempt.answer.status in CLEAR_REFUSALS || attempt.answer.refusal() != null -> ClearResult.NotCleared
                    else -> ClearResult.Unknown
                }
            }
        }
    }

    /**
     * Cleared when YNAB's `200` names the counterpart `cleared` or `reconciled`, NotCleared when it does not. YNAB's
     * `SaveTransactionsResponse` names what it saved as a list (`transactions`) or as one transaction (`transaction`);
     * both are read (C2 review item 5).
     */
    private fun clearedIn(body: String, counterpartReference: String): ClearResult {
        val data = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonObject
        val saved = (data["transactions"]?.jsonArray?.map { it.jsonObject } ?: emptyList()) +
            listOfNotNull(data["transaction"]?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.jsonObject)
        val counterpart = saved.singleOrNull { it.text("id") == counterpartReference }
        return if (counterpart != null && counterpart.text("cleared") in setOf("cleared", "reconciled")) ClearResult.Cleared else ClearResult.NotCleared
    }

    /**
     * The Budget Accounts of the Budget with their transfer payees (ADR-001 §4.2.5 The transfer payee, S-B-79): one read
     * in every call before anything is sent, through the gate as a read.
     */
    private suspend fun readBudgetAccounts(budgetReference: String, context: RequestContext): AccountsRead {
        val request = authorized(base.ofBudget(budgetReference, "accounts"), context).build()
        return when (val attempt = attempt(context, request, RequestKind.BudgetAppRead)) {
            is Attempt.Stopped -> AccountsRead.Stopped(attempt.reason)
            is Attempt.NoAnswer -> {
                lost(attempt.how)
                if (attempt.how == Lost.CancelledBeforeItLeft || attempt.how == Lost.CancelledAfterItLeft) AccountsRead.Cancelled else AccountsRead.Unusable
            }
            is Attempt.Answered -> when {
                attempt.answer.status == 200 -> parsedOrNull { accountsOf(attempt.answer.body) } ?: AccountsRead.Unusable
                attempt.answer.refusal() == Refusal.OfTheToken -> AccountsRead.TokenRefused
                else -> AccountsRead.Unusable
            }
        }
    }

    private fun accountsOf(body: String): AccountsRead.Read {
        val accounts = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonObject.getValue("accounts").jsonArray.map { it.jsonObject }
        return AccountsRead.Read(
            accounts.associate { account ->
                account.text("id") to BudgetAccountState(
                    closed = requireNotNull(account.getValue("closed").jsonPrimitive.booleanOrNull),
                    deleted = requireNotNull(account.getValue("deleted").jsonPrimitive.booleanOrNull),
                    transferPayee = account.textOrNull("transfer_payee_id")?.takeIf { it.isNotBlank() },
                )
            },
        )
    }

    private class BudgetAccountState(val closed: Boolean, val deleted: Boolean, val transferPayee: String?)

    private sealed interface TransferPayee {
        data class Found(val id: String) : TransferPayee {
            override fun toString(): String = "Found"
        }

        data class Unusable(val reason: String) : TransferPayee
    }

    private sealed interface AccountsRead {
        class Read(private val accounts: Map<String, BudgetAccountState>) : AccountsRead {
            /** S-B-79: the Budget Account is in the Budget named, as read in this call, and not deleted there. */
            fun holds(budgetAccount: String): Boolean = accounts[budgetAccount]?.deleted == false

            /** S-B-117: the Budget Account is closed in the Budget named, as read in this call. */
            fun isClosed(budgetAccount: String): Boolean = accounts[budgetAccount]?.closed == true

            /** ADR-001 §4.2.2, §4.2.5: a missing, deleted or closed other Budget Account, or one without a transfer payee, cannot be linked. */
            fun payeeOf(otherBudgetAccount: String): TransferPayee {
                val account = accounts[otherBudgetAccount]
                return when {
                    account == null -> TransferPayee.Unusable("The other Budget Account of this transfer is not in the Budget in YNAB, so the transfer was not sent.")
                    account.deleted -> TransferPayee.Unusable("The other Budget Account of this transfer is deleted in YNAB, so the transfer was not sent.")
                    account.closed -> TransferPayee.Unusable("The other Budget Account of this transfer is closed in YNAB, so the transfer was not sent.")
                    account.transferPayee == null -> TransferPayee.Unusable("YNAB offers no transfer to the other Budget Account of this transfer, so it was not sent.")
                    else -> TransferPayee.Found(account.transferPayee)
                }
            }

            override fun toString(): String = "Read"
        }

        data object TokenRefused : AccountsRead

        data class Stopped(val reason: RefusalReason) : AccountsRead

        data object Cancelled : AccountsRead

        data object Unusable : AccountsRead
    }

    /** What one request came to: refused by the gate (nothing left), no answer, or an answer. */
    private sealed interface Attempt {
        data class Stopped(val reason: RefusalReason) : Attempt

        data class NoAnswer(val how: Lost) : Attempt

        data class Answered(val answer: HttpAnswer.Answered) : Attempt
    }

    /**
     * Asks the gate, then sends [request] once (ADR-001 §4.0). A cancellation while the gate decides, or before the
     * request is handed to the HTTP library, is certain to have sent nothing ([Lost.CancelledBeforeItLeft]); one once
     * it is handed over may have sent it ([Lost.CancelledAfterItLeft]).
     */
    private suspend fun attempt(context: RequestContext, request: Request, kind: RequestKind = RequestKind.BudgetAppWrite): Attempt {
        val admission = try {
            context.gate.admit(RequestSummary(kind, null, null, unattended = false))
        } catch (e: CancellationException) {
            return Attempt.NoAnswer(Lost.CancelledBeforeItLeft)
        }
        if (admission is Admission.Refused) return Attempt.Stopped(admission.reason)
        try {
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            return Attempt.NoAnswer(Lost.CancelledBeforeItLeft)
        }
        val answer = try {
            http.send(request, context.timeout)
        } catch (e: CancellationException) {
            return Attempt.NoAnswer(Lost.CancelledAfterItLeft)
        }
        return when (answer) {
            is HttpAnswer.Answered -> Attempt.Answered(answer)
            is HttpAnswer.Failed -> Attempt.NoAnswer(if (answer.kind == FailureKind.Timeout) Lost.Timeout else Lost.ConnectionLost)
        }
    }

    private fun lost(how: Lost) = log.event(YnabWriteEvent.AnswerLost, LogFact.Value(how))

    /** A `POST` of [body] to the Budget's transactions (ADR-001 §4.2.5 Paths: the `/budgets` path the reads use). */
    private fun createRequest(budgetReference: String, body: JsonObject, context: RequestContext): Request =
        authorized(base.ofBudget(budgetReference, "transactions"), context).post(body.toString().toRequestBody(JSON)).build()

    /** Every item not answered yet is `Unknown`. */
    private fun answered(outcomes: Array<ItemOutcome?>): CreateResult.Answered =
        CreateResult.Answered(outcomes.map { it ?: ItemOutcome.Unknown })

    /** Every item not settled yet was in no request: `NotSent` (S-B-125). */
    private fun notSent(outcomes: Array<ItemOutcome?>): CreateResult.Answered =
        CreateResult.Answered(outcomes.map { it ?: ItemOutcome.NotSent(CANCELLED_BEFORE_SENDING) })

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()

        /** RFC 8259 §6: 2^53 − 1, the largest whole number every reader of a JSON number holds exactly. */
        const val EXACT_LIMIT: Long = 9_007_199_254_740_991

        /** ADR-001 §4.2.5: the answers to a list after which each item is sent alone (with a 403 not of the token). */
        val LIST_REFUSALS = setOf(400, 404, 409)

        /** ADR-001 §4.2.5 Marking Cleared: the answers that are NotCleared (with every 401 and 403). */
        val CLEAR_REFUSALS = setOf(400, 404)

        const val UNREADABLE_REASON = "YNAB refused this transaction and gave no reason that could be read."

        /** S-B-79, S-B-85: why an item whose Budget Account is missing or deleted in the read of the Budget was not sent. */
        const val NOT_IN_THE_BUDGET = "Its Budget Account is no longer in this Budget in YNAB, so the transaction was not sent."

        /** S-B-117: why an item whose Budget Account is closed in the read of the Budget was not sent (YNAB itself accepts it, E-10 (13)). */
        const val CLOSED_IN_THE_BUDGET = "Its Budget Account is closed in YNAB, so the transaction was not sent."

        /** S-B-125: why no item was sent when the call was cancelled before a request that held one. */
        const val CANCELLED_BEFORE_SENDING = "The Upload was stopped before the transaction was sent."

        /** S-B-79, S-B-85: why no item was sent when the Budget Accounts of the Budget could not be read. */
        const val ACCOUNTS_NOT_READ = "The Budget Accounts of this Budget could not be read from YNAB, so the transaction was not sent."
    }
}
