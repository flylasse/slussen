# A1: the audit before the first real Upload (phases C3, C5a and C5b, with the later changes to the Upload path)

Audited: `build-out` at 68f5c25, against UC-003, UC-004, UC-005, UC-006, UC-008, UC-009, UC-010, ADR-001 §4.2, ADR-002, ADR-007 and the live results in `docs/build_out_plan.md` §7. The question was what could write a transaction twice, lose one, or show a wrong status.

**Method.** Code and specification were read without relying on the earlier reviews' conclusions. Eight throwaway tests in a separate worktree (not committed) reproduced the behaviour marked CONFIRMED, with invented data. `:core:test` (1365 tests, the eight included) and `:budgetapp-ynab:test` (104 tests, no live tests) passed. Not run: the persistence and app tests, an emulator, a live test, a real Upload. Not read in depth: `OperationCoordinator.kt`, `TransferDetection.kt`, `TransferDecisionRules.kt`, `AccountMappings.kt`, `firstupload/` and the Upload screens. What YNAB does is taken from the recorded live results; where a finding goes beyond them, it says so.

**Verdict.** No path was found on which Slussen writes a transaction twice by itself. One path loses a transaction without telling the Operator (finding 2), and one shows a wrong status whose only offered choice leads to a double (finding 1). Both should be fixed before G. Findings 3 and 4 are better fixed before G; 5 and 6 can wait.

## Findings

### 1. HIGH, CONFIRMED in `:core`: a first read reads a matched import as Deleted In Budget App and offers Re-upload (case 8, row 8)

A read with no cursor marks every stored row within the read period that YNAB does not return as deleted (`BudgetAppCopy.kt:67`, `notReturnedByAFirstRead`; UC-003 BR-004). But YNAB's list leaves out an import that is matched to a typed entry and returns only the typed entry, with `matched_transaction_id`. The live results of cases 6, 7 and 27 show this while the match is still pending, so it is wider than row 8's match approved through YNAB's API. `YnabAnswers.kt:100` drops `matched_transaction_id`, so Slussen cannot tell the two situations apart.

It needs no reinstallation: raising a fetch period, the Upload Window or the Matching Date Window deletes the cursor (S-B-104), and so does a later build with a longer read period (S-B-116). A restored backup or a last good copy does the same.

**Reproduce:** a Written send; read by cursor with the import and the typed entry it matches: Already In Budget App, locked. Remove the cursor and read again, returning only the typed entry (without an Import Identifier): Deleted In Budget App, choices [Re-upload]. Choose Re-upload: New, and in the next Upload Plan under a new Import Identifier, which YNAB has no reason to refuse. That YNAB then stores a second transaction is inferred, not tested live.

With a linked transfer matched onto a typed one, the same read gives Deleted In Budget App [Re-upload] on one leg and Transfer Counterpart Changed [Import Anyway, Defer] on the other: two possible doubles.

Nothing is sent without the Operator's choice. Approving the match in YNAB's screens first corrects the status, because the typed entry then takes the Import Identifier. After an approval through YNAB's API it stays wrong.

**Proposed:** keep `matched_transaction_id` in the read model (ADR-001 §4.2.3, §4.2.5). A first read does not take a stored row as deleted when a returned, not deleted transaction names it as its match, nor the other side linked to such a row (UC-003 BR-004). Add a live check that the returned row names the omitted import, pending and approved through the API. **Until then:** approve pending matches in YNAB's screens before raising a window or restoring, and look in YNAB before choosing Re-upload.

### 2. HIGH, CONFIRMED in `:core`: a transfer unlinked in YNAB before Slussen saw its link is suppressed, and its received side is lost (case 26)

Case 26 showed that changing the payee of a linked transfer unlinks it and deletes the other side. `SentRecords.kt:215` (`counterpartStanding`) recognises this only when a Transfer Counterpart was recorded. If the Comparison after the Upload failed (UC-006 A12), none was recorded, and the next read already finds the sent side present without a link.

**Reproduce:** send a pair as one linked transfer, Written; no Comparison afterwards; the next read returns the sent side with no link and the other side deleted (or not at all). The paid side reads Already In Budget App. The received side reads Arrived As Transfer Counterpart: locked, no choices, never eligible, no Transfer Counterpart recorded. It is in no Budget Account and can never be uploaded, and nothing says so. This is against UC-005 BR-009.

The parts of case 26 that do follow: with a recorded counterpart, a payee change gives Changed In Budget App; a deleted sent side reported without its link gives Transfer Counterpart Changed (S-B-92), recorded or not.

**Proposed:** in `counterpartStanding` and `TransferCounterparts.standingOf` (`TransferCounterparts.kt:40`), a linked send recorded Written or Already Present whose row is present without a transfer link, in a read made after the send, is Changed In Budget App. UC-005 BR-009 says so in one sentence.

### 3. MEDIUM, CONFIRMED in `:core`: a side that arrives after its counterpart was unlinked or deleted offers only Defer

**Reproduce:** a Lonely Transfer is uploaded and its counterpart recorded; the payee is changed in YNAB, or both sides are deleted; the other side then arrives from the Bank after the transfer pairing days. It is Needs Review with choices [Defer]; Import Anyway is refused as not offered. It can never be uploaded.

`TransferCounterparts.kt:87` and `:100` still list the side as unsettled though the counterpart is known to be gone, and `ReviewRules.kt:142` to `144` offers Import Anyway only for a reason resting on exactly one Budget App Transaction. The transaction stays visible, so this is a dead end, not a silent loss.

**Proposed:** a side whose counterpart is gone (Changed In Budget App with nothing present, or a sent side deleted or unlinked) is no longer unsettled and is judged like any other. Alternatively, offer Import Anyway once the linked send is settled. UC-004 BR-001, UC-005 BR-009 and BR-010.

### 4. MEDIUM, CONFIRMED in `:core`: S-B-63 and S-B-85 do not agree

S-B-85 says an item that was in no request is NotSent. S-B-63, ADR-007 §6 step 7 and UC-006 A8 step 1 say that items left after a stop are Outcome Unknown. The code follows the second: `UploadExecutor.kt:116`, `:142` and `:146` record `Unknown(left = false)` although the code knows that the item left in no request.

This writes nothing twice: such a send is retried only under the same Import Identifier to the same Budget Account. The status is wrong, though, and it has effects: the send is retried regardless of the Upload Window and the Start Date, and it locks the Account Mapping and the decisions.

**Reproduce:** an Upload stopped by the gate after one call that wrote nothing: both Sent Records are Unknown and read Outcome Unknown. If YNAB then refuses the first request that really carries the send, the refusal is recorded as Unknown, not Rejected. The sheet then offers no choice, "It is not" included, and moving the mapping does not help.

**Proposed:** S-B-85 wins. An item that was certainly in no request is NotSent: a new send's record is deleted, a retry gets its earlier outcome back. Unknown stays for a process that ended, and for items of a refused list whose one-by-one resend was stopped. One wording in ADR-007 §6 step 7, UC-006 A8 and S-B-63; the test `refusalStopsTheUpload` changes with it. Decide G-50 (whether NotSent also restores `sent_at` and `first_sent_at`) at the same time.

### 5. LOW, PLAUSIBLE: the Transfer Counterpart of a linked transfer matched onto a typed one, then approved

`TransferCounterparts.kt:147` keeps the reference first recorded, which is the import's own other side. After the approval the visible one is the typed side. A later clearing would then mark the hidden row, and a late side could rest on two transactions (choices [Defer, Already Present]). The behaviour in `:core` was reproduced on an assumed answer; what YNAB reports of the four rows is not known.

**Proposed:** a live case that approves a matched linked transfer in YNAB's screens and prints all four rows; then let the recorded reference follow the present link if the case confirms it.

**Closed 2026-12-27 without a change** (the operator's decision): live case 32 (`docs/build_out_plan.md` §7 F), approved in YNAB's screens, shows that the matched import has no other side of its own, before or after the approval; the typed other side is the only one.

### 6. LOW, by reading: two leftovers

- `BankAccountTexts.kt:291` says "Eligible: No" for an Outcome Unknown send that the counts include since 68f5c25. **Proposed:** a wording of its own, such as "Yes, sent again under the same Import Identifier".
- `ReviewRules.clear` calls `withdrawUnknownOutcome` for a set-aside Re-upload without `budgetAppLinksTransfers` and `linkedTo`, so the defaults apply. No effect was shown. **Proposed:** pass both.

## Row A1's questions

- **S-B-63 and S-B-85:** they do not agree; finding 4.
- **Case 27** (an ordinary send matched onto a Transfer Counterpart): sound when read by cursor, before and after the approval: both sides stay Already In Budget App and the recorded counterpart is unchanged. A first read while the match is pending is finding 1.
- **Case 8** (S-B-118, G-53, S-B-120): sound once approved in YNAB's screens, by cursor and by a first read: the typed entry holds the Import Identifier, the kept import reads Merged, nothing is sent again. A pending match, or one approved through YNAB's API, is finding 1.
- **Case 26:** follows UC-005 BR-009 except in findings 2 and 3.
- **G-54** (the counts after a Bank Account moves to another Budget): keep the Outcome Unknown send counted only in its Sent Record's Budget, so that it is never counted twice, and show it there on a line of its own naming the Bank Account and the Budget it is now mapped to, so that the total equals its lines. One sentence in UC-008 BR-003. It does not hold up the first Upload.

## Sound, by reading

- One item per Bank Transaction in a plan; an Outcome Unknown send goes out only as its own retry, under the same Import Identifier.
- The confirmation (O-7) is all or nothing, checks expiry, `state_version` and the outcomes again, and the pair of Budget Account and Import Identifier is unique.
- Outcomes are stored even when the Upload is cancelled. A restart marks open sends Unknown and sets the Comparison marker (S-B-121). The writer never resends after an unknown answer.
- A closed or missing Budget Account gives NotSent (S-B-117); the clearing reads first (S-B-119).
- The counts of 68f5c25 use the same retry answer as the plan.
- Note only: `sent_at` is the device's clock and is not checked against the last read's time. Live case 30 passed on the emulator.

## For the Operator to decide

1. The specification changes of findings 1 to 3.
2. Finding 4: whether S-B-85's rule replaces S-B-63's, and G-50 with it.
3. G-54, as recommended above.

The fixes change the Comparison and the Upload path, so the phone checks (C, D and E) count for G only on a build that contains them. Rows run earlier that touch these paths, and the live cases that touch matches and transfers, need to be run again.
