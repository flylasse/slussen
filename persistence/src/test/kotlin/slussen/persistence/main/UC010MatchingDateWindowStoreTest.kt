package slussen.persistence.main

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.port.NumberSetting
import slussen.core.port.OperatorSettings
import slussen.core.port.SettingChange
import slussen.core.port.SettingFollowUp
import slussen.core.port.SettingValue
import slussen.pluginapi.testfixtures.UseCase

/**
 * O-13's floor of the Matching Date Window in `slussen.db` on the JVM (UC-010 BR-012; S-B-113, S-B-116, proposed): the
 * body of [OperatorSettingsDao.store] run on a subclass of the DAO that keeps the one record in memory (the SQL and the
 * transaction are proven on a device in `UC010AdjustSettingsPersistenceIT`). The record holds the Operator's value or
 * none, and the storage operation never writes one below the floor the change carries, nor one without a floor. Invented
 * data only (C-005).
 */
@DisplayName("UC-010: Adjust Settings, the Matching Date Window's floor in the store on the JVM")
class UC010MatchingDateWindowStoreTest {
    /** The one `operator_settings` record and the `state_version` raises, in memory. */
    private class OneRecord : OperatorSettingsDao() {
        var record: OperatorSettingsEntity = OperatorSettings.DEFAULT.entity(1)
        var raises = 0

        override suspend fun current(): OperatorSettingsEntity = record
        override suspend fun count(): Int = 1
        override suspend fun insert(settings: OperatorSettingsEntity) = error("The one record exists.")
        override suspend fun update(settings: OperatorSettingsEntity): Int = 1.also { record = settings }
        override suspend fun raiseStateVersion() { raises++ }
        override suspend fun markComparisonPending() = Unit
        override suspend fun owePeriodReadOfEveryBudgetWithACursor() = Unit
        override suspend fun openFirstUploadMatchings(): Int = 0
        override suspend fun confirmedFirstUploadMatchings(): Int = 0
        override suspend fun insertFirstUploadMatching(check: FirstUploadMatchingEntity): Long = error("No First Upload Matching was confirmed.")
        override suspend fun deleteEveryReadState() = Unit
        override suspend fun compareOpenFirstUploadMatchingAgain() = Unit
        override suspend fun removeDeferredScheduledFetch() = Unit
        override suspend fun transferDescriptions(): List<TransferDescriptionEntity> = emptyList()
        override suspend fun deleteDescriptions(kind: String) = Unit
        override suspend fun insertDescriptions(entries: List<TransferDescriptionEntity>) = Unit
    }

    private fun window(days: Int, floor: Int?) =
        SettingChange(SettingValue.Number(NumberSetting.MatchingDateWindow, days), SettingFollowUp.PeriodReadOwed, matchingDateWindowFloor = floor)

    @Test
    @UseCase(id = "UC-010", scenario = "Main Success Scenario", businessRules = ["BR-012"])
    @DisplayName("BR-012: a new record holds no Matching Date Window; one below the floor the change carries, or one without a floor, is refused with nothing updated and state_version not raised; one at the floor is stored, and another setting is stored with the window as it was")
    fun theStoreNeverWritesAValueBelowTheFloor() = runTest {
        val dao = OneRecord()
        assertNull(dao.record.matchingDateWindowDays)

        val below = runCatching { dao.store(window(13, floor = 14)) }
        val noFloor = runCatching { dao.store(window(20, floor = null)) }

        assertTrue(below.exceptionOrNull() is IllegalStateException, "$below")
        assertTrue(noFloor.exceptionOrNull() is IllegalStateException, "$noFloor")
        assertEquals(OperatorSettings.DEFAULT.entity(1), dao.record)
        assertEquals(0, dao.raises)

        dao.store(window(14, floor = 14))
        dao.store(SettingChange(SettingValue.Number(NumberSetting.UploadWindow, 10), SettingFollowUp.StatusesAgain))

        assertEquals(OperatorSettings.DEFAULT.copy(matchingDateWindowDays = 14, uploadWindowDays = 10), dao.record.settings())
        assertEquals(2, dao.raises)
    }
}
