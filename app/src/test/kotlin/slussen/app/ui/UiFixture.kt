package slussen.app.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import slussen.core.port.StartKind
import slussen.core.port.UnreadablePart
import slussen.testing.TestSlice
import java.time.ZoneId

/**
 * The slice on the fakes of `:testing`, as the screens see it, in an invented device time zone, with an invented version
 * of the app (ADR-005 §4).
 */
class UiFixture(
    startKind: StartKind = StartKind.Normal,
    unreadableParts: List<UnreadablePart> = emptyList(),
    appVersion: AppVersion = AppVersion.of(packageName = "slussen.app", versionName = "9.8.7"),
    /** The Import Identifiers the slice computes; a test passes a test-only digest to plant a collision (ADR-008 §5). */
    identify: (slussen.core.identity.ImportIdentifierInput) -> String = slussen.core.identity.ImportIdentifierProtocol::importIdentifier,
    /** The declarations of the fake Budget App; a test of a capability gives its own (UC-006 BR-015, BR-016). */
    budgetAppProfile: slussen.pluginapi.budgetapp.BudgetAppProfile = slussen.testing.FakeBudgetApp.PROFILE,
) {
    val slice = TestSlice(startKind, unreadableParts, identify, budgetAppProfile = budgetAppProfile)
    val zone: ZoneId = ZoneId.of("Europe/Stockholm")

    /** The device's periodic work of the Fetch Schedule, replaced for the JVM (UC-001 BR-013). */
    val scheduleWork = slussen.app.schedule.FakeFetchScheduleWork(slice.clock)

    /** What each restart of the process for Start Over was handed (UC-010 A12, ADR-002 §3 O-17 step 3). */
    val restarted = mutableListOf<slussen.core.settings.StartOverResult>()

    /** Makes the restart for Start Over fail, as an app that cannot be started again would. */
    var restartFails: Boolean = false

    /** UC-008 BR-006 (G-45): the Budget Accounts the Budget App's latest list lacked, as a test plants them. */
    val notListed = mutableSetOf<Long>()

    /** What reading the Budget Accounts not listed throws, when a test plants it (ADR-002 §8 step 4). */
    var notListedFailure: Throwable? = null

    /** Whether the device allows Slussen's notifications (UC-001 BR-014); a test switches it. */
    var notificationsAllowed: Boolean = true

    /** What the device's clipboard holds (UC-015), and whether it takes a text (A4). */
    var clipboard: String? = null
    var clipboardTakes: Boolean = true

    val services = UiServices(
        credentials = slice.credentials,
        settingsOverview = slice.settingsOverview,
        connect = slice.connect,
        providerSettings = slice.providerSettings,
        generalSettings = slice.generalSettings,
        descriptionLists = slice.descriptionLists,
        journalControl = slice.journalControl,
        journalExport = slice.journalExport,
        mappings = slice.mappings,
        status = slice.status,
        bankAccountTransactions = slice.bankAccountTransactions,
        transfers = slice.budgetTransfers,
        fetch = slice.fetch,
        fileImport = slice.fileImport,
        review = slice.review,
        transferDecisions = slice.transferDecisions,
        comparison = slice.comparison,
        formats = Formats(zone),
        clock = slice.clock,
        appVersion = appVersion,
        running = slice.coordinator.running,
        ended = slice.coordinator.ended,
        budgetAppName = slice.plugins.budgetApp.profile.name,
        fetchSchedule = slussen.app.schedule.FetchSchedule(scheduleWork) { slice.settings.current().scheduledFetchesPerDay },
        notificationsAllowed = { notificationsAllowed },
        bankConsents = slice.bankConsents,
        consentProviders = slice.plugins.dataProviders.filter { it.stored.needsBankConsent }
            .map { slussen.app.ui.consent.ConsentProvider(it.key, it.stored.name) },
        startOver = slice.startOver,
        processScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        firstUploadMatching = slice.startFirstUploadMatching,
        uploads = slice.uploads,
        bankAccountsNotListed = {
            notListedFailure?.let { throw it }
            val lacked = slice.comparisonNotices.budgetAccountsNotListed() + notListed
            slice.connectionStore.bankAccounts().filter { it.mapping?.budgetAccountId in lacked }.map { it.id }.toSet()
        },
        budgetAppRefusesReusedImportIdentifier = slice.plugins.budgetApp.profile.refusesReusedImportIdentifier,
        budgetAppLinksTransfers = slice.plugins.budgetApp.profile.supportsLinkedTransfers,
        copyText = { text -> clipboardTakes.also { if (it) clipboard = text } },
        restartForStartOver = { result ->
            if (restartFails) error("invented: the app could not be started again")
            restarted += result
            kotlinx.coroutines.awaitCancellation()
        },
    )
}

/** Runs every coroutine of `viewModelScope` at once on the test thread. */
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherExtension : BeforeEachCallback, AfterEachCallback {
    override fun beforeEach(context: ExtensionContext) = Dispatchers.setMain(UnconfinedTestDispatcher())

    override fun afterEach(context: ExtensionContext) = Dispatchers.resetMain()
}
