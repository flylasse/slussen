# Reviews of the fixes of the audit A1 (S-B-122 to S-B-127)

Two independent, read-only reviews in fresh contexts, each saved as given. What was done about each finding comes first.

**First review (ddd1afe..0a8a1e1).** 1: the new path to a double is closed (a side is given up only when the copy shows it); the false Deleted In Budget App of a send the copy never held needs a schema change and is G-55, open. 2: fixed. 3: G-56, open. 4: both texts fixed. 5: the live case was run; it found S-B-127.

**Second review (0a8a1e1..215c63e).** 1, 2 (the late side) and 3: fixed, each with a test seen failing. 2 (the received side of a pair), 4, 5: stated in the row S-B-127, open with G-55. 6, 7: added to G-55, open. 8: G-57, open.

## Review of the fixes of the audit A1 (S-B-122 to S-B-126), ddd1afe..0a8a1e1

Read-only, by tracing the code. No test, Gradle run, device or live case was run. "CONFIRMED" means traced in the code.

**Verdict.** Points 2, 4 and 5 are met. Points 1 and 3 are met when Slussen's copy already holds the sent transaction. When it does not, finding 1 leaves the false status of audit finding 1 in place, and S-B-124 now adds an automatic path to a double. Fix finding 1 before G. No path was found on which an item called NotSent could have reached YNAB.

### Findings

1. **HIGH, CONFIRMED in `:core` (YNAB storing the second transaction is inferred). A matched import that the copy never held is still Deleted In Budget App, and its late other side is now eligible without a decision.** `BudgetAppCopy.kt:75` to `83` only keeps rows already stored, and `matchedReference` is not stored. `ComparisonRules.kt` (`vanished`) then finds no holder of the Import Identifier. Breaks approved point 1 and the purpose of UC-003 BR-004.
   - Case: a linked transfer is Written, and YNAB matches it to a typed transfer. The Comparison after the Upload fails (UC-006 A12). The cursor is then deleted, for example by a longer read period. The first read returns only the typed sides, one naming the import.
   - Result on the sent side: Deleted In Budget App with Re-upload, the double of audit finding 1. An ordinary send does the same. So does an Unknown send whose retry is answered Already Present after such a read.
   - Result on the other side, arriving after the pairing days: `TransferCounterparts.standingOf` gives Changed (sent row absent, read after the send) and `goneSides` (`:59`) lists the side. The typed other side is entered as Typed Entry, so it is no unsettled side either. The late transaction becomes Match For Typed Entry, or New beyond the Matching Date Window: eligible once the First Upload Matching is confirmed. Before this change it was Needs Review with only Defer.
   - Proposed: a send whose `budget_app_reference` a returned, not deleted transaction names as its match is not concluded deleted, and its side is not gone. This needs the fact stored, or the import's row kept by O-4. Until then, let `goneSides` require the sent row in the copy (present without link, deleted or merged) or a recorded Transfer Counterpart. The "never recorded" tests still hold, since they return the sent row.

2. **LOW, PLAUSIBLE. The exception for a match approved in YNAB's screens can be undone through the link.** `BudgetAppCopy.kt:83` keeps a row when its linked side is kept, without applying the exception to that row. UC-003 BR-004 says the one left out "is no longer present".
   - Case: the typed leg holds the import's Import Identifier (exception), but the typed other side names the import's other side, which has no Import Identifier. That side is kept, and through its link the import too. The copy then holds two present rows for each side.
   - Result: nothing is sent twice by itself, but a late side can rest on two transactions (only Defer and Already Present), and a clearing can go to the hidden row. What YNAB reports of the four rows is not known (audit finding 5).
   - Proposed: never keep, by link, a row whose Import Identifier a returned present transaction holds. No test covers this mix.

3. **LOW, CONFIRMED. A false reason for a late side.** `TransferDetection.otherSideAfterGrace` (`:226`) does not know `gone`. When the late side's grace period has ended, its sheet and the Transfers list say its other side "did not arrive" (`BankAccountTexts.kt:120`, `TransfersTexts.kt:234`), though that side arrived and was sent. The older rule for a side uploaded as ordinary has the same gap.

4. **LOW, CONFIRMED. Two outcome texts do not fit S-B-125.**
   - `UploadTexts.kt:154`: the read back of Outcome Unknown still says "or it was not sent". UC-006 A8 step 1 no longer allows it. The comments at `UploadTexts.kt:152` and `UploadStore.kt:149` are out of date too.
   - `UploadViewModel.kt:635` to `637`: when a NotSent outcome cannot be stored, the item reads "it is available for Upload again" and then "it counts as Outcome Unknown". The second is true. The first should be left out.

5. **LOW, CONFIRMED. The live case does not prove the rule.** E-10 (31) checks only what YNAB returns, and only prints the other sides. It would pass in the situations of findings 1 and 2. ADR-005 was reworded to match in 0a8a1e1, after the specification commit. Its printed rows for the linked transfer should be read against finding 2.

### Checked and sound

- **NotSent (point 4).**
  - `WriteNotAdmitted` is thrown only before the part is called. `StoppedByGate` and `CredentialsRefused` are answered only before the list left.
  - Cancellation is NotSent only while the gate decides or before the request is handed over. After that it is Unknown, as are timeouts, lost connections and calls failing outside the contract.
  - A refused list whose sending one by one stops leaves the rest Unknown. A 401 or 403.3 to the list is Unknown for each item in it.
  - Redirects, OkHttp's retries and its follow-ups (408, 421, 503) are off. O-8 deletes only a Not Yet Known record of this plan, or restores the earlier outcome.
- **Unlinked send (point 2).** Only for Written or Already Present, a present row without a link, and a read after the send. The other side becomes Transfer Counterpart Changed and can be decided.
- **Gone sides (point 3), when the copy holds the sent row.** A side with a present transaction stays unsettled, and a Re-upload of the sent side goes out as an ordinary transaction. The Matching Date Window rule stops the linked transfer back. It goes beyond the audit's proposal, but it is conservative and stated in S-B-124.
- **Counts (point 5).** Each unknown send is on exactly one line of its Sent Record's Budget. The total equals the lines, and the notification equals the Budgets' totals. Retired Accounts and Budgets not served are not counted, so no line names them wrongly.
- **Instrumented tests, by reading.** The set-ups of the two new ones can produce what they assert.
- **Scope.** G-50 and findings 5 and 6 are untouched. S-B-125 makes NotSent more frequent, so G-50 (`sent_at` and `first_sent_at` not restored) will be met more often.

Storage and schema: no findings. Crashes (NFR-023): no findings. Writes without confirmation: no findings.

## Review of the fixes of A1, second round (0a8a1e1..215c63e)

Read only; nothing was run. "Old" means it was there at ddd1afe. `SR` = `SentRecords.kt`, `TC` = `TransferCounterparts.kt`, both in `core/.../comparison`.

**Answer:** yes. In the plain state of live case 31 the received side is safe, paired or late, by cursor and after a first read. Once the import is deleted, or the typed transfer is edited, a late received side can be planned as New beside the typed side that is still there (1, 2).

1. **Import deleted, typed transfer kept: the late side is New. CONFIRMED in the code.** `SR:223-226`, `TC:47-50, 60-69`; UC-005 BR-009, BR-010. `mayBeMatchedToATypedTransfer` is asked only while the sent transaction is Present. With it Deleted and no counterpart recorded, `standingOf` answers Changed and `goneSides` gives the side up.
   Case: typed transfer 4 Oct, linked send of -500 on 12 Oct matched to it; the Operator deletes the import and keeps his own. The +500 booked 19 Oct is New and eligible. It is 15 days from the typed side, so neither Slussen nor YNAB matches it: Reserve holds +500 twice. Late side: **new** (0a8a1e1; it was Needs Review). Paired: Transfer Counterpart Changed with Import Anyway, **old**.
2. **Typed transfer edited after the match: the late side is New. CONFIRMED in the code; that YNAB keeps the match after such an edit is PLAUSIBLE.** `SR:245-251`; UC-005 BR-009. The rule compares today's date and amount, not the match. Moving the typed transfer beyond the Matching Date Window, or changing its amount, makes the send "unlinked" while the typed other side is still in Reserve.
   The second half of `aLateSideOfASendMatchedToATypedTransferStaysNeedsReview` (test line 1631) asserts this as right: its rows still name each other as matched, `ynab-tr` +500 is present, and the late +500 is expected New. Late: **new**. Paired (Import Anyway instead of Arrived As Transfer Counterpart): **new**. Without the stored match (G-55), a safer rule for 1 and 2 is to keep the side unsettled while any linked Typed Entry could be the match, and to change the test.
3. **Match approved in YNAB's screens, only the typed leg returned by the cursor. PLAUSIBLE.** `SR:248`, `SR:211`, `YnabReader.kt:151-159`. If the typed leg takes the Import Identifier, it is entered by Slussen and no longer counts as typed by hand. The import reads Merged only when both are in one answer. Otherwise both are Present under one identifier and `sentAs` takes the first in copy order. If that is the import, the send reads unlinked and the received side is offered. **New.** A linked holder of the same identifier should be preferred. Not checked live for transfers.
4. **A side matched to a typed transfer can never be settled. CONFIRMED.** `TC:101-107`, `ReviewRules.choicesOf`. The counterpart is null although `ynab-tr` is in the copy, so the late side gets Defer only, and no Already Present decision can settle it. `UnsettledSide` has no date limit: a later +500 in Reserve, also one of a complete new pair, is Needs Review with Defer only, and its Transfer stays out of every plan. Nothing is doubled. **Old**, kept for this state by S-B-127.
5. **A really unlinked send beside another typed transfer of the same amount. CONFIRMED, known (S-B-127, "what it can miss").** `SR:245-251`. With no counterpart recorded, the paired received side reads Arrived As Transfer Counterpart, which is locked, has no choice and is not counted as waiting. If the typed transfer belongs to another payment, the received side is missing in YNAB and nothing says so. **Old**, but S-B-123 was approved to end it; the row should state this consequence to the Operator.
6. **G-55 is wider than its row says. CONFIRMED.** `TC:48-50`. When the copy never held the send, the paired received side is Transfer Counterpart Changed with Import Anyway, not only the sent side with Re-upload. The new guard in `goneSides` covers only the late side. YNAB would match that import to the typed side only within 10 days. Behaviour **old**; the row is new and incomplete.
7. **First read whose period starts between the typed leg and the import. CONFIRMED.** `BudgetAppCopy.kt:73-83`; UC-003 BR-004. The typed leg, up to 10 days older, is not returned, so nothing names the import and it becomes Deleted. The sent side then reads Deleted In Budget App, which is false. Its Re-upload cannot be sent (Too Old). A paired received side a few days later can still be in the Upload Window when that is as long as the read period, and is then offered Import Anyway. **Old**, not closed by S-B-122.
8. **"Not Cleared · Next plan" is false for a matched send. CONFIRMED.** `UploadExecutor.kt` `resolve`, `UploadViewModel.kt:711`; UC-006 A11. Reading the import by id answers 404, so the clearing is left. No counterpart is ever recorded for it, so no later plan holds that clearing. **Old.**

**Checked, no finding**
- `requireNotNull(windows)`: every path to `counterpartStanding` starts in `conclude`, `transfersOf` or `neverNewOf`, which pass the windows. The other `SentGround(data)` (counts, retry, plan, review) never reach it. The null default hides a future mistake until that rare state occurs.
- Typed transfer deleted later, or going to another Budget Account: the side is offered again, rightly. Two sends of one amount and one typed transfer: the unmatched send keeps its own link.
- `notReturnedByAFirstRead`: a leg whose identifier a returned transaction holds is no longer kept through its other side.
- Tests: apart from the second half named in 2, the new core tests fail without their fixes. No test covers 1, 3, 5, or a typed transfer edited in amount or deleted later.
- Storage and crashes: no findings in this range.
