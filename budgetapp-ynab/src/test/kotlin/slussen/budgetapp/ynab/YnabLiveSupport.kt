package slussen.budgetapp.ynab

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.fail
import slussen.pluginapi.budgetapp.BudgetAppTransactionRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.ClearResult
import slussen.pluginapi.budgetapp.CreateItem
import slussen.pluginapi.budgetapp.CreateResult
import slussen.pluginapi.budgetapp.ItemOutcome
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.TransactionLookup
import slussen.pluginapi.diagnostic.LogEvent
import slussen.pluginapi.diagnostic.LogFact
import slussen.pluginapi.diagnostic.SlussenLog
import slussen.pluginapi.testfixtures.TestRequestContext
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.Secret
import java.io.File
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.LocalDateTime
import java.util.Properties

/**
 * What the live tests of ADR-005 §7 (E-10) share: the two test-only properties of ADR-003 §4, handed to the test task
 * only with `-PincludeLive`, a YNAB part on YNAB's public interface, and a plain client for the few requests the part
 * does not make (reading the Budget Accounts, deleting a transaction, a transaction entered as by hand). No value of
 * a Budget is written into the repository; nothing here runs unless the Operator runs a test tagged `live`.
 */
internal class YnabLive {
    val token: String = property("slussenLiveTestYnabAccessToken", "a personal access token of the throwaway Budget's YNAB user")
    val budget: String = property("slussenLiveTestYnabBudgetId", "the id of the throwaway YNAB Budget (C-011)")

    /** A tag of this run, so that every Import Identifier and memo a run writes is new and can be found again. */
    val run: String = LocalDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("MMddHHmmss"))

    /** YNAB gives every date in UTC (ADR-001 §4.2.5 Dates); every invented date lies some days before today there. */
    val today: LocalDate = LocalDate.now(ZoneOffset.UTC)

    private val http = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
    val app = YnabBudgetApp(SilentLog)

    fun context() = TestRequestContext(timeout = Duration.ofSeconds(30), credential = Secret(token))

    fun importIdentifier(case: Int, n: Int): String = "E10-$run-$case-$n"

    /** The smallest amount the Budget's currency allows, in milliunits (YNAB's `currency_format.decimal_digits`). */
    private val step: Long by lazy {
        val digits = budgetsListed().single { it.text("id") == budget }.getValue("currency_format").jsonObject.whole("decimal_digits")
        generateSequence(1L) { it * 10 }.elementAt((3 - digits.toInt()).coerceIn(0, 3))
    }

    /**
     * An outflow no earlier run can have written within the read windows of these tests (C2 review item 4): it is
     * derived from the minute of this run, which repeats only after 90 000 minutes (62 days, more than the 60 days the
     * tests read back), from the case and from [n], and is a whole number of the currency's smallest unit.
     */
    fun runAmount(case: Int, n: Int): Long {
        val minute = (System.currentTimeMillis() / 60_000) % 90_000
        return -(1_000 + (minute * 20 + case) * 4 + n) * step
    }

    /** Every Budget the token's user holds, with its Budget Accounts (OpenAPI `PlanSummary`). */
    fun budgetsListed(): List<JsonObject> = data(get("budgets?include_accounts=true")).getValue("budgets").jsonArray.map { it.jsonObject }

    /** The throwaway Budget's transactions as YNAB answers them, dated from [since] on (with `matched_transaction_id`). */
    fun rawTransactions(since: LocalDate): List<JsonObject> =
        data(get("budgets/$budget/transactions?since_date=$since")).getValue("transactions").jsonArray.map { it.jsonObject }

    fun item(account: String, case: Int, n: Int, amount: Long, date: LocalDate = today.minusDays(3), cleared: Boolean = false, other: String? = null) =
        CreateItem(account, importIdentifier(case, n), date, Amount(amount), if (other == null) "E10 live payee $case" else null, "E10 $run case $case item $n", cleared, other)

    fun create(vararg items: CreateItem): List<ItemOutcome> = when (val result = runBlocking { app.writer.create(budget, items.toList(), context()) }) {
        is CreateResult.Answered -> result.outcomes
        else -> fail("the write was not answered: $result")
    }

    fun markCleared(reference: String): ClearResult = runBlocking { app.writer.markCleared(budget, reference, context()) }

    fun lookup(reference: String): BudgetAppTransactionRead? =
        when (val result = runBlocking { app.reader.readTransaction(budget, reference, context()) }) {
            is ReadResult.Answered -> (result.value as? TransactionLookup.Found)?.transaction
            else -> fail("the read of one transaction failed: $result")
        }

    fun changes(since: ChangeCursor?, from: LocalDate = today.minusDays(60)): ChangeSet =
        when (val result = runBlocking { app.reader.readChanges(budget, since, from, context()) }) {
            is ReadResult.Answered -> result.value
            else -> fail("the read of changes failed: $result")
        }

    /** The Budget's name and its Budget Accounts (OpenAPI `Account`), read as YNAB answers them. */
    fun accounts(): List<JsonObject> = data(get("budgets/$budget/accounts")).getValue("accounts").jsonArray.map { it.jsonObject }

    /**
     * The open Budget Accounts of the throwaway Budget (C-011: at least three in one currency, one of them for a credit
     * card), refusing to go on unless the Budget's name says it is a throwaway one, so that no live test writes into a
     * Budget of the Operator's money by a mistaken property.
     */
    fun openAccounts(): OpenAccounts {
        val name = budgetsListed().single { it.text("id") == budget }.text("name")
        if (!name.contains("throwaway", ignoreCase = true)) {
            fail<Unit>("The Budget of slussenLiveTestYnabBudgetId is not named as a throwaway Budget: the live tests that write run only on a Budget whose name contains \"throwaway\" (C-011).")
        }
        val open = accounts().filter { it.flag("closed") == false && it.flag("deleted") == false }
        val card = open.firstOrNull { it.text("type") == "creditCard" } ?: fail("The throwaway Budget needs an open credit card Budget Account (ADR-005 §7).")
        val others = open.filter { it.text("type") != "creditCard" }
        if (others.size < 2) fail<Unit>("The throwaway Budget needs at least three open Budget Accounts, one for a credit card (ADR-005 §7).")
        return OpenAccounts(others[0].text("id"), others[1].text("id"), card.text("id"))
    }

    data class OpenAccounts(val first: String, val second: String, val card: String)

    fun transferPayeeOf(account: String): String = accounts().single { it.text("id") == account }.text("transfer_payee_id")

    /** A transaction created without an Import Identifier, which YNAB treats as entered by hand (OpenAPI `import_id`). */
    fun typedEntry(account: String, amount: Long, date: LocalDate, memo: String, payeeId: String? = null): String {
        val payee = if (payeeId == null) """"payee_name":"E10 typed entry"""" else """"payee_id":"$payeeId""""
        val body = """{"transaction":{"account_id":"$account","date":"$date","amount":$amount,$payee,"memo":"$memo","cleared":"uncleared","approved":false}}"""
        return data(created("budgets/$budget/transactions", body, expect = 201)).getValue("transaction").jsonObject.text("id")
    }

    /** Where a case keeps what a later run or case reads, under the module's `build/` folder: no secret, never committed. */
    fun stage(name: String) = File("build/live-e10/$name.properties")

    fun saved(name: String): Properties? = stage(name).takeIf { it.exists() }?.let { file -> Properties().apply { file.inputStream().use { load(it) } } }

    fun save(name: String, values: Map<String, String>) {
        stage(name).parentFile.mkdirs()
        Properties().apply {
            values.forEach { (key, value) -> setProperty(key, value) }
            stage(name).outputStream().use { store(it, "E-10 $name: no secret; never committed") }
        }
    }

    /**
     * What case [case] (8: a payment, 32: a linked transfer) waits for the Operator to approve in YNAB's screens: a
     * transaction typed by hand and Slussen's create YNAB matched to it. Set up once and saved, so that the case can be
     * run again until the Operator has approved it; the case deletes the saved state once it passed.
     */
    fun matchToApprove(case: Int): Properties = saved("case$case") ?: run {
        val accounts = openAccounts()
        val date = today.minusDays(6)
        val amount = runAmount(case, 0)
        val memo = "E10 $run case $case typed"
        val typed = typedEntry(accounts.first, amount, date, memo, payeeId = if (case == 32) transferPayeeOf(accounts.second) else null)
        val typedSide = lookup(typed)?.transferLink?.transactionReference
        val cursor = changes(null).next
        val item = item(accounts.first, case, 1, amount, date = date, other = if (case == 32) accounts.second else null)
        val sent = (create(item).single() as? ItemOutcome.Created)?.reference ?: fail("expected Created")
        if (changes(cursor).transactions.none { it.reference == sent && it.matchedReference == typed }) fail<Unit>("YNAB did not match the create of case $case to the typed transaction")
        save(
            "case$case",
            mapOf(
                "account" to accounts.first, "second" to accounts.second, "date" to date.toString(), "amount" to amount.toString(), "memo" to memo, "typed" to typed,
                "typedSide" to typedSide.orEmpty(), "cursor" to cursor.value, "sent" to sent, "importIdentifier" to item.importIdentifier,
            ),
        )
        saved("case$case")!!
    }

    /** What the Operator looks for in YNAB's screens to approve the match of [matchToApprove]. */
    fun whatToApprove(match: Properties): String {
        val name = accounts().single { it.text("id") == match.getProperty("account") }.text("name")
        return "in YNAB, open the throwaway Budget, in the Budget Account \"$name\" find the matched transaction of ${-match.getProperty("amount").toLong() / 1000.0} dated ${match.getProperty("date")} with the memo \"${match.getProperty("memo")}\" and approve the match"
    }

    /** Approves one transaction of the throwaway Budget through YNAB's public interface, not in its screens. */
    fun approve(reference: String) {
        val (status, _) = call(Request.Builder().url(BASE + "budgets/$budget/transactions/$reference").put("""{"transaction":{"approved":true}}""".toRequestBody(JSON)))
        if (status != 200) fail<Unit>("YNAB answered $status to approving a transaction")
    }

    /** A single create as YNAB's documentation describes it, for the status of its answer alone. */
    fun singleCreateStatus(item: CreateItem): Int = singleCreate(item).first

    /** The status of a single create as YNAB's documentation describes it, and its body. */
    fun singleCreate(item: CreateItem): Pair<Int, String> {
        val body = """{"transaction":{"account_id":"${item.budgetAccountReference}","date":"${item.date}","amount":${item.amount.thousandths},""" +
            """"payee_name":"E10 live payee","memo":null,"cleared":"uncleared","approved":false,"import_id":"${item.importIdentifier}"}}"""
        return call(Request.Builder().url(BASE + "budgets/$budget/transactions").post(body.toRequestBody(JSON)))
    }

    /** A create of [items] as one list, as YNAB's documentation describes it, for its status and the body of its answer. */
    fun listCreate(vararg items: CreateItem): Pair<Int, String> {
        val transactions = items.joinToString(",") { item ->
            """{"account_id":"${item.budgetAccountReference}","date":"${item.date}","amount":${item.amount.thousandths},""" +
                """"payee_name":"E10 live payee","memo":"${item.memo}","cleared":"uncleared","approved":false,"import_id":"${item.importIdentifier}"}"""
        }
        return call(Request.Builder().url(BASE + "budgets/$budget/transactions").post("""{"transactions":[$transactions]}""".toRequestBody(JSON)))
    }

    /** A single create of [item] into the Budget [budgetId], which need not be the throwaway Budget of the properties. */
    fun singleCreateIn(budgetId: String, item: CreateItem): Pair<Int, String> {
        val body = """{"transaction":{"account_id":"${item.budgetAccountReference}","date":"${item.date}","amount":${item.amount.thousandths},""" +
            """"payee_name":"E10 live payee","memo":null,"cleared":"uncleared","approved":false,"import_id":"${item.importIdentifier}"}}"""
        return call(Request.Builder().url(BASE + "budgets/$budgetId/transactions").post(body.toRequestBody(JSON)))
    }

    /** One transaction of the throwaway Budget as YNAB answers it (OpenAPI `TransactionDetail`), with `cleared` as YNAB names it. */
    fun rawTransaction(reference: String): JsonObject = data(get("budgets/$budget/transactions/$reference")).getValue("transaction").jsonObject

    /** The status of a read of the Budget Accounts and its body, whatever YNAB answers. */
    fun accountsAnswer(): Pair<Int, String> = call(Request.Builder().url(BASE + "budgets/$budget/accounts"))

    /** The Budget Account of the throwaway Budget named [name], open and not deleted, or null. */
    fun openAccountNamed(name: String): String? =
        accounts().firstOrNull { it.text("name") == name && it.flag("closed") == false && it.flag("deleted") == false }?.text("id")

    fun delete(reference: String) {
        val (status, _) = call(Request.Builder().url(BASE + "budgets/$budget/transactions/$reference").delete())
        if (status != 200) fail<Unit>("YNAB answered $status to deleting a transaction")
    }

    fun get(path: String): String = call(Request.Builder().url(BASE + path)).let { (status, body) -> if (status == 200) body else fail("YNAB answered $status to a read") }

    private fun created(path: String, body: String, expect: Int): String =
        call(Request.Builder().url(BASE + path).post(body.toRequestBody(JSON))).let { (status, answer) -> if (status == expect) answer else fail("YNAB answered $status") }

    private fun call(builder: Request.Builder): Pair<Int, String> =
        http.newCall(builder.header("Authorization", "Bearer $token").build()).execute().use { it.code to it.body!!.string() }

    fun data(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonObject

    fun JsonObject.flag(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull

    /** Polls [check] every [every] until it is not null or [limit] has passed, for a step the Operator takes in YNAB's screens. */
    fun <T> waitFor(what: String, limit: Duration = Duration.ofMinutes(20), every: Duration = Duration.ofSeconds(45), check: () -> T?): T {
        println("E-10, waiting for you (at most ${limit.toMinutes()} minutes): $what")
        val deadline = System.nanoTime() + limit.toNanos()
        while (System.nanoTime() < deadline) {
            check()?.let { return it }
            Thread.sleep(every.toMillis())
        }
        return fail("E-10: not seen within ${limit.toMinutes()} minutes: $what")
    }

    /** Polls [check] every [every] until it is not null, or gives null once [limit] has passed (no step of the Operator's: YNAB catching up). */
    fun <T> poll(limit: Duration, every: Duration, check: () -> T?): T? {
        val deadline = System.nanoTime() + limit.toNanos()
        while (true) {
            check()?.let { return it }
            if (System.nanoTime() >= deadline) return null
            Thread.sleep(every.toMillis())
        }
    }

    private object SilentLog : SlussenLog {
        override fun event(event: LogEvent, vararg facts: LogFact) {}

        override fun detail(event: LogEvent, message: () -> String) {}
    }

    companion object {
        const val BASE = YnabBudgetApp.PUBLIC_INTERFACE
        val JSON = "application/json; charset=utf-8".toMediaType()

        /** ADR-003 §4, ADR-004 §2: a missing property fails with its name and where it goes, never passes silently. */
        fun property(name: String, what: String): String = System.getenv(name)?.takeIf { it.isNotBlank() }
            ?: fail("The live test needs $name ($what): set it in ~/.gradle/gradle.properties or as ORG_GRADLE_PROJECT_$name, and run with -PincludeLive.")
    }
}
