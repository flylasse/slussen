package slussen.persistence

import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.StoredPart
import slussen.pluginapi.testfixtures.UseCase
import java.lang.reflect.Proxy

/**
 * ADR-002 §8 step 4 (S-B-110): `device.db` or `journal.db` found unreadable while running stops its writes at once: the
 * database open in the process is switched to `PRAGMA query_only`, as is one opened later, so that each write is refused
 * as an ordinary failure to store while its reads go on. Only the part found is stopped.
 */
class UC008StoppedPartsTest {
    private val device = StoredPart.CredentialsConsentsAndOfferedBankAccounts
    private val journal = StoredPart.DecisionJournal

    @BeforeEach
    @AfterEach
    fun freshProcess() = StoppedParts.forgetForTests()

    /** A database that notes every statement it is given. */
    private fun database(statements: MutableList<String>): SupportSQLiteDatabase =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, arguments ->
            if (method.name == "execSQL") statements += arguments!![0] as String
            null
        } as SupportSQLiteDatabase

    @Test
    @UseCase(id = "UC-008", scenario = "A1: Stored Data Cannot Be Read", requirements = ["NFR-005"])
    @DisplayName("S-B-110: stopping a part switches its open database to query_only at once, and one that opens later as it opens; another part is left writing")
    fun aStoppedPartRefusesWrites() {
        val deviceStatements = mutableListOf<String>()
        val journalStatements = mutableListOf<String>()
        StoppedParts.opened(device) { database(deviceStatements) }
        StoppedParts.opened(journal) { database(journalStatements) }

        StoppedParts.stop(device)

        assertEquals(listOf("PRAGMA query_only = 1"), deviceStatements)
        assertEquals(emptyList<String>(), journalStatements)
        assertTrue(StoppedParts.isStopped(device))
        assertFalse(StoppedParts.isStopped(journal))
        val reopened = mutableListOf<String>()
        StoppedParts.onOpen(device, database(reopened))
        StoppedParts.onOpen(journal, database(journalStatements))
        assertEquals(listOf("PRAGMA query_only = 1"), reopened)
        assertEquals(emptyList<String>(), journalStatements)
    }
}
