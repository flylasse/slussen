package slussen.core.identity

import slussen.pluginapi.value.Amount
import java.time.LocalDate

/**
 * What the Migration to `slussen.db` version 7 writes (ADR-002 §7, ADR-008 §2a, §4; S-B-101), decided from the rows it
 * reads, all or nothing: every Bank Account its identifier key, in the order of its `id`, from its own stored data, and
 * every stored Import Identifier recomputed from its row under version 2, only while no Sent Record exists and no two
 * Bank Transactions of one Bank Account would get the same new one. Otherwise nothing is given or rewritten and every
 * Bank Account stays on version 1 (UC-008 BR-006 then blocks it). Pure: the Migration applies it to what it reads inside
 * its own transaction and writes only what it returns.
 */
object VersionTwoRewrite {
    /** One `bank_account` row as the Migration reads it, with the Source Keys its key and its Import Identifiers need. */
    data class BankAccountRecord(
        val id: Long,
        val generatedIdentifier: String,
        val bankAccountFingerprint: String?,
        /** The Source Key of its Data Provider (`data_provider_id`), null for a Bank Account of a File Format. */
        val dataProviderSourceKey: String?,
        val providerReference: String?,
        /** The Source Key its Import Identifiers carry: that of its Data Provider or of its File Format (ADR-008 §2). */
        val transactionSourceKey: String?,
        /** For a Bank Account of a File Format with its balance from a Data Provider: that Data Provider's Source Key. */
        val balanceSourceKey: String?,
        val balanceProviderReference: String?,
    ) {
        /** Its Source, within which no two Bank Accounts share a key (ADR-008 §2a): its Data Provider, or its File Format. */
        val source: String get() = dataProviderSourceKey?.let { "provider:$it" } ?: "format:$transactionSourceKey"

        /** Shows neither the fingerprint nor a reference, the key's material (ADR-008 §2a). */
        override fun toString(): String = "BankAccountRecord(id=$id)"
    }

    /** One `bank_transaction` row as the Migration reads it. */
    data class BankTransactionRecord(
        val id: Long,
        val bankAccountId: Long,
        val stableReference: String?,
        val bookedDate: LocalDate,
        val amount: Amount,
        val payee: String?,
        val memo: String?,
        val occurrenceNumber: Int,
        val importIdentifier: String,
    )

    /** Why the Migration gives no key and rewrites nothing. */
    enum class RefusalReason {
        /** A Sent Record exists: Import Identifiers have been sent and are permanent (ADR-008 §2a). */
        SentRecordExists,

        /** Two Bank Transactions of one Bank Account would share a new Import Identifier (ADR-002 §7). */
        IdentifiersWouldCollide,

        /** A row's Import Identifier cannot be recomputed from what is stored; nothing is guessed (ADR-008 §4). */
        NotRecomputable,
    }

    sealed interface Outcome {
        /** The key of every Bank Account by its id, in the order of the ids, and the new Import Identifier of every Bank Transaction by its id. */
        data class Rewrite(val keys: Map<Long, IdentifierKey>, val importIdentifiers: Map<Long, String>) : Outcome

        /** Nothing is given or rewritten. */
        data class Refused(val reason: RefusalReason) : Outcome
    }

    // UC-003 BR-002: Import Identifiers once sent are permanent: the stored ones are rewritten to version 2 with their Bank Account's identifier key only while no Sent Record exists, all or nothing.
    /**
     * The rewrite for [bankAccounts] and [bankTransactions] as stored, or why there is none. [identify] is the protocol's
     * one function; a test passes one with a test-only digest to plant a collision (ADR-008 §5).
     */
    fun plan(
        sentRecordExists: Boolean,
        bankAccounts: List<BankAccountRecord>,
        bankTransactions: List<BankTransactionRecord>,
        identify: (ImportIdentifierInput) -> String = ImportIdentifierProtocol::importIdentifier,
    ): Outcome {
        if (sentRecordExists) return Outcome.Refused(RefusalReason.SentRecordExists)
        // ADR-008 §2a: the keys are given in the order of the Bank Accounts' id, so that of two that would share one, the older keeps it.
        val keys = linkedMapOf<Long, IdentifierKey>()
        val accounts = bankAccounts.associateBy { it.id }
        bankAccounts.sortedBy { it.id }.forEach { account ->
            val candidate = IdentifierKeys.keyOf(
                account.bankAccountFingerprint, account.dataProviderSourceKey, account.providerReference,
                account.balanceSourceKey, account.balanceProviderReference, account.generatedIdentifier,
            )
            // ADR-008 §2a: only a Bank Account of the same Source holding the key replaces it.
            keys[account.id] = IdentifierKeys.unique(candidate, account.generatedIdentifier) { key ->
                keys.any { (id, held) -> held == key && accounts.getValue(id).source == account.source }
            }
        }
        val rewritten = linkedMapOf<Long, String>()
        bankTransactions.sortedBy { it.id }.forEach { row ->
            val account = accounts[row.bankAccountId] ?: return Outcome.Refused(RefusalReason.NotRecomputable)
            val sourceKey = account.transactionSourceKey ?: return Outcome.Refused(RefusalReason.NotRecomputable)
            val key = keys.getValue(account.id)
            val reference = row.stableReference
            if (reference != null && !ImportIdentifierProtocol.isEncodable(reference)) return Outcome.Refused(RefusalReason.NotRecomputable)
            if (reference == null && row.occurrenceNumber < 1) return Outcome.Refused(RefusalReason.NotRecomputable)
            val input = if (reference != null) {
                ImportIdentifierInput.WithStableReference(key, sourceKey, reference)
            } else {
                ImportIdentifierInput.WithoutStableReference(key, sourceKey, row.bookedDate, row.amount, row.payee, row.memo, row.occurrenceNumber)
            }
            rewritten[row.id] = identify(input)
        }
        // UC-003 BR-002: Within one Bank Account no two Bank Transactions share an Import Identifier: a rewrite that would give two the same one, or one a stored row of it still holds, is refused as a whole.
        val byAccount = bankTransactions.groupBy { it.bankAccountId }
        byAccount.values.forEach { rows ->
            val new = rows.map { rewritten.getValue(it.id) }
            if (new.toSet().size != new.size) return Outcome.Refused(RefusalReason.IdentifiersWouldCollide)
            val stored = rows.map { it.importIdentifier }.toSet()
            if (new.any { it in stored }) return Outcome.Refused(RefusalReason.IdentifiersWouldCollide)
        }
        return Outcome.Rewrite(keys, rewritten)
    }
}
