package slussen.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import slussen.app.ui.service.ConnectActions
import slussen.app.ui.service.PageSettingActions
import slussen.app.ui.service.ServicePageScreen
import slussen.app.ui.service.ServicePageViewModel
import slussen.testing.TestSlice
import java.time.ZoneId

/**
 * The slice on the fakes of `:testing` for the screen tests on a device or emulator, with invented data only, and an
 * invented version of the app unless a test gives the installed one.
 */
class ScreenFixture(
    appVersion: AppVersion = AppVersion.of(packageName = "slussen.app", versionName = "9.8.7"),
    startKind: slussen.core.port.StartKind = slussen.core.port.StartKind.Normal,
    unreadableParts: List<slussen.core.port.UnreadablePart> = emptyList(),
    /** UC-015 step 2: where a copied text goes; a test that copies gives its own. */
    copyText: (String) -> Boolean = { false },
) {
    val slice = TestSlice(startKind, unreadableParts)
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
        formats = Formats(ZoneId.of("Europe/Stockholm")),
        clock = slice.clock,
        appVersion = appVersion,
        running = slice.coordinator.running,
        ended = slice.coordinator.ended,
        budgetAppName = slice.plugins.budgetApp.profile.name,
        bankConsents = slice.bankConsents,
        consentProviders = slice.plugins.dataProviders.filter { it.stored.needsBankConsent }
            .map { slussen.app.ui.consent.ConsentProvider(it.key, it.stored.name) },
        firstUploadMatching = slice.startFirstUploadMatching,
        uploads = slice.uploads,
        copyText = copyText,
    )
}

/** Settings of [viewModel] with every action wired as `SlussenScreens` wires it; the entries open nothing. */
@Composable
fun Settings(viewModel: slussen.app.ui.settings.SettingsViewModel) {
    viewModel.state.collectAsState().value?.let {
        slussen.app.ui.settings.SettingsScreen(it, onEntry = {}, onAccountMappings = {}, onRecentFetches = {}, actions = viewModel.actions())
    }
}

/** The page of [viewModel] with every action wired as `SlussenScreens` wires it; Map does [onMap]. */
@Composable
fun ServicePage(viewModel: ServicePageViewModel, onMap: () -> Unit = {}) {
    viewModel.state.collectAsState().value?.let {
        ServicePageScreen(
            it, onBack = {}, onStartEntering = viewModel::startEntering, onCancelEntering = viewModel::cancelEntering,
            onSave = viewModel::save, onRequestRemoval = viewModel::requestRemoval, onCancelRemoval = viewModel::cancelRemoval,
            onConfirmRemoval = viewModel::confirmRemoval,
            connect = ConnectActions(
                onChooseBudgets = viewModel::chooseBudgets,
                onToggleBudget = viewModel::toggleBudget,
                onServeBudgets = viewModel::serveBudgets,
                onCancelChoosing = viewModel::cancelChoosing,
                onReceives = viewModel::setReceives,
                onSwitchImport = viewModel::switchImport,
                onUndo = viewModel::undo,
                onMap = onMap,
                onDismissSnack = viewModel::dismissSnack,
            ),
            onEditRequestLimit = viewModel::startEditingRequestLimit, onSaveRequestLimit = viewModel::saveRequestLimit,
            onResetRequestLimit = viewModel::resetRequestLimit, onCancelRequestLimit = viewModel::cancelRequestLimit,
            settings = PageSettingActions(
                onEditFetchCooldown = viewModel::startEditingFetchCooldown,
                onFetchCooldownValue = viewModel::editFetchCooldown,
                onSaveFetchCooldown = viewModel::saveFetchCooldown,
                onResetFetchCooldown = viewModel::resetFetchCooldown,
                onCancelFetchCooldown = viewModel::cancelFetchCooldown,
                onRequestLimitValue = viewModel::editRequestLimit,
            ),
            onFetch = viewModel::fetch, onConfirmFetch = viewModel::confirmFetch, onCancelFetch = viewModel::cancelFetch,
            onUploadAsCleared = viewModel::switchUploadAsCleared,
        )
    }
}

/** The Account Mappings of [viewModel] with every action wired as `SlussenScreens` wires them; a line of Not imported or Kept by hand opens [onService]. */
@Composable
fun AccountMappings(viewModel: slussen.app.ui.mappings.AccountMappingsViewModel, onService: (slussen.core.port.ServiceKey) -> Unit = {}) {
    viewModel.state.collectAsState().value?.let {
        slussen.app.ui.mappings.AccountMappingsScreen(
            it, onBack = {}, onMapAll = viewModel::mapAll, onMapOne = viewModel::mapOne, onService = onService,
            card = slussen.app.ui.mappings.cardActionsOf(viewModel), onOpenTypeAndBank = viewModel::openTypeAndBank,
            onSaveTypeAndBank = viewModel::saveTypeAndBank, onConfirmClearing = viewModel::confirmClearing,
            onCancelClearing = viewModel::cancelClearing, onCancelTypeAndBank = viewModel::cancelTypeAndBank,
            changes = slussen.app.ui.mappings.mappingChangeActionsOf(viewModel),
        )
    }
}
