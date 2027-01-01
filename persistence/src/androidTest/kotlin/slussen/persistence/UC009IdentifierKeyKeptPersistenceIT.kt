package slussen.persistence

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import slussen.core.identity.IdentifierKey
import slussen.core.identity.IdentifierKeys
import slussen.core.port.AddOutcome
import slussen.core.port.BankAccountType
import slussen.core.port.BankChoice
import slussen.core.port.BudgetAccountToStore
import slussen.core.port.BudgetToServe
import slussen.core.port.CoordinatorMode
import slussen.core.port.DataProviderRegistration
import slussen.core.port.IdentificationStored
import slussen.core.port.MappingStored
import slussen.core.port.NewBankAccount
import slussen.core.port.NewIdentification
import slussen.core.port.OtherSideKind
import slussen.core.port.OtherSideStored
import slussen.persistence.main.CoordinatorStateEntity
import slussen.persistence.main.SlussenDatabase
import slussen.pluginapi.provider.RequestLimitDeclaration
import slussen.pluginapi.testfixtures.UseCase
import slussen.pluginapi.value.Amount
import slussen.pluginapi.value.CurrencyCode
import java.time.Instant
import java.time.LocalDate

/**
 * The identifier key on the platform's SQLite (S-B-100, S-B-101; ADR-008 §2a; the operator's condition of 2026-12-10):
 * O-15 stores it as it adds a Bank Account, a key another Bank Account holds replaced by the `G:` form, and no storage
 * operation of UC-009 (O-13) ever writes it again: identifying again, a move, a removal and a new Account Mapping,
 * retiring and restoring, a new name, Start Date, type and Bank, Funded By or Transfer Partner. Each is checked on the
 * column itself. Invented data only (C-005).
 */
@DisplayName("UC-009: the identifier key is never written again, on the device")
class UC009IdentifierKeyKeptPersistenceIT {
    private val usd = CurrencyCode("USD")
    private val now = Instant.parse("2026-10-15T12:00:00Z")
    private lateinit var main: SlussenDatabase
    private lateinit var connections: RoomConnectionStore

    @BeforeEach
    fun open() {
        DeviceFiles.wipe()
        main = SlussenDatabases.openMain(DeviceFiles.context)
        connections = RoomConnectionStore(main.connections())
    }

    @AfterEach
    fun close() = main.close()

    private val household = listOf(
        BudgetToServe(
            "budget-household", "Household", usd,
            listOf(
                BudgetAccountToStore("ba-checking", "Checking", Amount(4_140_050)),
                BudgetAccountToStore("ba-reserve", "Reserve Savings", Amount(12_000_000)),
                BudgetAccountToStore("ba-travel", "Travel Card", Amount(-90_000)),
            ),
        ),
    )

    private fun newBankAccount(generatedIdentifier: String, name: String, budgetAccountId: Long, dataProviderId: Long, reference: String, fingerprint: String) = NewBankAccount(
        generatedIdentifier = generatedIdentifier,
        bank = BankChoice.Named("Kestrel Bank"),
        providerBankId = null,
        dataProviderId = dataProviderId,
        fileFormatId = null,
        balanceDataProviderId = null,
        balanceProviderReference = null,
        name = name,
        currency = usd,
        type = BankAccountType.Checking,
        providerReference = reference,
        bankAccountFingerprint = fingerprint,
        identifiedAt = now,
        startDate = null,
        budgetAccountId = budgetAccountId,
        importIdentifierKey = IdentifierKeys.keyOf(fingerprint, "example-feeds", reference, null, null, generatedIdentifier),
    )

    /** The column itself, as SQLite holds it. */
    private fun keyColumn(bankAccountId: Long): String? =
        main.openHelper.readableDatabase.query("SELECT import_identifier_key FROM bank_account WHERE id = $bankAccountId").use { cursor ->
            check(cursor.moveToFirst())
            if (cursor.isNull(0)) null else cursor.getString(0)
        }

    @Test
    @UseCase(id = "UC-009", scenario = "A6: Identify a Bank Account Again", businessRules = ["BR-005", "BR-006", "BR-007"], requirements = ["NFR-020"])
    @DisplayName("O-15 stores the key the core derived, and the G: form for a key another Bank Account holds; then no storage operation of UC-009 writes it again: identifying again, a move, a removal, a new Account Mapping, retiring, restoring, a new name, Start Date, type and Bank, and a Transfer Partner each leave the column as it was")
    fun theKeyIsWrittenOnlyAsTheBankAccountIsAdded() = runBlocking {
        main.coordinator().insert(
            CoordinatorStateEntity(
                mode = RoomCoordinatorStore.textOf(CoordinatorMode.Normal), uploadPlanId = null, stateVersion = 0, scheduledFetchDeferred = false, comparisonPending = false,
            ),
        )
        val feeds = RoomPluginRegistryStore(main.registry()).reconcile(
            listOf(DataProviderRegistration("Kestrel Feeds", "example-feeds", true, false, 60, RequestLimitDeclaration.Published(20, "an invented source"))),
            emptyList(),
        ).dataProviders.single().id
        connections.serveBudgets(household, setOf("budget-household"), now)
        val accounts = connections.budgets().single().budgetAccounts.associate { it.name to it.id }
        val checking = (connections.addBankAccount(newBankAccount("6f1c2a4e-0b7d-4c1e-9a55-2f8e3b1c0d4a", "Kestrel Checking", accounts.getValue("Checking"), feeds, "acct-4410", "fp-4410")) as AddOutcome.Added).bankAccountId
        val twin = (connections.addBankAccount(newBankAccount("b2a4e6c8-1d3f-4a5b-9c7e-0f1a2b3c4d5e", "Reserve Saver", accounts.getValue("Reserve Savings"), feeds, "acct-7731", "fp-4410")) as AddOutcome.Added).bankAccountId
        val key = "N:fp-4410"
        assertEquals(key, keyColumn(checking))
        assertEquals("G:b2a4e6c8-1d3f-4a5b-9c7e-0f1a2b3c4d5e", keyColumn(twin), "a key another Bank Account holds is replaced by the G: form")
        assertEquals(IdentifierKey(key), connections.bankAccounts().single { it.id == checking }.importIdentifierKey)
        val mappings = RoomMappingStore(main.connections())
        val bank = connections.bankNamed("Kestrel Bank").id

        assertEquals(IdentificationStored.Stored, mappings.identify(checking, NewIdentification("acct-5512", "fp-5512", bank, now.plusSeconds(60)), confirmed = null))
        assertEquals("acct-5512", connections.bankAccounts().single { it.id == checking }.providerReference)
        assertEquals(key, keyColumn(checking), "identified again")
        assertEquals(MappingStored.Stored, mappings.move(checking, accounts.getValue("Travel Card"), confirmed = null))
        assertEquals(key, keyColumn(checking), "moved")
        assertEquals(MappingStored.Stored, mappings.remove(checking, confirmed = null))
        assertEquals(key, keyColumn(checking), "its Account Mapping removed")
        assertEquals(MappingStored.Stored, mappings.mapAgain(checking, accounts.getValue("Checking")))
        assertEquals(key, keyColumn(checking), "mapped again")
        assertTrue(mappings.setRetired(checking, true))
        assertEquals(key, keyColumn(checking), "retired")
        assertTrue(mappings.setRetired(checking, false))
        assertEquals(key, keyColumn(checking), "restored")
        assertTrue(mappings.rename(checking, "Everyday Checking"))
        assertTrue(mappings.setStartDate(checking, LocalDate.of(2026, 9, 1)))
        mappings.changeTypeAndBank(checking, BankAccountType.Savings, BankChoice.Named("Kestrel Savings Bank"), clearFundedBy = false, clearTransferPartner = false)
        assertEquals(OtherSideStored.Stored, mappings.setOtherSide(checking, OtherSideKind.TransferPartner, accounts.getValue("Reserve Savings")))
        assertEquals(key, keyColumn(checking), "renamed, its Start Date, type, Bank and Transfer Partner set")
        assertEquals("G:b2a4e6c8-1d3f-4a5b-9c7e-0f1a2b3c4d5e", keyColumn(twin))
    }
}
