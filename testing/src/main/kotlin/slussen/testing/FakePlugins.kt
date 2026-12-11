package slussen.testing

import slussen.pluginapi.budgetapp.BudgetApp
import slussen.pluginapi.budgetapp.BudgetAppProfile
import slussen.pluginapi.budgetapp.BudgetAppReader
import slussen.pluginapi.budgetapp.BudgetAppWriter
import slussen.pluginapi.budgetapp.BudgetRead
import slussen.pluginapi.budgetapp.ChangeCursor
import slussen.pluginapi.budgetapp.ChangeSet
import slussen.pluginapi.budgetapp.ClearResult
import slussen.pluginapi.budgetapp.CreateItem
import slussen.pluginapi.budgetapp.CreateResult
import slussen.pluginapi.budgetapp.ReadResult
import slussen.pluginapi.budgetapp.TransactionLookup
import slussen.pluginapi.credential.CredentialCapability
import slussen.pluginapi.credential.CredentialCheck
import slussen.pluginapi.credential.CredentialField
import slussen.pluginapi.credential.CredentialForm
import slussen.pluginapi.credential.CredentialInput
import slussen.pluginapi.credential.FieldKind
import slussen.pluginapi.provider.BankAccountSelection
import slussen.pluginapi.provider.BankConsentCapability
import slussen.pluginapi.provider.DataProvider
import slussen.pluginapi.provider.DataProviderProfile
import slussen.pluginapi.provider.FetchRequest
import slussen.pluginapi.provider.FetchResponse
import slussen.pluginapi.provider.OperatorPresence
import slussen.pluginapi.provider.ReadKind
import slussen.pluginapi.provider.SourceOutcome
import slussen.pluginapi.request.Admission
import slussen.pluginapi.request.RequestContext
import slussen.pluginapi.request.RequestGate
import slussen.pluginapi.request.RequestKind
import slussen.pluginapi.request.RequestSummary
import slussen.pluginapi.value.Secret
import java.time.LocalDate

/**
 * A scripted [CredentialCapability]: it declares [form], asks the gate before its one request like a real part
 * (ADR-001 §4.0), and answers with [answer]. Every check and every context it was given is kept for assertions.
 */
class ScriptedCredentials(
    override val form: CredentialForm,
    private val requestKind: RequestKind,
    var answer: CredentialCheck,
) : CredentialCapability {
    val checkedInputs = mutableListOf<CredentialInput>()
    val contexts = mutableListOf<RequestContext>()
    var requestsSent = 0
        private set

    /**
     * When true, the part sees before sending anything that the entry cannot be valid, for example a malformed token,
     * and answers `Refused` without calling the gate (ADR-001 §4.5, UC-014 A1).
     */
    var refusesUnsent: Boolean = false

    /** Runs before the part answers, so that a test can hold the check and see it while it runs (NFR-023). */
    var beforeAnswer: suspend () -> Unit = {}

    override suspend fun check(input: CredentialInput, context: RequestContext): CredentialCheck {
        checkedInputs += input
        contexts += context
        beforeAnswer()
        if (refusesUnsent) return CredentialCheck.Refused
        val admission = context.gate.admit(RequestSummary(requestKind, null, null, unattended = false))
        if (admission is Admission.Refused) return CredentialCheck.StoppedByGate(admission.reason)
        requestsSent++
        return answer
    }
}

/** One read of changes a [ScriptedBudgetAppReader] was asked for (ADR-001 §4.2.3). */
data class ChangesRead(val budgetReference: String, val since: ChangeCursor?, val from: LocalDate)

/**
 * A scripted Budget App reader: answers [readBudgetsAnswer] and [changesAnswer] and counts the requests it sent. Without
 * a scripted answer, every Budget has no changed transaction and the cursor `cursor-<n>` of the [n]th read.
 */
class ScriptedBudgetAppReader(var readBudgetsAnswer: ReadResult<List<BudgetRead>>) : BudgetAppReader {
    var budgetReads = 0
        private set
    val contexts = mutableListOf<RequestContext>()

    /** Every read of changes the gate let out, in order. */
    val changeReads = mutableListOf<ChangesRead>()

    /** What the Budget App answers to a read of changes once the gate admitted it. */
    var changesAnswer: (ChangesRead) -> ReadResult<ChangeSet> = { ReadResult.Answered(ChangeSet(emptyList(), ChangeCursor("cursor-${changeReads.size}"))) }

    override suspend fun readBudgets(context: RequestContext): ReadResult<List<BudgetRead>> {
        contexts += context
        val admission = context.gate.admit(RequestSummary(RequestKind.BudgetAppRead, null, null, unattended = false))
        if (admission is Admission.Refused) return ReadResult.StoppedByGate(admission.reason)
        budgetReads++
        return readBudgetsAnswer
    }

    /** Every read of one transaction the gate let out, as (Budget reference, transaction reference), in order. */
    val transactionReads = mutableListOf<Pair<String, String>>()

    /**
     * What the Budget App answers to a read of one transaction once the gate admitted it (ADR-001 §4.2.3, ADR-007 §6
     * step 8). Without a scripted answer, a test that reads one fails, as nothing but an Upload reads one.
     */
    var transactionAnswer: (budgetReference: String, transactionReference: String) -> ReadResult<TransactionLookup> =
        { _, _ -> error("No answer to a read of one transaction is scripted (UC-006).") }

    override suspend fun readTransaction(
        budgetReference: String,
        transactionReference: String,
        context: RequestContext,
    ): ReadResult<TransactionLookup> {
        contexts += context
        val admission = context.gate.admit(RequestSummary(RequestKind.BudgetAppRead, null, null, unattended = false))
        if (admission is Admission.Refused) return ReadResult.StoppedByGate(admission.reason)
        transactionReads += budgetReference to transactionReference
        return transactionAnswer(budgetReference, transactionReference)
    }

    override suspend fun readChanges(
        budgetReference: String,
        since: ChangeCursor?,
        from: LocalDate,
        context: RequestContext,
    ): ReadResult<ChangeSet> {
        contexts += context
        val admission = context.gate.admit(RequestSummary(RequestKind.BudgetAppRead, null, null, unattended = false))
        if (admission is Admission.Refused) return ReadResult.StoppedByGate(admission.reason)
        val read = ChangesRead(budgetReference, since, from)
        changeReads += read
        return changesAnswer(read)
    }
}

/** A Budget App writer that records every call; Phase 7 writes nothing to the Budget App (UC-013 failure postcondition). */
class RecordingBudgetAppWriter : BudgetAppWriter {
    var calls = 0
        private set

    override suspend fun create(budgetReference: String, items: List<CreateItem>, context: RequestContext): CreateResult {
        calls++
        error("Nothing is written to the Budget App in this slice.")
    }

    override suspend fun markCleared(budgetReference: String, counterpartReference: String, context: RequestContext): ClearResult {
        calls++
        error("Nothing is written to the Budget App in this slice.")
    }
}

/** A fake Budget App with invented declarations; its name is the invented "Example Budget App". */
class FakeBudgetApp(
    override val credentials: ScriptedCredentials = ScriptedCredentials(
        CredentialForm(listOf(CredentialField("token", FieldKind.Secret, "Access token, from the example budget app's settings"))),
        RequestKind.BudgetAppRead,
        CredentialCheck.Accepted(Secret(ExampleData.BUDGET_APP_TOKEN)),
    ),
    override val reader: ScriptedBudgetAppReader = ScriptedBudgetAppReader(ReadResult.Answered(ExampleData.budgetsRead())),
    override val writer: RecordingBudgetAppWriter = RecordingBudgetAppWriter(),
    /** The invented declarations; a test of a capability gives its own (UC-006 A10, BR-007, BR-016). */
    override val profile: BudgetAppProfile = PROFILE,
) : BudgetApp {
    companion object {
        /** The declarations of the invented Budget App, like YNAB's (C-009). */
        val PROFILE: BudgetAppProfile = BudgetAppProfile(
            name = ExampleData.BUDGET_APP_NAME,
            importIdentifierMaxLength = 36,
            payeeMaxLength = 200,
            memoMaxLength = 500,
            matchingDateWindowDays = ExampleData.MATCHING_DATE_WINDOW_DAYS,
            refusesReusedImportIdentifier = true,
            supportsClearedMarker = true,
            supportsLinkedTransfers = true,
        )
    }
}

/**
 * A fake Data Provider with invented declarations. Its [fetch] asks the gate before its one request, like a part whose
 * Data Provider answers every Bank Account in one request (ADR-001 §4.0), naming the Bank Account it reads when it
 * reads exactly one, and then answers with [fetchAnswer]; a test
 * that scripts no answer fails when it is asked, as opening Slussen must not fetch (UC-008 BR-001). Every request and
 * context it was given is kept for assertions.
 */
class FakeDataProvider(
    override val profile: DataProviderProfile,
    override val credentials: ScriptedCredentials = ScriptedCredentials(
        CredentialForm(listOf(CredentialField("setupKey", FieldKind.Secret, "Setup key, from the example provider's website"))),
        RequestKind.Other,
        CredentialCheck.Accepted(Secret(ExampleData.EXCHANGED_ACCESS_CREDENTIAL)),
    ),
    /** The Bank Consent operations, given exactly when [profile] needs a Bank Consent (ADR-001 §4.1). */
    override val bankConsent: BankConsentCapability? = null,
) : DataProvider {
    /** How often [fetch] was called, whether or not the gate let its request out. */
    var fetches = 0
        private set

    /** How many requests the gate let out. */
    var requestsSent = 0
        private set

    val fetchRequests = mutableListOf<FetchRequest>()
    val fetchContexts = mutableListOf<RequestContext>()

    /** What the Data Provider answers once the gate admitted the request. */
    var fetchAnswer: (FetchRequest) -> FetchResponse = { error("No Fetch answer scripted (UC-001).") }

    /** False for a part whose requests cannot show the Bank that the Operator is present, so that each is unattended (S-B-46). */
    var showsPresence: Boolean = true

    /** Runs after the gate admitted the request and before [fetchAnswer]: a test can hold the Fetch here while it looks at the screen. */
    var beforeAnswer: suspend () -> Unit = {}

    /**
     * When set, the fake reads as a part that needs a Bank Consent does (ADR-001 §4.1.1): it sends no request of its own
     * and answers what this reader answers, which asks the gate before each request itself, Bank Account by Bank Account
     * and page by page. [fetchAnswer] is then not used.
     */
    var readsEachBankAccount: (suspend (FetchRequest, RequestGate) -> FetchResponse)? = null

    override suspend fun fetch(request: FetchRequest, context: RequestContext): FetchResponse {
        fetches++
        fetchRequests += request
        fetchContexts += context
        readsEachBankAccount?.let { return it(request, context.gate) }
        val admission = context.gate.admit(
            RequestSummary(kindOf(request), null, readsOne(request), unattended = request.presence == OperatorPresence.Unattended || !showsPresence),
        )
        if (admission is Admission.Refused) {
            return FetchResponse(SourceOutcome.StoppedByGate(admission.reason), emptyList(), emptyList())
        }
        requestsSent++
        beforeAnswer()
        return fetchAnswer(request)
    }

    /** The one Bank Account the request reads, when it selects exactly one; a request for several names none. */
    private fun readsOne(request: FetchRequest): String? =
        (request.bankAccounts as? BankAccountSelection.Selected)?.bankAccounts?.singleOrNull()?.providerReference

    private fun kindOf(request: FetchRequest): RequestKind = when (val selection = request.bankAccounts) {
        is BankAccountSelection.AllForIdentification ->
            if (selection.read == ReadKind.Balance) RequestKind.Balance else RequestKind.Transactions
        is BankAccountSelection.Selected ->
            if (selection.bankAccounts.all { it.read == ReadKind.Balance }) RequestKind.Balance else RequestKind.Transactions
    }
}

/**
 * A fake File Pre-processor with invented declarations (UC-002). A test fills [answer] with what it converts a file to;
 * one that fills nothing fails when a file is converted. Every file it was given is kept for assertions.
 */
class FakeFilePreprocessor : slussen.pluginapi.fileformat.FilePreprocessor {
    override val profile: slussen.pluginapi.fileformat.FileFormatProfile =
        slussen.pluginapi.fileformat.FileFormatProfile(name = "Harbor Health statement", sourceKey = "example-format")

    /** What [convert] answers for the file it is given. */
    var answer: (ByteArray) -> slussen.pluginapi.fileformat.ConversionResult = { error("No conversion scripted (UC-002).") }

    val files = mutableListOf<ByteArray>()

    override fun convert(file: ByteArray): slussen.pluginapi.fileformat.ConversionResult {
        files += file
        return answer(file)
    }
}
