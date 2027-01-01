# Review: the stored match, NotSent's times and two outcome texts (S-B-128 to S-B-131)

Range 1454879..9a7c59a, 2026-12-26, by an independent reviewer with a fresh context, read-only.

**What became of the findings.** 1 fixed: a retry in no request is recognised by the captured time of its earlier send, never by comparing it with the plan's; tests with a clock set forward and back, seen failing. 3 fixed: the outcome says "matched to a transfer" only for a match that is one, by the same test as UC-005 BR-009; test seen failing. 7 is G-59, 4 is G-60, 2, 5 and 6 are G-61, all open for the Operator (plan §6).

## Review of S-B-128 to S-B-131 (1454879..9a7c59a)

Read-only: I traced the code and ran nothing. "CONFIRMED" means traced in the code.

**Verdict.** In steady state I found no path that sends twice, and none that sends without the Operator's confirmation. Finding 1 shows something false. Finding 2 is a path to a double that exists only once, for matches made before the upgrade.

### Findings
1. **MEDIUM, CONFIRMED, from this range. The read back recognises "not sent" by comparing two clock times.** `Uploads.kt:886` (`record.sentAt < plan.preparedAt`), and the `confirmedAt` filter at `:840`. Breaks UC-006 A8, BR-019.
   - Case: a plan is prepared at 10:05, the phone's clock is set back, and the plan is confirmed at 10:00. The expiry check only looks at `expiresAt`, so the confirmation passes. A retry that really was sent now has `sent_at` before `preparedAt`.
   - Result: if Written, it reads "It was in no request now; its earlier send was found". If Unknown, it reads "in no request now". Both are false, and the confirmation time disappears.
   - Reverse case: the earlier send was stamped by a clock running ahead. A real NotSent then reads as Unknown or Rejected.
   - Fix: test `record.sentAt == item.reusedSentAt`, which the item now holds. No test covers a clock that moved.
2. **LOW to MEDIUM, CONFIRMED in the code, from this range, only for matches made before version 9. The owed read cannot bring every old match, and the S-B-127 safeguard is gone.** `SentRecords.kt` `matchedToATypedTransfer`; `TransferCounterparts.kt` `goneSides`; `SlussenMigrations.kt` `OWE_THE_MATCHES`. Breaks UC-005 BR-009, BR-010.
   - Case: a linked send was matched under version 8 to a typed transfer up to 10 days older. That typed transfer is now dated before the read period, and the `since_date` read leaves out the matched import. Neither row ever gets `matched_reference`. The sent row is Present with no link and no match, so it counts as unlinked.
   - Result: the paired received side goes from Arrived As Transfer Counterpart to Transfer Counterpart Changed, with Import Anyway. A late side counts as gone and can become New, so it is eligible beside the typed side already there. `goneSides` checks `typedTransfers` only when the sent row is not Present. Version 8 kept both safe by likeness.
   - Needs a received side still inside the Upload Window, so it is an edge case. If no phone holds linked sends from version 8, it cannot happen.
   - Fix: keep the likeness test for sends made before the Migration, or keep a late side unsettled while any typed transfer stands between the two accounts.
   - Same cause: a Budget not served owes nothing, but is still concluded from stored data. Its received sides can read Changed until it is served again. Display only.
3. **LOW, CONFIRMED in the code; that YNAB makes such a match is PLAUSIBLE. From this range. "Matched it to a transfer it already held" is also said when the match is no transfer.** `Uploads.kt` `matchedOf` accepts any present match. UC-005 BR-009 requires one linked to the other side's Budget Account.
   - Case: YNAB matches the linked send to a plain Typed Entry, or to a transfer into a third account.
   - Result: the outcome says it matched a transfer, while the received side is Transfer Counterpart Changed and offers Import Anyway.
   - Fix: use the same test as `matchedToATypedTransfer`.
4. **LOW, CONFIRMED, from this range, as UC-003 BR-004 now says. A real deletion can stay hidden for good.** `BudgetAppCopy.kt` `older`, `namedBy`.
   - Case: the cursor is lost. The Operator meanwhile deleted both the import and its typed entry, and the typed entry is dated before the read period.
   - Result: the first read returns neither, and the stale typed row keeps the import Present. The status is Already In Budget App with no Re-upload, and no later read by cursor reports the deletion. This errs on the side of no double. The plan row should state it.
5. **LOW, CONFIRMED in the code, PLAUSIBLE in practice, there before but not closed. A sent row stored as Deleted is not rescued by a match.** `ComparisonRules.kt` `notHeld` requires that the copy holds no row at all.
   - Case: a version 8 first read wrongly set the import to Deleted (second A1 review, finding 7). The Operator later edits the typed entry, and the cursor read returns it naming that import.
   - Result: still Deleted In Budget App with Re-upload, although a present transaction names the send. The copy cannot tell an inferred deletion from a reported one.
6. **LOW, CONFIRMED, from this range, upgrade only. An Upload cut short under version 8 does not show Outcome Unknown at the first start of version 9.** `restart` sets the marker (S-B-121), but `Comparison.conclude` skips every Budget that owes a read, and the Migration makes each served one owe it. The lists keep the old status (for example New) until the read, while the outcome says Unknown. Nothing can be sent meanwhile: preparation is refused with `PeriodReadOwed`.
7. **LOW, CONFIRMED, there before, left by the decision in S-B-129. "Sent through it" can still be untrue.** `ConnectionReads.kt:141`. A Rejected send retried through a new Account Mapping and answered NotSent keeps the new Budget Account. It counts as rejected through a mapping nothing went through, although `first_sent_at` is now empty.

### Checked, no finding
- **Migration.** Both `ALTER` statements match 9.json and the entities (nullable, no default, last column). Every older version chains through `ALL`, and 8.json is pinned. The owing statements equal O-11's. `read_period_days` is kept, so no First Upload Matching opens.
- **The forced read.** It keeps the cursor and reads the period and then the changes, so nothing is pruned to Deleted and no resend becomes possible.
- **Version 8 plans.** An open plan expires at the restart. An Upload in progress ends Unknown. An empty `reused_sent_at` falls back to the record's own time.
- **Stored match.** O-4 overwrites it at each report, so an unmatched pair is cleared. Only Present rows count as a match. The typed side is never recorded as a Transfer Counterpart, nor cleared, while the match is unapproved. The state after approval is audit finding 5, open.
- **NotSent.** O-8 is one transaction and touches only this plan's Not Yet Known records, so an item stored with another outcome is never put back. A crash before O-8 leaves Unknown with the plan's time. `first_sent_at` is emptied only when it equals this O-7's time and no Sent Record of that Bank Account and Budget Account has that time. That holds for several items, retries and a changed Account Mapping. Import Anyway compares with the restored time, as intended.
- **S-B-130.** Moving the "written already" test before the grace period changes only what is said, not a status.
- **In-memory stores.** Same end state as Room for O-4 and O-8.
- **Instrumented tests.** Their set-ups can produce what they assert, by reading.
- **Test gaps.** Findings 1, 2 and 3 have no test. Otherwise I found no new test that cannot fail.
- **NFR-023 and rule markers.** No findings.
