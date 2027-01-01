package slussen.core.identity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.identity.VersionTwoRewrite.BankAccountRecord
import slussen.core.identity.VersionTwoRewrite.BankTransactionRecord
import slussen.core.identity.VersionTwoRewrite.Outcome
import slussen.core.identity.VersionTwoRewrite.RefusalReason
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import java.time.LocalDate

/**
 * What the Migration to `slussen.db` version 7 writes (ADR-002 §7, ADR-008 §2a; S-B-101), decided from the stored rows:
 * every Bank Account its key in the order of its `id`, every stored Import Identifier recomputed under version 2, all or
 * nothing, only while no Sent Record exists and no two transactions of one Bank Account would share a new identifier.
 */
@DisplayName("ADR-008 §2a, ADR-002 §7: the rewrite of the Migration to slussen.db version 7")
class VersionTwoRewriteTest {
    private val fingerprint = "29d5a3b7f6d00fc97d723b5f01a88085c179c9a3ef2d27e37486253ccbc081fb"
    private val oct12 = LocalDate.of(2026, 10, 12)

    private val checking = BankAccountRecord(1, "00000000-0000-4000-8000-000000000001", fingerprint, "example-feeds", "acct-4410", "example-feeds", null, null)
    private val reserve = BankAccountRecord(2, "00000000-0000-4000-8000-000000000002", null, "example-feeds", "acct-7731", "example-feeds", null, null)
    private val hsa = BankAccountRecord(3, "00000000-0000-4000-8000-000000000003", null, null, null, "example-hsa", null, null)

    private fun withReference(id: Long, bankAccountId: Long, reference: String) =
        BankTransactionRecord(id, bankAccountId, reference, oct12, Amount(-42500), "Corner Grocer", null, 1, "SLS1-planted$id")

    private fun withoutReference(id: Long, bankAccountId: Long, payee: String?, occurrence: Int = 1) =
        BankTransactionRecord(id, bankAccountId, null, oct12, Amount(-1500), payee, null, occurrence, "SLS1-planted$id")

    private fun r(key: IdentifierKey, sourceKey: String, reference: String) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithStableReference(key, sourceKey, reference))

    private fun f(key: IdentifierKey, sourceKey: String, payee: String?, occurrence: Int) =
        ImportIdentifierProtocol.importIdentifier(ImportIdentifierInput.WithoutStableReference(key, sourceKey, oct12, Amount(-1500), payee, null, occurrence))

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"], requirements = ["NFR-020"])
    @DisplayName("S-B-101: with no Sent Record, every Bank Account gets its key from its own stored data and every Bank Transaction its version 2 Import Identifier, recomputed from its row")
    fun everyBankAccountGetsItsKeyAndEveryIdentifierIsRewritten() {
        val rows = listOf(withReference(10, 1, "TX-1"), withoutReference(11, 3, "INTEREST EARNED"), withoutReference(12, 3, "INTEREST EARNED", occurrence = 2), withReference(13, 2, "TX-1"))

        val outcome = VersionTwoRewrite.plan(sentRecordExists = false, bankAccounts = listOf(hsa, checking, reserve), bankTransactions = rows)

        val n = IdentifierKey("N:$fingerprint")
        val p = IdentifierKey("P:13:example-feeds9:acct-7731")
        val g = IdentifierKey("G:00000000-0000-4000-8000-000000000003")
        assertEquals(Outcome.Rewrite(mapOf(1L to n, 2L to p, 3L to g), mapOf(10L to r(n, "example-feeds", "TX-1"), 11L to f(g, "example-hsa", "INTEREST EARNED", 1), 12L to f(g, "example-hsa", "INTEREST EARNED", 2), 13L to r(p, "example-feeds", "TX-1"))), outcome)
        assertEquals(listOf(1L, 2L, 3L), (outcome as Outcome.Rewrite).keys.keys.toList(), "given in the order of the Bank Accounts' id")
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("ADR-008 §2a: of two Bank Accounts that would share a key, the older one by its id keeps it and the newer one gets the G: form")
    fun theOlderKeepsAKeyTwoWouldShare() {
        val twin = BankAccountRecord(7, "00000000-0000-4000-8000-000000000007", fingerprint, "example-feeds", "acct-0007", "example-feeds", null, null)

        val outcome = VersionTwoRewrite.plan(false, listOf(twin, checking), emptyList()) as Outcome.Rewrite

        assertEquals(IdentifierKey("N:$fingerprint"), outcome.keys[1L])
        assertEquals(IdentifierKey("G:00000000-0000-4000-8000-000000000007"), outcome.keys[7L])
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("ADR-008 §2a (the review of G-47): a Bank Account of a File Format with its balance from a Data Provider gets B: with that Data Provider's Source Key and its balance reference, as O-15 gives it; a second one of the same File Format with the same balance gets its G: form")
    fun aFileFormatWithABalanceGetsTheBKey() {
        val saver = BankAccountRecord(4, "00000000-0000-4000-8000-000000000004", null, null, null, "example-hsa", "example-feeds", "acct-7731")
        val second = BankAccountRecord(5, "00000000-0000-4000-8000-000000000005", null, null, null, "example-hsa", "example-feeds", "acct-7731")

        val outcome = VersionTwoRewrite.plan(false, listOf(second, saver), emptyList()) as Outcome.Rewrite

        assertEquals(IdentifierKey("B:13:example-feeds9:acct-7731"), outcome.keys[4L])
        assertEquals(IdentifierKey("G:00000000-0000-4000-8000-000000000005"), outcome.keys[5L])
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("ADR-008 §2a (the review of G-47): a key is replaced only when a Bank Account of the same Source holds it; the same text held in another Source changes nothing, whatever the order")
    fun aKeyOfAnotherSourceIsNotReplaced() {
        val wren = BankAccountRecord(8, "00000000-0000-4000-8000-000000000008", fingerprint, "example-wren", "acct-0008", "example-wren", null, null)

        val outcome = VersionTwoRewrite.plan(false, listOf(checking, wren), emptyList()) as Outcome.Rewrite

        assertEquals(IdentifierKey("N:$fingerprint"), outcome.keys[1L])
        assertEquals(IdentifierKey("N:$fingerprint"), outcome.keys[8L])
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("S-B-101: once any Sent Record exists, Import Identifiers have been sent and are permanent: no key is given and nothing is rewritten")
    fun aSentRecordRefusesTheRewrite() {
        assertEquals(
            Outcome.Refused(RefusalReason.SentRecordExists),
            VersionTwoRewrite.plan(sentRecordExists = true, bankAccounts = listOf(checking), bankTransactions = listOf(withReference(10, 1, "TX-1"))),
        )
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"], requirements = ["NFR-020"])
    @DisplayName("S-B-101: when two transactions of one Bank Account would share a new Import Identifier, nothing is given or rewritten; the same identifier in two Bank Accounts is no collision")
    fun aCollisionRefusesTheRewrite() {
        val absentPayee = withoutReference(11, 3, null)
        val emptyPayee = withoutReference(12, 3, "")
        val zeros: (ImportIdentifierInput) -> String = { ImportIdentifierProtocol.importIdentifier(it) { ByteArray(32) } }

        assertEquals(Outcome.Refused(RefusalReason.IdentifiersWouldCollide), VersionTwoRewrite.plan(false, listOf(hsa), listOf(absentPayee, emptyPayee)))
        assertEquals(
            Outcome.Refused(RefusalReason.IdentifiersWouldCollide),
            VersionTwoRewrite.plan(false, listOf(checking), listOf(withReference(10, 1, "TX-1"), withReference(11, 1, "TX-2")), identify = zeros),
        )
        assertInstanceOf(Outcome.Rewrite::class.java, VersionTwoRewrite.plan(false, listOf(checking, reserve), listOf(withReference(10, 1, "TX-1"), withReference(11, 2, "TX-1")), identify = zeros))
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("S-B-101: a new Import Identifier that another stored transaction of the Bank Account still holds is refused too, so the rewrite never meets the unique index half way")
    fun aNewIdentifierStillHeldRefusesTheRewrite() {
        val key = IdentifierKey("N:$fingerprint")
        val holder = withReference(11, 1, "TX-2").copy(importIdentifier = r(key, "example-feeds", "TX-1"))

        assertEquals(Outcome.Refused(RefusalReason.IdentifiersWouldCollide), VersionTwoRewrite.plan(false, listOf(checking), listOf(withReference(10, 1, "TX-1"), holder)))
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("S-B-101: a row whose Import Identifier cannot be recomputed (no Source Key, no stored Bank Account, a Stable Reference that is not well-formed Unicode) refuses the whole rewrite, never a part of it")
    fun aRecordThatCannotBeRecomputedRefusesTheRewrite() {
        val noSource = hsa.copy(transactionSourceKey = null)

        assertEquals(Outcome.Refused(RefusalReason.NotRecomputable), VersionTwoRewrite.plan(false, listOf(noSource), listOf(withoutReference(11, 3, "FEE"))))
        assertEquals(Outcome.Refused(RefusalReason.NotRecomputable), VersionTwoRewrite.plan(false, listOf(checking), listOf(withReference(10, 9, "TX-1"))))
        assertEquals(Outcome.Refused(RefusalReason.NotRecomputable), VersionTwoRewrite.plan(false, listOf(checking), listOf(withReference(10, 1, "TX-\uD83E"))))
    }

    @Test
    @UseCase(id = "UC-003", businessRules = ["BR-002"])
    @DisplayName("S-B-101: a database without Bank Accounts or Bank Transactions migrates to nothing to write")
    fun nothingStoredIsNothingToWrite() {
        assertEquals(Outcome.Rewrite(emptyMap(), emptyMap()), VersionTwoRewrite.plan(false, emptyList(), emptyList()))
    }
}
