# Review of phase W7-A (ff4376a..902ba69): the operator's answers of 2026-12-11, items 5 to 8

Independent reviewer, a fresh context (Opus), in its own worktree; nothing committed. **Sound:** every reader in `:core` takes the window in effect, with its floor, through one helper; raising the window owes the read on the screen's path (or opens Read Period Lengthened after a confirmed First Upload Matching), raises serialised under the coordinator; lowering gives the statuses again; O-13 holds the floor in Room and in memory; restores and Start Over start with a first read under the current window; the Migration 7→8 is one nullable column with no default inside Room's transaction, `8.json` matches the entity; no fixed 10 in `:core`; the typed word cannot be passed by a slip.

Faults planted: 26; 13 survived (10 in `:core`, 3 in `:app`), none showing a fault in the code as built.

The orchestrator's gate at 902ba69: green.

## To fix, with the orchestrator's decisions

1. **MEDIUM, CONFIRMED. A later build's larger declared window lengthens the read period with no read owed** (the G-30 residue; `ComparisonRules.kt:135`, `Comparison.kt:348-350`, `MainDaos.kt:92-115`; UC-010 BR-012 states it as intended): a first read at day D covers D-70; a build declaring 14 the next day makes the read period start at D-73 with `period_read_owed` unset; an Other-path Import or Typed Entry dated D-73 to D-71 is missing from the copy, so a Bank Transaction of a file-format Bank Account with a 60-day window is New and uploaded. Narrow, real, a duplicate. **Decision: fix now, while version 8 is open:** each full read (a first read, an owed period read) stores the read period it used in `budget_read_state` (S-B-116 amended); at start, in O-11's transaction, a Budget whose stored read period is shorter than the current one owes the period read (or, after a confirmed First Upload Matching, Read Period Lengthened opens, as for the Operator's raise); UC-010 BR-012 amended (S-B-113 amended). Budget-App-agnostic. A test: the same stores, a part declaring 10, then 14: the read is owed and no Upload Plan is prepared.
2. **LOW, CONFIRMED. Specification places that do not yet name the setting:** UC-003 BR-016 (the windows whose lengthening owes a read), UC-003 BR-006 and FR-020, FR-021 ("the Budget App's Matching Date Window"), `bank-account.html` ("10 days, a rule of YNAB") with `BankAccountTexts.kt:259, 335` ("a rule of the Budget App", false once the Operator set a value). **Fix each** (S-B-113 amended).
3. **LOW, CONFIRMED. Tests for the faults that survived:** the import, `ComparisonWindows.of` and `readBackDays` without the floor (M4 to M6); `StatusBoundaries`, JournalExport, TransferDecisions, ReviewDecisions (which feeds the Sent Records' lookalikes) and BudgetTransfers using the declared value (M13 to M17); `GeneralSettings` passing a value below the floor to the store (M19); the help's example and the hint with a fixed 10 (A5, A6: an app test with a declared 14); the button's enablement (A7). Each seen failing on its fault.
4. **LOW, PLAUSIBLE. A damaged stored value above the range is used as it is** (`OperatorSettingsStore.kt:41` clamps only the floor). **Fix:** the window in effect is held between the declared value and the range's top.
5. **Small:** the word's field takes capitals and no autocorrection.

## The builder's assumptions, judged

- A stored nothing means the declared value: sound; with finding 1's fix it is safe both ways.
- A value read back below the declared one is used as the declared one: sound; finding 4 adds the top.
- The G-30 residue: real; finding 1.
- The composition check accepts 1 to 366: sound.
- "DELETE", case-sensitive, the field empty each time: sound; finding 5.
- The field label from the default shown: sound; finding 3 tests it with another declared value.
