package slussen.core.port

/**
 * `OPERATOR_SETTINGS` (entity model): the values the Operator can change inside the app, each with its default. Exactly
 * one record exists; it starts with every default ([OperatorSettings.DEFAULT]). The ranges are checked by the slice
 * that builds UC-010, which changes them.
 */
data class OperatorSettings(
    val uploadWindowDays: Int,
    val fileUploadWindowDays: Int,
    val fetchPeriodDays: Int,
    val defaultWaitHours: Int,
    val requestLimitWarningHours: Int,
    val requestTimeoutSeconds: Int,
    val uploadPlanMinutes: Int,
    val consentRequestMinutes: Int,
    val fetchHistorySize: Int,
    val scheduledFetchesPerDay: Int,
    val transferPairingDays: Int,
    val lonelyTransferGraceDays: Int,
    val outdatedBalanceHours: Int,
    val consentWarningDays: Int,
    val journalOn: Boolean,
    val journalSizeLimitMb: Int,
    val journalWarningPercent: Int,
    val backupWarningPercent: Int,
    val detailedLogging: Boolean,
    val uploadAsCleared: Boolean,
    /**
     * The Matching Date Window the Operator set, in days (UC-010 BR-012; S-B-113, S-B-116), or null while the Operator has
     * set none: then the value the Budget App's part declares applies. Never read directly by a rule: every rule that pairs
     * by date within it, and the read period of UC-003 BR-016, reads [matchingDateWindowOf] with the declared value.
     */
    val matchingDateWindowDays: Int? = null,
) {
    // UC-010 BR-012: The Matching Date Window is the value the Budget App's part declares by default and never below it; a lower one risks a double upload.
    /**
     * The Matching Date Window that applies: the Operator's value, or [declared] (`BudgetAppProfile.matchingDateWindowDays`)
     * while none is set, held between [declared] and the top of the setting's range, also when a value outside them is
     * read back from storage.
     */
    fun matchingDateWindowOf(declared: Int): Int =
        (matchingDateWindowDays ?: declared).coerceIn(declared, maxOf(declared, slussen.core.upload.BudgetAppCompositionCheck.MATCHING_DATE_WINDOW_MAX_DAYS))

    /** These settings with the Matching Date Window that applies under [declared] filled in, as Settings shows them. */
    fun withMatchingDateWindowOf(declared: Int): OperatorSettings = copy(matchingDateWindowDays = matchingDateWindowOf(declared))

    companion object {

        /**
         * Every default the entity model names for `OPERATOR_SETTINGS`; each is a number the Operator can change. Only a
         * new installation starts with it: a value already stored is never changed by a new default (fetch period 30
         * days since S-T-06, 60 before).
         */
        val DEFAULT: OperatorSettings = OperatorSettings(
            uploadWindowDays = 7,
            fileUploadWindowDays = 60,
            fetchPeriodDays = 30,
            defaultWaitHours = 8,
            requestLimitWarningHours = 24,
            requestTimeoutSeconds = 30,
            uploadPlanMinutes = 10,
            consentRequestMinutes = 15,
            fetchHistorySize = 60,
            scheduledFetchesPerDay = 2,
            transferPairingDays = 5,
            lonelyTransferGraceDays = 6,
            outdatedBalanceHours = 36,
            consentWarningDays = 7,
            journalOn = true,
            journalSizeLimitMb = 50,
            journalWarningPercent = 80,
            backupWarningPercent = 80,
            detailedLogging = false,
            uploadAsCleared = true,
            // UC-010 BR-001: by default none is set, so the value the Budget App's part declares applies.
            matchingDateWindowDays = null,
        )
    }
}

/**
 * A whole-number Operator Setting that applies to everything (UC-010 step 1, BR-001, BR-002), with the field of
 * `OPERATOR_SETTINGS` that holds it. The Decision Journal's size limit and warning threshold belong to the Decision
 * Journal's own control (UC-010 A2, A4, BR-003) and are not listed here.
 */
enum class NumberSetting(private val field: (OperatorSettings) -> Int, private val withValue: (OperatorSettings, Int) -> OperatorSettings) {
    UploadWindow({ it.uploadWindowDays }, { s, v -> s.copy(uploadWindowDays = v) }),
    FileUploadWindow({ it.fileUploadWindowDays }, { s, v -> s.copy(fileUploadWindowDays = v) }),
    /** Read only from settings filled in by [OperatorSettings.withMatchingDateWindowOf], as Settings shows them. */
    MatchingDateWindow({ checkNotNull(it.matchingDateWindowDays) { "The Matching Date Window that applies is filled in first." } }, { s, v -> s.copy(matchingDateWindowDays = v) }),
    FetchPeriod({ it.fetchPeriodDays }, { s, v -> s.copy(fetchPeriodDays = v) }),
    FetchSchedule({ it.scheduledFetchesPerDay }, { s, v -> s.copy(scheduledFetchesPerDay = v) }),
    DefaultWait({ it.defaultWaitHours }, { s, v -> s.copy(defaultWaitHours = v) }),
    RequestLimitWarningPause({ it.requestLimitWarningHours }, { s, v -> s.copy(requestLimitWarningHours = v) }),
    RequestTimeout({ it.requestTimeoutSeconds }, { s, v -> s.copy(requestTimeoutSeconds = v) }),
    UploadPlanLifetime({ it.uploadPlanMinutes }, { s, v -> s.copy(uploadPlanMinutes = v) }),
    ConsentRequestLifetime({ it.consentRequestMinutes }, { s, v -> s.copy(consentRequestMinutes = v) }),
    RecentFetchesKept({ it.fetchHistorySize }, { s, v -> s.copy(fetchHistorySize = v) }),
    TransferPairingDays({ it.transferPairingDays }, { s, v -> s.copy(transferPairingDays = v) }),
    LonelyTransferGracePeriod({ it.lonelyTransferGraceDays }, { s, v -> s.copy(lonelyTransferGraceDays = v) }),
    OutdatedBalanceLimit({ it.outdatedBalanceHours }, { s, v -> s.copy(outdatedBalanceHours = v) }),
    ConsentWarningLeadTime({ it.consentWarningDays }, { s, v -> s.copy(consentWarningDays = v) }),
    BackupWarningThreshold({ it.backupWarningPercent }, { s, v -> s.copy(backupWarningPercent = v) }),
    ;

    /** The value of this Operator Setting in [settings]. */
    fun valueIn(settings: OperatorSettings): Int = field(settings)

    /** [settings] with this Operator Setting at [value] and every other one as it is. */
    fun appliedTo(settings: OperatorSettings, value: Int): OperatorSettings = withValue(settings, value)
}

/**
 * An Operator Setting that is on or off (UC-010 A5, A9). Switching the Decision Journal on or off belongs to the Decision
 * Journal's own control (UC-010 postconditions, BR-003) and is not listed here.
 */
enum class SwitchSetting(private val field: (OperatorSettings) -> Boolean, private val withValue: (OperatorSettings, Boolean) -> OperatorSettings) {
    DetailedLogging({ it.detailedLogging }, { s, v -> s.copy(detailedLogging = v) }),
    UploadAsCleared({ it.uploadAsCleared }, { s, v -> s.copy(uploadAsCleared = v) }),
    ;

    fun valueIn(settings: OperatorSettings): Boolean = field(settings)

    fun appliedTo(settings: OperatorSettings, on: Boolean): OperatorSettings = withValue(settings, on)
}

/** The new value of one Operator Setting. */
sealed interface SettingValue {
    /** [settings] with this value and every other Operator Setting as it is. */
    fun appliedTo(settings: OperatorSettings): OperatorSettings

    data class Number(val setting: NumberSetting, val value: Int) : SettingValue {
        override fun appliedTo(settings: OperatorSettings): OperatorSettings = setting.appliedTo(settings, value)
    }

    data class Switch(val setting: SwitchSetting, val on: Boolean) : SettingValue {
        override fun appliedTo(settings: OperatorSettings): OperatorSettings = setting.appliedTo(settings, on)
    }

    /** The Decision Journal switched on or off (`OPERATOR_SETTINGS.journal_on`; UC-010 postconditions). */
    data class JournalOn(val on: Boolean) : SettingValue {
        override fun appliedTo(settings: OperatorSettings): OperatorSettings = settings.copy(journalOn = on)
    }

    /** The Decision Journal's size limit in MB (`OPERATOR_SETTINGS.journal_size_limit_mb`; UC-010 A2, BR-003). */
    data class JournalSizeLimit(val megabytes: Int) : SettingValue {
        override fun appliedTo(settings: OperatorSettings): OperatorSettings = settings.copy(journalSizeLimitMb = megabytes)
    }

    /** The Decision Journal's warning threshold in percent of its size limit (`OPERATOR_SETTINGS.journal_warning_percent`; UC-010 A4). */
    data class JournalWarningThreshold(val percent: Int) : SettingValue {
        override fun appliedTo(settings: OperatorSettings): OperatorSettings = settings.copy(journalWarningPercent = percent)
    }
}

/**
 * What the storage operation of a changed Operator Setting writes with it, in its own transaction (ADR-002 §3 O-13,
 * ADR-007 §3a); the core decides which ([slussen.core.settings.SettingRules]).
 */
enum class SettingFollowUp {
    /** No Transaction Status depends on the setting, and the read period is not longer: only the value is stored. */
    None,

    /** UC-010 step 5: `coordinator_state.comparison_pending` is set, so that the statuses are given again from stored data. */
    StatusesAgain,

    /**
     * UC-003 BR-016, UC-010 step 5: the read period is longer, so `budget_read_state.period_read_owed` is set for every
     * served Budget that has a `change_cursor`, on its existing row only, and no `comparison_pending` of its own; while a
     * First Upload Matching is open on every Budget with one, whose `compared_at` is cleared; while none is open and one
     * was confirmed, a First Upload Matching of the cause Read Period Lengthened opens instead, with every
     * `budget_read_state` row deleted (S-B-104).
     */
    PeriodReadOwed,
}

/**
 * One changed Operator Setting with what its storage operation writes with it, changed at [at]: the time a First Upload
 * Matching that a longer read period opens is opened at (UC-010 step 5, S-B-104).
 */
data class SettingChange(
    val value: SettingValue,
    val followUp: SettingFollowUp,
    val at: java.time.Instant? = null,
    /**
     * The Matching Date Window the Budget App's part declares (UC-010 BR-012, S-B-116): the floor the storage operation
     * holds. A Matching Date Window below it, or one stored without it, is refused and nothing of the change is stored.
     */
    val matchingDateWindowFloor: Int? = null,
) {
    /** Whether the Matching Date Window [after] holds lies at or above [matchingDateWindowFloor], or was left as it was. */
    fun keepsTheMatchingDateWindowFloor(before: OperatorSettings): Boolean {
        val after = value.appliedTo(before).matchingDateWindowDays
        if (after == before.matchingDateWindowDays) return true
        val floor = matchingDateWindowFloor ?: return false
        return after == null || after >= floor
    }
}

/**
 * One description list as it is to be stored (UC-010 A7, A8): every entry of the list [kind] after the change, in its
 * order, each already checked by the core (BR-008). The storage operation replaces every `transfer_description` of that
 * `kind` with [entries] and leaves the other list as it is.
 */
data class DescriptionListChange(val kind: TransferDescriptionKind, val entries: List<String>)

/** Reads and changes the one `OPERATOR_SETTINGS` record and the description lists (ADR-001 §3, ADR-002 §3 O-13 `SettingsStore`). */
interface OperatorSettingsStore {
    suspend fun current(): OperatorSettings

    /**
     * O-13 `SettingsStore.*`: stores [change] in one transaction, all or nothing: the one value, `state_version` raised,
     * and what [SettingChange.followUp] names (UC-010 steps 4-5, UC-003 BR-016). Throws when it cannot be stored, and
     * then nothing of it is stored.
     */
    suspend fun store(change: SettingChange)

    /** The Card Payment Descriptions and Bank Transfer Descriptions (`transfer_description`), each list in its stored order. */
    suspend fun transferDescriptions(): List<StoredTransferDescription>

    /**
     * O-13 `SettingsStore.*` for a description list (UC-010 A7, A8, step 5): in one transaction, all or nothing, every
     * `transfer_description` of [DescriptionListChange.kind] replaced by its entries, `state_version` raised and
     * `coordinator_state.comparison_pending` set, so that the Transfers are detected again from stored data before any
     * Upload Plan is prepared (UC-010 BR-009, ADR-007 §3a). Throws when it cannot be stored, and then nothing of it is stored.
     */
    suspend fun store(change: DescriptionListChange)
}
