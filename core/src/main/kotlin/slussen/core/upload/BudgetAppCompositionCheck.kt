package slussen.core.upload

import slussen.pluginapi.budgetapp.BudgetAppProfile

/** A declaration of the Budget App's part that is out of its range (ADR-001 §4.2.4, ADR-008 §6). */
enum class CompositionProblem {
    /** `importIdentifierMaxLength` is below the length of every protocol version this build produces. */
    ImportIdentifierTooShort,

    /** `payeeMaxLength` is not a positive number. */
    PayeeLength,

    /** `memoMaxLength` is not a positive number. */
    MemoLength,

    /** `matchingDateWindowDays` is outside 0 to 366 days. */
    MatchingDateWindow,
}

// ADR-008 §6: The core checks at composition that the Budget App accepts at least the length of every protocol version this build produces; when it does not, every Upload is refused.
/**
 * The composition checks of ADR-001 §4.2.4 and ADR-008 §6 on the Budget App's declarations. A failure is a defect of this
 * build's Budget App part, which its contract test catches before release; at run time every Upload is refused.
 */
object BudgetAppCompositionCheck {
    /** The length of the Import Identifiers of versions 1 and 2 (ADR-008 §6). */
    const val IMPORT_IDENTIFIER_LENGTH = 31

    /** The longest Matching Date Window the checks accept, a year of days. */
    const val MATCHING_DATE_WINDOW_MAX_DAYS = 366

    fun problems(profile: BudgetAppProfile): List<CompositionProblem> = listOfNotNull(
        CompositionProblem.ImportIdentifierTooShort.takeIf { profile.importIdentifierMaxLength < IMPORT_IDENTIFIER_LENGTH },
        CompositionProblem.PayeeLength.takeIf { profile.payeeMaxLength < 1 },
        CompositionProblem.MemoLength.takeIf { profile.memoMaxLength < 1 },
        CompositionProblem.MatchingDateWindow.takeIf { profile.matchingDateWindowDays !in 0..MATCHING_DATE_WINDOW_MAX_DAYS },
    )
}
