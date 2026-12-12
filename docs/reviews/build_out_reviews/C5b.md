# Review of phase C5b (8157ade..309e1d1): confirmation, writing and clearing

Independent reviewer, a fresh context (Opus), in its own worktree; nothing committed. **No sequence found that sends a Bank Transaction twice or sends outside a confirmed plan**: the lane, O-7's guards inside its transaction, the permit and the admitted writer's once-only and belongs-to-the-plan checks hold together.

The builder reported that most tests were written after the code, so they were never seen failing. The reviewer therefore planted 34 faults in the main code, one at a time, and ran the phase's 79 tests in 8 classes against each: **23 caught, 10 survived** (one more was covered only by a device test). The survivors sit mostly on the paths that lose or invent an outcome, and the Room store's retry paths are run by no test at any level.

The orchestrator's gate at 309e1d1: green.

## To fix, with the orchestrator's decisions (all adopted)

1. **MEDIUM, CONFIRMED, test gap. O-8 stored uncancellably, but no test can see it** (`UploadExecutor.kt:173`): removing `NonCancellable` survives every test, since `InMemoryUploadStore.recordOutcomes` never suspends. With Room an answer Created then cancelled would end Unknown: an outcome lost. **Fix:** the in-memory `recordOutcomes`, `recordClearing` and `finishUpload` check cancellation first, as Room's `withTransaction` does; `cancelledAtEachPoint` gains "answered Created, then cancelled before O-8", expecting Written.
2. **MEDIUM, CONFIRMED, test gap on real code. The Room store's retry paths are untested** (`RoomUploadStore.kt:251-290, 321`: the reused record's update, the "outcome still the captured one" guard, S-B-106, NotSent restoring a reused record, `first_sent_at` on a Rejected retry after a move, `latestConfirmed`); the fake's own guard too (O-7 ignoring a changed reused outcome survives). **Fix:** a device IT for each path (written, compiled) and a core test where the record changes between preparation and O-7.
3. **MEDIUM, CONFIRMED, test gap. A ClearCounterpart answered NotCleared, Unknown or a failure could be stored Cleared** (`UploadExecutor.kt:255`; the B-02 test scripts only success): an outcome that did not happen. **Fix:** B-02 over NotCleared, Unknown and a thrown error, each expecting Uncleared.
4. **LOW-MEDIUM, CONFIRMED, test gap.** The admitted writer's check of a linked transfer's clearing (`AdmittedBudgetAppWriter.kt:100`) is untested. **Fix:** refuse `clear(LinkedTransfer)` when nothing was resolved and when `clear_counterpart` is false, in `wrapperSendsOnlyThePlan`.
5. **LOW, CONFIRMED, test gap.** The Scheduled-origin permit test (`UC006WritePermitTest.kt:55`) passes on the kind, not the origin. **Fix:** `OperationPermit(UploadPlanCommand, {}, StartedBy.Schedule)`, asserting no permit and not holding.
6. **LOW, CONFIRMED, test gap.** The deferred Scheduled Fetch after a confirmation that writes nothing or a finished Upload (ADR-007 §2; `Uploads.kt:546`) is untested. **Fix:** a test of each.
7. **LOW, CONFIRMED, test gap.** O-9 turning this plan's Not Yet Known into Unknown is untested; `outcomeNotStored` is named "never Written" but accepts Written. **Fix:** fail O-8 and the Comparison after together, assert Unknown; the test's assertion matches its name.
8. **LOW, CONFIRMED, test gap.** The branch where O-7's commit cannot be read (`Uploads.kt:623`) is untested (O-9 skipped there survives). **Fix:** a test with a plan read that fails after confirming.
9. **LOW, CONFIRMED, a deviation from the specification and between the stores.** Room's `recordOutcomes` raises `state_version` only on a delete and `recordClearing` never (ADR-002 §3, ADR-007 §6 step 2 and the store's KDoc say these changes raise it); the in-memory store raises it on every call. **Fix:** raise it whenever a row changes, in both stores alike.
10. **LOW, PLAUSIBLE, truthfulness.** Items that never left are told "may have arrived" when `admitted.create` fails before the raw call (a cancellation, a storage error in `permit.holds()` or `itemsOf`; `UploadExecutor.kt:127`), against the audit's "never told as may have arrived". **Fix:** every failure before the raw call is told as not sent (`WriteNotAdmitted`).
11. **LOW, PLAUSIBLE.** O-7 and the admitted writer do not refuse two items that send one Bank Transaction (the audit, owed to C5b): a preparation error would send it to two Budget Accounts. **Fix:** O-7 refuses such a plan (A7), in both stores; the admitted writer refuses the second.
12. **LOW, CONFIRMED, markers.** `RoomUploadStore.confirmPlan` (`:235`) lacks the `// UC-006 BR-006:` marker ADR-004 §1 asks for; `InMemoryUploadStore.kt:199` carries a `// UC-004 BR-008:` marker in `:testing`, where it inflates the coverage audit. **Fix:** move each.

## To the operator

- **G-50 (finding 13 and the builder's assumption 7).** A NotSent of a reused record keeps this plan's `sent_at` and `upload_plan_id` and a new send's `first_sent_at` ("nothing more", S-B-85 as amended): an Import Anyway decided before that plan no longer allows the resend though nothing was sent (S-B-106), so the Operator decides again; the outcome read back shows the restored outcome (for example Rejected), not NotSent; and "sent through it" may say sent of what was never sent. Built as the specification reads; nothing is sent twice by it.

## The builder's assumptions, judged

1. A6, A7 end the plan Cancelled: sound; the specification says only "discards", and the entity model ties Cancelled to the Operator's cancel; naming that state is left as built.
2. A plan header with no cursor counts as changed, nothing stored: sound and conservative (a missing cursor means damaged data).
3. After a restart in Uploading the plan stays Confirmed, its end a journal entry plus `interruptedPlan`: sound (§8 decides only the Sent Records and the mode). Caveat: the journal is another database, written after `restart()` commits; an end between loses that entry, the read-back still shows the plan.
4. O-9 turns this plan's Not Yet Known into Unknown: sound, as §8 does at a restart (tested by finding 7).
5. Operations asked during Uploading wait for the lane: sound (ADR-007 §1).
6. S-B-106 checked inside O-7, failing it is A7: sound (tested in Room by finding 2).
7. NotSent of a new send keeps `first_sent_at`: decided by the specification; G-50.
8. A failure the contract does not name is Unknown and stops the Upload: sound for what may have left; finding 10 for what did not.
9. A clearing answered NotCleared or lost is stored Uncleared: decided by §6 step 8 and O-14.
10. A cancellation before O-7 makes the plan Cancelled; if O-7's commit cannot be read, O-9 runs and the plan ends: sound (tested by finding 8).

## Owed to later phases

- **C6:** the NotSent and Rejected reasons shown in the process only, bounded, with `stored=false`; A5's return to review; the Blocked Reason when credentials are refused; the read-back screen; leave is cancel, never after the confirmation.
- **C7:** run `UC006UploadWritingPersistenceIT` on a device, with finding 2's cases; ADR-005 §7's evidence before the first slice that uploads.
