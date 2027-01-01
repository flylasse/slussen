package slussen.persistence.main

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.FirstUploadMatchingCause
import slussen.core.port.OperatorSettings
import slussen.core.port.ReadPeriodAtStart
import slussen.pluginapi.testfixtures.UseCase
import java.time.Instant

/**
 * O-11's read period at a start in `slussen.db` on the JVM (UC-003 BR-016, UC-010 BR-012; S-B-113, S-B-116, amended):
 * the body of [PluginRegistryDao.reconcile] run on a subclass of the DAO that keeps the rows it reads and writes in
 * memory (the SQL and the transaction are proven on a device in `UC010AdjustSettingsPersistenceIT`). A Budget whose
 * stored read reached back less than the read period now asks for, or is not known to have, owes the period read; after
 * a confirmed First Upload Matching, with none open, one of the cause Read Period Lengthened opens instead. Invented data
 * only (C-005).
 */
@DisplayName("UC-003: Compare, the read period at a start in the store on the JVM")
class UC003ReadPeriodAtStartStoreTest {
    private val now: Instant = Instant.parse("2026-10-15T08:00:00Z")

    /** `budget_read_state` as budget id to the stored read period (null: none stored), with the rows a start writes. */
    private class Rows(val readPeriods: MutableMap<Long, Int?>, val confirmed: Int = 0, val open: Int = 0) : PluginRegistryDao() {
        val owed = mutableListOf<Long>()
        val opened = mutableListOf<FirstUploadMatchingEntity>()
        var deleted = false
        var comparedAgain = 0
        var raises = 0

        override suspend fun dataProviders(): List<DataProviderEntity> = emptyList()
        override suspend fun fileFormats(): List<FileFormatEntity> = emptyList()
        override suspend fun dataProviderBySourceKey(sourceKey: String): DataProviderEntity? = null
        override suspend fun fileFormatBySourceKey(sourceKey: String): FileFormatEntity? = null
        override suspend fun insert(dataProvider: DataProviderEntity): Long = error("This start registers no Data Provider.")
        override suspend fun update(dataProvider: DataProviderEntity) = Unit
        override suspend fun insert(fileFormat: FileFormatEntity): Long = error("This start registers no File Format.")
        override suspend fun update(fileFormat: FileFormatEntity) = Unit
        override suspend fun updateRequestLimit(id: Long, requests: Int): Int = 0
        override suspend fun updateFetchCooldown(id: Long, minutes: Int): Int = 0
        override suspend fun operatorSettings(): OperatorSettingsEntity = OperatorSettings.DEFAULT.entity(1)
        override suspend fun readsShorterThan(days: Int): List<Long> = readPeriods.filter { (_, period) -> period == null || period < days }.keys.sorted()
        override suspend fun owePeriodRead(budgetIds: List<Long>) { owed += budgetIds }
        override suspend fun openFirstUploadMatchings(): Int = open
        override suspend fun confirmedFirstUploadMatchings(): Int = confirmed
        override suspend fun insertFirstUploadMatching(check: FirstUploadMatchingEntity): Long = 1L.also { opened += check }
        override suspend fun deleteEveryReadState() { deleted = true }
        override suspend fun compareOpenFirstUploadMatchingAgain() { comparedAgain++ }
        override suspend fun raiseStateVersion() { raises++ }
    }

    private fun readBack(days: Int) = ReadPeriodAtStart({ days }, now)

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("BR-016 (S-B-116, amended): a Budget whose stored read period is shorter than the current one, or has none, owes the period read and state_version is raised; one that reached as far owes nothing, and a start with nothing shorter writes nothing")
    fun aShorterOrUnknownReadPeriodOwesTheRead() = runTest {
        val rows = Rows(mutableMapOf(1L to 70, 2L to null, 3L to 74))

        rows.reconcile(emptyList(), emptyList(), readBack(74))

        assertEquals(listOf(1L, 2L), rows.owed)
        assertEquals(1, rows.comparedAgain)
        assertEquals(1, rows.raises)
        assertEquals(emptyList<FirstUploadMatchingEntity>(), rows.opened)

        val same = Rows(mutableMapOf(1L to 74))
        same.reconcile(emptyList(), emptyList(), readBack(74))

        assertEquals(emptyList<Long>(), same.owed)
        assertEquals(0, same.raises)
    }

    @Test
    @UseCase(id = "UC-003", scenario = "Main Success Scenario", businessRules = ["BR-016"])
    @DisplayName("BR-016, UC-010 BR-012, step 5 (S-B-104): after a confirmed First Upload Matching, with none open, a longer read period at a start opens one of the cause Read Period Lengthened and deletes every read state; while one is open the read is owed instead")
    fun afterAConfirmedFirstUploadMatchingOneOpens() = runTest {
        val rows = Rows(mutableMapOf(1L to 70), confirmed = 1)

        rows.reconcile(emptyList(), emptyList(), readBack(74))

        assertEquals(listOf(FirstUploadMatchingEntity(cause = FirstUploadMatchingCause.ReadPeriodLengthened.text, openedAt = now, comparedAt = null, confirmedAt = null)), rows.opened)
        assertEquals(true, rows.deleted)
        assertEquals(emptyList<Long>(), rows.owed)
        assertEquals(1, rows.raises)

        val whileOpen = Rows(mutableMapOf(1L to 70), confirmed = 1, open = 1)
        whileOpen.reconcile(emptyList(), emptyList(), readBack(74))

        assertEquals(listOf(1L), whileOpen.owed)
        assertEquals(emptyList<FirstUploadMatchingEntity>(), whileOpen.opened)
    }
}
