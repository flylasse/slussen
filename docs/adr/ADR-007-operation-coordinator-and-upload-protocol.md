# ADR-007: The Operation Coordinator and the Upload Protocol

## Status

Accepted (2026-10-15, by the Operator at the architecture gate); revised for S-23/S-24 and re-checked externally (2026-10-18, `docs/reviews/mockup_gate_recheck.md`, no High finding).

History: proposed 2026-10-14, architecture gate, revision after the Phase 2 review; revised 2026-10-15 after the Phase
2b re-review and S-12; revised for S-23/S-24 on 2026-10-16, pending an external check; revised 2026-10-16 for the
Operator's decision O-P2-34 (1) (a Rejected send follows the current Account Mapping); later revisions at the gate
are listed under "Review findings addressed".

This ADR is new. The Phase 2 review showed that the Upload pause, the check before writing, retries of unknown
outcomes and First Upload Matching all need one shared protocol that decides which operation may run when, what an Upload
Plan captures and what happens after the process dies (A-01, A-08). Spread over ADR-001 (modules) and ADR-002
(storage), it was not decided anywhere; it gets its own record.

## Context

- UC-006 BR-005, FR-036: at most one Upload Plan awaits confirmation; from its preparation until it is written,
  cancelled, discarded or expires, fetching (a Scheduled Fetch that falls due starts when the pause ends), file
  imports, reading the Budget App, granting, renewing or revoking a Bank Consent, Account Mapping changes, service
  credential changes, choosing Budgets, adding Bank Accounts and changes to Operator Settings are unavailable, also
  after the Operator leaves the screen of a confirmed Upload (UC-006 BR-019); only confirming, cancelling and changing Review Decisions or Transfer
  Decisions are allowed; looking at the import status stays available.
- UC-006 BR-003, BR-004, FR-035, NFR-003, step 5, A4, A5: an expired plan writes nothing; immediately before writing,
  Slussen checks the Budget App, the Bank Transactions and the configuration again and writes nothing when any of them
  changed. UC-006 A3: a changed decision replaces the plan with a new one with a new expiry.
- UC-006 BR-006, BR-007, A8, A9, FR-038, FR-041, NFR-001 (changed by S-05): Slussen records each transaction in the
  Sent Record before sending it and never sends again one the Budget App confirmed. A send with an unknown outcome is
  sent again automatically, under the same Import Identifier and to the same Budget Account, only when the Budget App
  plug-in declares that the Budget App refuses a reused Import Identifier; otherwise it waits for the Operator's Review
  Decision (UC-004 BR-008). A rejected send stays available for Upload (A9) and, because nothing was written, goes to
  the Budget Account of the current Account Mapping, also after a move (UC-006 BR-020, UC-009 BR-003; O-P2-34 (1)).
- UC-006 BR-017, A13, FR-095, `FIRST_UPLOAD_MATCHING` (S-06): while a First Upload Matching is open, no Upload Plan is prepared.
- UC-006 BR-001, UC-001 BR-013: nothing is uploaded automatically or by a Scheduled Fetch.
- UC-006 A10, BR-008, BR-009, BR-016: how a Transfer, the Cleared marker and approval are written; the plan states
  whether its transactions arrive Cleared and which Transfer Counterparts it marks Cleared.
- UC-007 BR-002, A2: the answer to a Consent Request is accepted only within its lifetime and once.
- Phase 2 review A-01, A-08, A-10 (fallbacks), A-19 (runtime write admission), A-02 and A-03 (gating).
- Phase 2b re-review: B-01 (a new Transfer Counterpart could not be cleared in the same Upload), B-02 (clearing items
  went through the Sent Record protocol), B-04 (an interrupted Comparison left old statuses usable), B-07 (expiry and
  date-dependent eligibility were not rechecked at the transition to writing; the date part was later reversed by
  S-18).
- UC-006 BR-018 (S-18, O-P2-16): which transactions a plan holds is decided once, when it is prepared, from the date at
  that moment; a change of date while the plan awaits confirmation changes nothing, and confirming writes exactly what
  the plan showed. Before writing, only the visible expiry (BR-003) and the unchanged Budget App, Bank Transactions and
  configuration (BR-004) are checked.
- UC-003 BR-020 (S-12): the stored copy keeps each transaction's Transfer link, merge target, Cleared and approved
  together with the read point.

## Decision

### 1. One coordinator

`slussen.core.operation.OperationCoordinator` is the only way to start an operation that reads a Source or the Budget
App, writes to storage, or writes to the Budget App. One instance exists per app process, created by
`CompositionRoot` (ADR-001 §5). Every caller (a ViewModel, the Scheduled Fetch worker, the return from Strong Customer
Authentication) asks it for admission with the operation's kind and origin (`Operator` or `Schedule`). Looking at the
import status (UC-008 main flow) and the other read-only screens are not operations; they read stored data at any
time.

Operations run on one **exclusive lane**: at most one runs at a time. An operation the Operator starts while another
runs waits for the lane and the screen shows what is running; the Operator can withdraw the waiting request. A
Scheduled Fetch that finds the lane busy waits too.

### 2. Modes and admission

The coordinator has three modes, kept in the technical table `coordinator_state` of `slussen.db` (ADR-002 §2) so that
a restart sees them: **Normal**, **Plan Open** (an Upload Plan awaits confirmation) and **Uploading** (a confirmed
plan is being written).

| Operation (use case) | Normal | Plan Open | Uploading |
|---|---|---|---|
| Fetch the Operator starts (UC-001) | admitted | refused, with the reason | refused |
| Scheduled Fetch (UC-001 A12) | admitted | deferred until the mode is Normal again | deferred |
| Import a Transaction File (UC-002) | admitted | refused | refused |
| Read the Budget App and compare (UC-003), Journal Export (UC-011) | admitted | refused | only as the reads of §6 steps 4, 8 and 9 of the running Upload |
| List the Banks, start, answer, abandon or revoke a Consent Request or Bank Consent (UC-007) | admitted | refused | refused |
| Account Mapping change, rename, Start Date (UC-009), Operator Setting change (UC-010), choosing served Budgets and adding Bank Accounts (UC-013), entering, changing or removing service credentials (UC-014) | admitted | refused | refused |
| Review Decision, Transfer Decision (UC-004, UC-005), with the Funded By or Transfer Partner the Operator keeps from a Transfer Decision (UC-005 A3, BR-006) | admitted | admitted; the plan is replaced (§5) | refused until the Upload ends |
| Prepare an Upload Plan (UC-006) | admitted only when §3 allows it | refused (one plan at a time) | refused |
| Confirm the plan, cancel or leave (UC-006 steps 4-5, A2, BR-019) | not applicable | admitted for that plan only | refused (no second confirmation) |
| Confirm First Upload Matching (UC-008 A9) | admitted | refused | refused |
| Start Over (UC-010 A12) | admitted only while no other operation runs or waits, no Consent Request is unanswered within its lifetime and no Journal Export is being written; it then holds the lane until its process ends | refused | refused |

"Refused" returns a typed reason that the screen shows; nothing is half started. A deferred Scheduled Fetch is
remembered in `coordinator_state` (`scheduled_fetch_deferred`) and started, once, when the mode returns to Normal in
the running process (UC-006 BR-005), whichever way the pause ends: a plan cancelled, left or expired (§5), a
confirmation that writes nothing (§6 steps 1 to 6), or an Upload finished (§6 step 10); each of these starts it once
it has left the lane, in a scope that outlives the screen; a start of Slussen never starts it (UC-008 BR-001), and when no process sees the
mode return, the next run of the Fetch Schedule fetches. The flag is cleared in the storage transaction that records
the start of a Scheduled Fetch, so an ended process neither loses the deferral nor runs it twice (UC-001 BR-013).

Start Over (UC-010 A12) asks for the lane without waiting for it. While another operation holds the lane, a Scheduled
Fetch among them, it is refused with what runs; the Operator asks again once that has ended. A Consent Request that is
unanswered and within its lifetime refuses it too, so that no Bank's result arrives for a consent Slussen could no longer
end (the Operator can abandon the request, UC-007 A10), and so does a Journal Export whose file is being written, since
that part runs with the lane free (UC-011). Once admitted, Start Over holds the lane until its process ends (ADR-002 §3
O-17): an operation asked for meanwhile waits and ends with the process, a Scheduled Fetch that falls due and an import
waiting to start included, and none runs on the data being deleted. The Scheduled Fetch worker runs in the app's one
process, so a worker that runs holds the lane or waits for it, and ends with that process. A deferred Scheduled Fetch
(`scheduled_fetch_deferred`) is deleted with `slussen.db`; the new installation's Fetch Schedule starts at its own first
start (UC-001 BR-013).

### 3. When an Upload Plan may be prepared

Preparation is admitted only when all of these hold; otherwise the reason is shown, no plan exists and the Budget App
is not read:

- the mode is Normal and the request comes from the Operator (origin `Schedule` is always refused: UC-006 BR-001,
  UC-001 BR-013);
- no First Upload Matching is open (`FIRST_UPLOAD_MATCHING.confirmed_at` empty for none; UC-006 BR-017, A13);
- no Consent Request is unanswered and within its lifetime, so that the return from Strong Customer Authentication
  can never arrive while a plan is open (the Operator can abandon the Consent Request to proceed: UC-007 A10, which
  deletes it through O-10);
- no Comparison is pending (§3a);
- no read of the read period is owed for a Budget of the plan (`budget_read_state.period_read_owed`, set when a
  served Budget gains a Budget Account or an Operator Setting change makes the read period longer: UC-003 BR-016,
  UC-010 step 5, UC-006 A14);
- the Budget App plug-in passed the composition checks of ADR-001 §4.2 and ADR-008 §6.

Once admitted, and in the same operation on the lane, with the mode still Normal, the coordinator first reads the
plan's Budget from the Budget App and compares it (UC-006 step 2, UC-003 steps 1 to 6 for that Budget): O-4 stores the
read with its cursor and O-5 commits the conclusions, which clears `comparison_pending`. Only then does O-6 prepare the
plan, from the statuses of that Comparison and with the stored cursor it read up to. When the read fails or the
credentials are refused, no plan is prepared and the statuses stay as they were (UC-006 A15). This read is the
Operator's, admitted like the Comparison of §2's table; it records nothing for First Upload Matching (UC-003 BR-019).

### 3a. A Comparison is never left half done (B-04)

A Comparison stores its read (O-4: the Budget App copy, with its links, merge targets, Cleared and approved, and the
next cursor, UC-003 BR-020) and then its conclusions (O-5: Transaction Statuses, settled Sent Records, Transfer
Counterparts). O-4 sets `coordinator_state.comparison_pending` in the same transaction; O-5 clears it in its own. While
it is set, no Upload Plan is prepared. The coordinator recomputes the Comparison from the stored data alone (no network
request) and commits it with O-5 at the next start and whenever it finds the marker set. A plan is therefore always
prepared from statuses that belong to the stored copy and cursor it captures.

The same marker covers a change that the specification follows with statuses given again, or Transfers detected again,
from stored data (UC-009 BR-015, UC-010 step 5), and a Transfer Decision that releases a Transfer Leg or dissolves
another Transfer (UC-005 A3 step 4, BR-016): the storage operation of the change (ADR-002 §3 O-13) sets
`comparison_pending` in its own transaction, and the coordinator concludes from the stored copy and commits with O-5
within the same operation, or at the next start when Slussen stopped in between. No Budget is read for it, and
`budget.last_read_at` stays as it is. A plan that replaces an open one after such a Transfer Decision (§5) is prepared
only after these conclusions, since preparation waits for the marker (§3). The join of UC-005 BR-005, the removal of a
Transfer the joining Bank Transaction leaves and the new detection of that Transfer's other Transfer Leg are part of
one O-5, so no marker is needed between them. While a Budget owes a read of its read period
(`budget_read_state.period_read_owed`, UC-003 BR-016), no conclusion from stored data changes the Transaction Statuses
of its Bank Transactions: the change that owes the read sets no `comparison_pending` of its own, and a conclusion that
clears a marker set for another reason, or follows a UC-009 change, leaves that Budget's statuses as they are, and a
Review Decision or Transfer Decision on it is refused (UC-004 A12, UC-005 A11); only a Comparison that reads the
Budget, with its period, gives them again. The flag is set for every Budget with a `change_cursor`, served or not.

### 4. Preparation: the immutable write set and retries

Preparation is one storage operation (ADR-002 §3, O-6). It computes everything the Upload will send and stores it, so
that nothing is decided while writing:

- one `upload_plan` record (entity model) with `state` Awaiting Confirmation, `expires_at` = `prepared_at` + the
  Upload Plan lifetime (10 minutes by default, an Operator Setting, NFR-003), and the counts and totals;
- one `eligible_transaction` record per Eligible Transaction (entity model);
- one `upload_plan_item` record per write (technical, ADR-002 §2), of one of two families with separate rules:
  - **transaction-send items**, write kind `Create` or `LinkedTransfer`, with the exact payload: Budget Account,
    Import Identifier, `occurrence`, date, amount, payee and memo already shortened (UC-006 BR-015), Cleared, for
    `LinkedTransfer` the other Budget Account and `clear_counterpart` (the clearing intent, true only when both Transfer
    Legs are present, Upload as Cleared is on and the Budget App supports the Cleared marker,
    `ELIGIBLE_TRANSACTION.clear_counterpart`), and, for a retry, the `sent_record_id` it reuses with the outcome and
    the `sent_at` that record had. Only these get a Sent Record (§6 step 6);
  - **clearing items**, write kind `ClearCounterpart`, naming an existing Transfer Counterpart (its `id` and Budget
    App reference) that a Comparison reconciled from the stored links and that is still uncleared: the counterpart of
    an earlier Lonely Transfer whose other side has arrived (UC-006 BR-010), or one whose clearing failed before
    (A11). They carry no Import Identifier and never touch a Sent Record (B-02);
- the inputs the check before writing compares (§6): the `state_version` of `coordinator_state` and the
  `ChangeCursor` of the plan's one Budget (an Upload Plan has one Budget, `UPLOAD_PLAN.budget_id`, and a Transfer never
  crosses Budgets, UC-005 BR-004), both in the header row of `upload_plan_item` (ADR-002 §2). There is no configuration fingerprint any more: the configuration (served
  Budgets, Bank Accounts, Account Mappings, Start Dates, Operator Settings) is stored data whose every change raises
  `state_version`, and service credentials cannot change while a plan is open (§2; S-23, S-24).

The counts, totals and the list shown to the Operator (UC-006 step 3) are computed from these items, so the plan shown
is the plan written; `counterpart_count` counts the clearing items plus the `LinkedTransfer` items whose
`clear_counterpart` is true. `upload_plan_item` records are only ever inserted by O-6; no storage operation updates them.

Which send each Eligible Transaction becomes (this is what makes a retry possible, A-01):

| The Bank Transaction's Sent Record for its current occurrence | Item |
|---|---|
| none | a new send: `occurrence` 0, the Bank Transaction's own Import Identifier, the Budget Account of its current Account Mapping |
| none, with Re-upload (S-B-107, proposed) | a new send in the Bank Transaction's own shape, a linked transfer when its Transfer still holds both Transfer Legs (UC-004 BR-009), with the next free occurrence, 1 or more, and its Import Identifier (ADR-008 §5), to the Budget Account of the current Account Mapping; occurrence 0 would never use up the decision |
| Rejected (UC-006 A9) | a retry of that Sent Record: same Import Identifier, the Budget Account of its current Account Mapping (UC-006 BR-020) |
| Not Yet Known or Unknown, and the Budget App refuses a reused Import Identifier | a retry of that Sent Record (UC-006 BR-007), whatever the Upload Window and the Start Date (UC-006 A8), sent as the record was (`sent_as_transfer`, to the same other Budget Account) |
| Not Yet Known or Unknown, the Budget App does not refuse a reused Import Identifier, and the Review Decision is Import Anyway decided after that Sent Record's `sent_at` (S-B-106, proposed) | a retry of that Sent Record (UC-004 BR-008); O-7 renews `sent_at`, so one decision allows one resend |
| Not Yet Known or Unknown otherwise | not eligible; the Bank Transaction waits for the Operator's Review Decision |
| Written or Already Present, with a Re-upload decision; or Operator Set Aside (the Operator's "it is not" of UC-004 A13) with its Re-upload decision, sent as an ordinary transaction | a new send with the next free occurrence and its Import Identifier (ADR-008 §5), to the Budget Account of the current Account Mapping; Operator Confirmed offers no Re-upload (UC-004 BR-001, S-B-107, proposed) |
| Written or Already Present otherwise | not eligible (UC-006 BR-006) |

A retry of a Sent Record whose outcome is Not Yet Known or Unknown uses the Budget Account recorded in its Sent Record,
also when the Operator has moved the Account Mapping since (UC-009 BR-003: a Sent Record whose outcome is unknown at
the move keeps its Budget Account, and any later send of it goes there), because the Budget App may already hold it
there and only that Budget Account refuses its reused Import Identifier; the Budget App's refusal of it leaves it
Unknown, never Rejected (§6 step 7, UC-006 BR-020). Such a retry is an item only of a plan of
that Budget Account's Budget, also when its Bank Account is now mapped into another Budget or into none (under
UC-006 BR-002 every Upload Plan covers one whole Budget, so `UPLOAD_PLAN.bank_account_id` is empty); every other plan
holds no item for it, whichever row of the table applies, and the Bank Transaction stays Outcome Unknown (UC-006
BR-007). A plan of a Budget that is not served
holds none, so such a send then waits for the read of UC-003 step 1 to settle it, or for the Operator to serve that
Budget again. A retry of a Rejected Sent Record goes to the
Budget Account of the Bank Account's current Account Mapping, also after a move (UC-006 BR-020, O-P2-34 (1)): the
Budget App refused it, so it holds it nowhere (a refusal because the Import Identifier is already held is
`AlreadyPresent`, never `Rejected`, ADR-001 §4.2.1 F-2), and moving the mapping is often the Operator's fix for the
rejection. The retry keeps its Import Identifier, which no Budget Account holds, and it reuses and updates its one
Sent Record rather than inserting a new one: O-7 sets the record's Budget Account to the item's (ADR-002 §4 step 2),
so the record always names the Budget Account it was last sent to, and the unique Import Identifier per Budget Account
holds. While the Bank Account has no Account Mapping, a Rejected Sent Record yields no item (UC-009 A11). A move or
removal, and identifying the Bank Account again, needs the Operator's confirmation only while a Sent Record of the Bank
Account's transactions with the mapping's Budget Account, also one sent through an earlier mapping to it, has an
outcome other than Rejected; the confirmation states that number and, separately, the number of Rejected ones. When
every one is Rejected, nothing was written and O-13 acts without asking; mapping a Bank Account that has no mapping
never asks (UC-009 A6-A8, A11, BR-003, BR-007; ADR-002 §3). A
transaction with a Sent Record whose outcome is Written or Already Present never becomes a new send because of a move
(UC-003 BR-021); only a Re-upload decision sends it again, to the current Budget Account under a new Import
Identifier.

A Bank Transaction of a Bank Account without an identifier key (`BANK_ACCOUNT.import_identifier_key` empty) yields no
item of any kind: no Bank Transaction is ever sent under an Import Identifier of version 1 (ADR-008 §2a, UC-008
BR-006). One plan never holds an ordinary item of a Bank Transaction that is, for this plan, the side not settled of one of its
`LinkedTransfer` items (in the other Budget Account that item names, with the amount of that side): it yields no item,
and after the Upload it is Needs Review by UC-005 BR-010, so that the linked transfer and an ordinary create never
write the same money into one Budget Account.

Budget App capabilities are resolved here, never while writing (A-10):

- When the Budget App plug-in declares no linked Transfers, each Transfer Leg that would be written as a linked
  transfer is planned as a `Create` item instead, the other Transfer Leg stays an ordinary Bank Transaction that is
  planned too when it is eligible (UC-006 A10), and the plan's counts say so.
- When it declares no Cleared marker, every item is uncleared, the plan states that its transactions arrive
  uncleared, and it has no `ClearCounterpart` item (UC-006 BR-008, BR-016).
- A `ClearCounterpart` item names only a Transfer Counterpart that the Comparison reconciled from the stored links
  (ADR-001 §4.2.3, ADR-002 §3 O-5), never one taken from the answer to a write. A counterpart that a `LinkedTransfer`
  item of this plan will create has no reference yet; its clearing is the item's `clear_counterpart` intent, resolved
  by the defined read of §6 step 8 (B-01).

A plan is prepared from the stored statuses of the Comparison its preparation ran (§3), or, for a plan that replaces an
open one (§5), of the latest completed Comparison (§3a); the read and the checks at confirmation (§6) are what make sure
they are still current. **Date-dependent eligibility is decided here, once
(UC-006 BR-018):** the coordinator takes the date from `Clock` at preparation (the date of `prepared_at`) and applies
the Upload Window, the file upload window, the Start Date of each Bank Account and the Lonely Transfer grace period
with that date. The items it stores are the plan; a change of date while the plan awaits confirmation changes none of
them, and nothing rechecks them before writing. Eligibility is UC-003 BR-014 as those statuses give it: in
particular, a Transfer one of whose Transfer Legs is Needs Review (for any reason) or Possible Import By Other Path and
has no Review Decision yields no item at all, neither through that Transfer Leg nor through another, until each such
Transfer Leg has a Review Decision (UC-005 BR-013, UC-004 BR-009). When one is Already Present, the whole Transfer
counts as already in the Budget App and yields no item; otherwise, when one is Defer, the whole Transfer stays out;
when every one is Import Anyway, the Transfer is planned by the rules above (S-17).

### 5. While the plan is open

- A Review Decision or Transfer Decision is stored and the plan is replaced by a newly prepared one, with a new expiry,
  in one exclusive step (UC-006 A3, UC-004 A8). The old plan becomes Cancelled. The new plan is prepared from stored
  data without a read of the Budget App (the check of §6 step 4 compares against the cursor the old plan captured, which
  the new one keeps), and only after the conclusions that the decision owes from stored data are committed (§3a): while
  `comparison_pending` is set, no plan is prepared or confirmed, and a confirmation meets the raised `state_version`
  (§6 step 2) in any case. When Slussen stops in between, the next start sets the plan Expired before it concludes the
  pending Comparison (§8).
- Cancelling or leaving the plan's screen (UC-006 A2, BR-019) sets the plan to Cancelled and the mode to Normal;
  leaving is the same cancel command, sent by the UI when the screen is left. A Cancelled plan is never shown or
  confirmed again, and a new request prepares a new plan.
- When `expires_at` passes, the coordinator sets the plan to Expired and the mode to Normal (UC-006 A4). Confirmation
  checks the expiry again, so a timer that did not fire changes nothing.

### 6. Confirmation: the check before writing, the Sent Record, writing and clearing

Confirmation runs as one operation in this order; any failure before step 6 writes nothing to the Budget App:

1. **Admission.** The mode is Plan Open for exactly this plan, the plan's `state` is Awaiting Confirmation, and the
   current time is before `expires_at`. Otherwise: Expired (A4/A5) or refused as a second confirmation.
2. **Local state unchanged.** `coordinator_state.state_version` equals the plan's captured value. Every storage
   operation that changes something a plan depends on (Bank Transactions and their statuses, Review Decisions and
   Transfer Decisions, Account Mappings, Operator Settings, Transfer Descriptions, the stored Budget App copy, Sent
   Records, Transfer Counterparts, served Budgets, Bank Accounts with their Start Dates) raises `state_version` in its
   own transaction (ADR-002 §3). Different: the plan becomes Changed Before Writing (A5).
3. **Configuration unchanged.** Since S-23/S-24 the configuration is stored data covered by step 2; nothing else is
   compared here. (Service credentials cannot change during Plan Open, §2.)
4. **Budget App unchanged.** For the plan's one Budget, the reader is asked for the changes since the plan's
   captured `ChangeCursor`. When the answer holds no changed transaction, the Budget App is unchanged, also when its
   cursor moved for another reason, nothing of the answer is stored, and confirmation goes on at step 5. When it holds
   at least one changed transaction, in any Budget Account of that Budget, the plan becomes Changed Before Writing,
   the answer is stored with its cursor (O-4, which marks the Comparison pending) and the Comparison is recomputed and
   committed (O-5, §3a) before the Operator returns to review, so the statuses shown are current (A5). A failed read is
   A6.
5. **Expiry at the transition to writing (UC-006 step 5, BR-003, A5; NFR-003; B-07).** After the read of step 4, the
   coordinator takes the current time once from `Clock` as `now` and checks that it is before `expires_at`; otherwise
   the plan becomes Expired and nothing is written. The same `now` is passed to O-7, which repeats the expiry check
   inside its transaction; the plan is therefore confirmed only at a moment before its expiry, and writing starts
   right after that commit. No date-dependent eligibility is rechecked: it was decided at preparation (§4, UC-006
   BR-018), and steps 2 to 4 are the only other checks before writing (BR-004).
6. **Sent Record before send.** One storage operation (O-7, ADR-002 §4), for the transaction-send items only: inserts
   a Sent Record with outcome Not Yet Known for every new send; for every retry, updates the reused Sent Record
   (outcome Not Yet Known, `upload_plan_id` of this plan, `sent_at`, date and amount sent, how it is sent
   (`sent_as_transfer`), and the Budget Account of the item, which differs from the stored one only for a retry of a Rejected send after a move, §4) only if its
   outcome is still the one captured at preparation; records the first send through each Account Mapping that a new
   send or a retry of a Rejected send goes through (`first_sent_at`, UC-009 BR-003); sets the plan to Confirmed; and sets
   the mode to Uploading. Clearing items get no Sent Record and change none (B-02). All or nothing. A failure is
   UC-006 A7 (nothing sent, plan discarded, mode Normal).
7. **Write.** `slussen.core.upload.UploadExecutor` sends the transaction-send items of the plan, and only those, per
   Budget Account (UC-006 BR-012), through the write permit of §7. Each reported result is stored per Budget Account
   (O-8): Created and Already Present become Written and Already Present with the Budget App reference; Rejected keeps
   the transaction available for a retry, which goes to its current Account Mapping (A9, BR-020); a timeout, a lost connection or a cancelled request becomes Unknown (A8,
   NFR-016). An item answered `NotSent` was certainly not sent: its Sent Record gets back the outcome and the `sent_at` its item kept from the plan's preparation (`reused_outcome`, `reused_sent_at`) and the item's Budget Account, and nothing more (a new send's Sent Record, which had none before, is deleted, so that it is eligible again as a first send), and the reason is shown with the outcome (O-8); `first_sent_at` set by step 6 for it is emptied again when nothing this plan sent went through that Account Mapping (S-B-129). A Sent Record of the plan whose `sent_at` is earlier than the plan's preparation therefore tells the outcome read back that the item was not sent. The core records as not sent, in the same way, every item that was certainly in no request because the Upload stopped first (S-B-125).

   A retry of a send that was not settled that the Budget App refuses is recorded Unknown with the reason shown, never
   Rejected, since its earlier request may have been stored (UC-006 BR-020). When a call answers `CredentialsRefused`
   or `StoppedByGate`, no item of it was in a request (ADR-001 §4.2.4) and each is recorded as not sent; when it answers
   `CredentialsRefusedOnSending`, each item is recorded by its own outcome, Unknown for one that was in the refused
   request. A refusal of the credentials is recorded as
   UC-014 BR-005 says, and nothing more is sent in this Upload: the items of the Budget Accounts not sent yet, and those
   of a call the write permit refused (§7), were in no request and are
   recorded as not sent too, step 8 sends nothing, and the Comparison of step 9 is UC-006 A12 when it cannot read.
   Unknown stays for an item whose request may have arrived: no answer or one that settles nothing, a call that failed in
   a way its contract does not name, an item of a refused list whose sending one by one stopped, and every item of a
   process that ended (§8). Each
   such item keeps its Budget Account and is resent only under its Import Identifier (§4).
8. **Clear (UC-006 step 10, BR-009, BR-010, A11; B-01, B-02).** Only what the confirmed plan states is cleared:
   - For each `LinkedTransfer` item whose `clear_counterpart` is true and whose result in step 7 was Created, the
     counterpart is resolved by one defined read: `BudgetAppReader.readTransaction(budgetReference, legReference)`
     (ADR-001 §4.2.1 F-3) returns the created leg with its `transferLink`, and a second `readTransaction` of the transaction it names gives
     that one's Budget Account and amount. The counterpart is cleared only when that
     link names a transaction in the item's other Budget Account whose amount is the opposite of the leg's; then
     `markCleared` is sent through the write permit, unless that read shows the counterpart cleared already (S-B-119).
   - For each `ClearCounterpart` item, the Transfer Counterpart it names is read by `readTransaction` right before:
     found in the item's Budget Account and uncleared, `markCleared` is sent for it; found there cleared already, no
     write is sent; not found there, or the read not answered, nothing is written now (a refusal of the token ends the
     clearing as `CredentialsRefused`).
   - S-B-119: a counterpart that a read right before shows cleared, a Budget App's settled marker included (YNAB's
     reconciled), is recorded Cleared without a write, since marking it would take a settled one back to cleared
     (E-10 (28)). YNAB offers no write that applies only to an uncleared transaction, so a settling done in the second
     between that read and the write can still be lost.
   - Each clearing result is stored by O-14 (ADR-002 §3): a new Transfer Counterpart is recorded with the leg's Sent
     Record, its Budget App reference and `state` Cleared or Uncleared; an existing one gets `state` Cleared and
     `cleared_at`, or stays Uncleared. No clearing ever inserts, resets or changes a Sent Record.
   - When the leg's result was Already Present, Rejected or Unknown, or the read finds no matching link, or
     `markCleared` fails or its answer is lost, nothing is cleared now. The next Comparison reconciles the Transfer
     Counterpart from the stored links and its stored `cleared` value (ADR-002 §3 O-5, S-12), and the next Upload Plan
     of the Budget includes a `ClearCounterpart` item for it while it is uncleared and Upload as Cleared is on (A11).
   - S-B-131: when the copy, read by the Comparison of step 9, shows that the Budget App matched the created leg to a
     transaction it already held (`matched_reference`, ADR-001 §4.2.3) and no Transfer Counterpart is recorded for it,
     the outcome, read back too, says that and that nothing is cleared, in place of the next plan. While that Comparison
     has not run, it is not known, and the outcome reads as before.
9. **Compare.** The Comparison of the Budget follows (step 11): O-4 stores the read with its cursor, O-5 commits the
   statuses (A12 keeps the outcomes when the read fails).
10. **Finish.** O-9 records the end and sets the mode to Normal (step 12).

An Unknown outcome is never written as success. Whether it is sent again is decided only at the next preparation, by
the table of §4.

### 7. The write permit

The plug-in's `BudgetAppWriter` (ADR-001 §4.2) is handed by `CompositionRoot` to `slussen.core.upload` only, where it
is wrapped at once in `AdmittedBudgetAppWriter`. Every call of the wrapper takes a `WritePermit` that the coordinator
issues only in mode Uploading, for the plan being written, to `UploadExecutor`; it is valid from the commit of O-7
until O-9, for steps 7 and 8 of §6. Before calling the plug-in, the wrapper checks the permit and that the call
belongs to the plan: a `create` for a transaction-send item of the plan, a `markCleared` for a `ClearCounterpart`
item of the plan, or a `markCleared` for the counterpart resolved in step 8 for a `LinkedTransfer` item of the plan
whose `clear_counterpart` is true. Otherwise it sends nothing and fails the call. A Scheduled Fetch, a facade or any
other path that reaches upload code therefore cannot write: no permit exists outside steps 7 and 8 of a plan the
Operator confirmed. The static rules K-05 and B-04 (ADR-001 §6) keep the raw writer out of other code; this permit is
the runtime guarantee behind them (A-19).

### 8. Process death and restart

At every start, after the start sequence of ADR-002 §6 has finished and before any operation is admitted, the
coordinator reads `coordinator_state` and handles it in this order, the mode first:

- **Plan Open:** the plan becomes Expired (its confirmation screen no longer exists) and the mode Normal. The Operator
  prepares again.
- **Uploading:** nothing is sent again on its own. Sent Records of that plan that are still Not Yet Known become
  Unknown; the next Comparison settles every one whose Import Identifier its Budget Account holds (UC-003 BR-017), and
  the others follow §4 at the next preparation. Clearings not stored as Cleared stay uncleared; the next Comparison
  reconciles their Transfer Counterparts and the next plan clears them (UC-006 A11). The mode becomes Normal. In the
  same commit the Comparison marker is set (S-B-121), so that the statuses are given again from stored data at this
  start (**Comparison pending** below) and the lists show those sends Outcome Unknown at once, not the statuses of the
  last Comparison.
- **A start that opens a First Upload Matching** (ADR-002 §6) resets the mode to Normal in the same way, because
  `coordinator_state` came from older data.
- **Comparison pending** (§3a): the Comparison is recomputed locally and committed (O-5) before preparation is
  admitted.
- A deferred Scheduled Fetch is not started by the start: `scheduled_fetch_deferred` stays set until a Scheduled Fetch
  starts, by the next run of the Fetch Schedule or when the mode returns to Normal in a running process (§2).

### 9. Tests that prove it

In `:core`, against fakes: every row of the admission table; a Fetch running when preparation is asked; a decision
during Plan Open replacing the plan; a second confirmation refused; expiry at confirmation without the timer; expiry
reached during the read of step 4 (B-07); a plan prepared before a change of date and confirmed after it, holding a
transaction that would be outside the Upload Window and a Lonely Transfer whose grace period would have ended on the
new date, writes exactly its items, while its expiry still applies (UC-006 BR-018); each check of §6 failing; the retry
table of §4 for both values of the reuse-refusal capability; after a move of the Account Mapping, a retry of a
Rejected send planned and recorded for the new Budget Account (with `first_sent_at` set there) and a retry of an
Unknown send planned for the recorded one (O-P2-34 (1)); a move, a removal and an identification again of an Account Mapping whose Sent Records
are all Rejected accepted without the Operator's confirmation, and refused without it once one of them is Written,
Already Present, Not Yet Known or Unknown, also after the mapping was removed and mapped again to the same Budget
Account (UC-009 BR-003, BR-007); a plan with a retry and a new send together; a plan whose
Transfer has both Transfer Legs present and is cleared in the same Upload, and the same with the leg's answer lost
(B-01); a Transfer with a Transfer Leg that is Needs Review or Possible Import By Other Path, yielding no item from
either side until every such Transfer Leg is decided, and each outcome with the precedence Already Present, Defer,
Import Anyway (S-17); a plan with only `ClearCounterpart` items, which inserts and resets no Sent Record (B-02); a Comparison
interrupted between O-4 and O-5, after which preparation is refused until O-5 is committed (B-04); a Scheduled Fetch
calling upload code and the wrapper refusing it; leaving the plan's screen cancelling the plan as the cancel command
does (UC-006 BR-019); a restart in each mode. In `:persistence`, the instrumented crash
tests of O-4 to O-9 and O-14 (ADR-002 §3). Device and live evidence that must pass before the first slice that uploads
is listed in ADR-005 §7.

## Consequences

- One operation at a time is simpler to prove than fine-grained locks. The cost: a decision made while a Fetch runs
  waits for it, at most for the Fetch's requests, each bounded by the request timeout (30 seconds by default, an
  Operator Setting, NFR-016).
- Exactly once now has a precise scope (S-05): Slussen never sends again what the Budget App confirmed, and resends an
  unknown outcome on its own only to a Budget App that refuses a reused Import Identifier. With any other Budget App,
  the Operator decides. Sending a Rejected transaction to a moved Account Mapping does not weaken this: the Budget App
  refused it, so no Budget Account holds it, and its one Sent Record then names where it was sent.
- The check before writing is strict: any change in a Budget since preparation, also in a Budget Account the plan
  does not touch, makes the plan Changed Before Writing. That can ask the Operator to prepare again more often than
  strictly needed; it never writes against a changed Budget.
- An Upload Plan never survives a restart. A crash while writing leaves Unknown outcomes that the Comparison settles.
- The Sent Record's `upload_plan_id` names the latest plan that sent it; earlier attempts are in the Decision Journal.
- A plan confirmed a moment before its expiry can still be refused at the last step when its expiry passes during the
  read; the Operator then prepares again. A change of date never refuses it (UC-006 BR-018): a transaction that left
  its window after preparation is written as the plan showed, and the next Comparison gives statuses from its own date.
- Clearing a new Transfer Counterpart in the same Upload costs one extra read of the created leg per such Transfer.
  When that cannot be done safely, the clearing waits for the next plan instead of guessing (UC-006 A11).

## Alternatives

- **Disabling buttons while a plan is open.** Rejected: it does not stop a Fetch already running, a worker, or a
  callback (A-08).
- **Fine-grained locks per Bank Account or per Budget.** Rejected: more parallelism than a household needs, and much
  harder to prove.
- **Inserting a new Sent Record for each attempt.** Rejected: it breaks the entity model's unique Import Identifier per
  Budget Account, which is what makes a retry recognisable (A-01).
- **Keeping a Rejected send's recorded Budget Account after a move.** Rejected by the Operator (O-P2-34 (1)): nothing
  was written, so there is nothing to protect there, and the move is often what fixes the rejection.
- **Keeping an open plan across a restart.** Rejected: the confirmation screen is gone and the plan's inputs may be
  stale; preparing again is cheap.
- **Resuming an interrupted Upload automatically at start.** Rejected: it would write without the Operator present, and
  the outcome of the interrupted sends is unknown.
- **Deciding the Transfer fallback while writing.** Rejected: it would write something other than the confirmed plan
  (A-10).
- **Taking the counterpart reference from the answer to the write.** Rejected (B-01): the answer can be lost, and the
  contract does not promise it; the defined read of the created leg's link is the same source the Comparison uses.
- **Giving clearings a Sent Record.** Rejected (B-02): a clearing sends no Bank Transaction; a Sent Record for it would
  misstate what was sent and could interfere with the protection against duplicates.
- **Committing the Comparison's read and its conclusions in one transaction.** Not chosen: the marker of §3a gives the
  same guarantee while keeping the network read outside any transaction; the conclusions are recomputed from stored
  data alone.

## AIUP guidance

- No AIUP skill covers concurrency, operation admission or crash recovery on a device; the stack plugins assume a
  server with database transactions per request. This ADR is project-made. The use cases name the rules (UC-006
  BR-004, BR-005, BR-007, BR-017); the protocol that enforces them is construction's.
- The technical tables `coordinator_state` and `upload_plan_item` are outside the entity model, like the Budget App
  read cursor, which the Operator's answer to O-P1-03 keeps technical; ADR-002 §2 lists them.

## Review findings addressed

- A-01: §4 (retry reuses the Sent Record and its Import Identifier), §6 step 6 (insert only new sends, update reused
  ones with a compare of the captured outcome, association with the new plan).
- A-08: §1-§3 (one coordinator, admission per mode, deferred Scheduled Fetch, outstanding Consent Request), §4 (the
  immutable write set and captured inputs), §5-§6 (decisions, expiry, duplicate confirmation, the checks before
  writing), §8 (process death).
- A-02 and A-03 (with S-05, S-06): §3 (no plan while a Recovery Check is open), §4 and §6 (automatic resend only
  with the reuse-refusal capability, otherwise the Operator's decision).
- A-10: §4 (fallbacks resolved into the visible plan before confirmation).
- A-19: §7 (runtime write permit behind the static rules).
- B-01: §4 (`clear_counterpart` intent on the `LinkedTransfer` item), §6 step 8 (the counterpart resolved by the defined
  read of the created leg, then cleared within the same Upload; otherwise left for the next plan), §7.
- B-02: §4 (two item families), §6 steps 6 and 8 (clearing items get no Sent Record; results stored by O-14), §7 (the
  permit covers writing and clearing, steps 7-8), §8.
- B-04: §3a (Comparison-pending marker set by O-4, cleared by O-5, blocking preparation; local recompute), §3, §6 step 4,
  §8.
- B-07: §6 step 5 (expiry rechecked with one `now` after the network read and repeated inside O-7), §9. Its
  date-dependent part is reversed by S-18 (see below).
- S-12: §3a and §6 step 8 (reconciliation and clearing use the stored links and Cleared values).
- C-01 (final check, with S-16): §4 (a Transfer with a Transfer Leg under review for a Slussen Unsupported Format
  resemblance yields no item until the Review Decision on that Transfer Leg).
- S-17: §4 (any doubtful Transfer Leg holds its whole Transfer; outcomes and precedence of UC-005 BR-013), §9.
- S-18 (O-P2-16, UC-006 BR-018): §4 (date-dependent eligibility decided once at preparation from the coordinator's
  date), §6 step 5 (only the expiry is checked there; the date recheck is removed), §9 (a plan prepared before a change
  of date and confirmed after it writes exactly its items), Consequences.
- S-20 (UC-006 A2, BR-019): §2 (the confirm/cancel row includes leaving), §5 (leaving the plan's screen is the cancel
  command; the plan becomes Cancelled), §9 (test).
- S-23/S-24 (2026-10-16, re-checked externally 2026-10-18): §2 (UC-009 changes, UC-013 and UC-014 refused while a plan is open or an
  Upload runs), §4 (no configuration fingerprint; a new send goes to the current Account Mapping; a retry keeps its Sent
  Record's Budget Account after a move, UC-009 BR-003, UC-003 BR-021), §6 steps 2, 3 and 6 (configuration is stored data
  under `state_version`; `first_sent_at` instead of a lock).
  - O-P2-34 (1) (2026-10-16, the Operator): Context, §4 (the retry table and the paragraph after it: a retry of a
    Rejected send goes to the current Account Mapping, keeps its Import Identifier and updates its Sent Record's Budget
    Account; the unknown-outcome rule is unchanged), §6 steps 6 and 7, §9, Consequences, Alternatives; UC-006 BR-020,
    UC-009 BR-003, ADR-002 §4.
- Mockup gate follow-up (2026-10-18): §4 and §9 (no confirmation to move or remove an Account Mapping whose Sent Records are all Rejected; UC-009 A8, A11, BR-003).
- Pre-Phase-6 review follow-up (2026-10-18): §4 and §9 (identifying again guarded like a move or removal; the guard counts Sent Records to the mapping's Budget Account also through an earlier mapping, the Rejected ones stated separately; mapping a Bank Account again never asks; UC-009 A6-A8, A11, BR-003, BR-007).
- Phase 9 acceptance (2026-10-24): S-41 (P9-17, O-P2-75; the glossary term Recovery Check renamed First Upload
  Matching, entity `FIRST_UPLOAD_MATCHING`): Status note, Context, §2 admission table, §3, §8 renamed; no protocol
  change.
- Build-out, phase W2-0 (2026-11-26): S-B-12: §2 (a Funded By or Transfer Partner kept from a Transfer Decision is
  admitted with that decision, also in Plan Open), §3a (the Comparison-pending marker also covers a change that is
  followed by statuses given again from stored data; UC-009 BR-015).
- Build-out, the review of phase W2-0 (2026-11-26): §3a (the marker also covers a Transfer Decision that releases a
  Transfer Leg or dissolves another Transfer, UC-005 BR-016; a replacing plan is prepared after the conclusions; the
  join of UC-005 BR-005 is concluded within one O-5).
- Build-out, phase W3-0 (2026-11-27): S-B-21: §3 (no Upload Plan for a Budget whose read of the read period is owed,
  UC-003 BR-016, UC-010 step 5).
- Build-out, the review of phase W3-0 (2026-11-27): §3 (the reason is shown, UC-006 A14; no read is started by the
  preparation), §3a (no conclusion from stored data changes the statuses of a Budget that owes a read of its read
  period).
- Build-out, phase W4-0 (2026-11-28): S-B-61: §3 (an admitted preparation first reads and compares the plan's
  Budget, then prepares from that Comparison; a failed read prepares nothing, UC-006 A15), §4 (the statuses a plan
  starts from); S-B-63: §6 step 7 (`CredentialsRefused` or `StoppedByGate` while writing: Unknown, never Rejected,
  nothing more sent); S-B-68: §4 and §6 step 4 (one Budget per plan; an answer with no changed transaction is
  unchanged); S-B-69: §2 (every way a pause ends starts a deferred Scheduled Fetch), §5 (a replacing plan prepared from
  stored data after the decision's conclusions), §8 (the mode handled before a pending Comparison).
- Build-out, the review of phase W4-0 (2026-11-28): §4 (a send that is not settled is retried only by a plan of its
  Budget Account's Budget, UC-006 BR-007), §6 step 4 (what is stored with and without a change, in two sentences).
- Build-out, the second review R1 of the Upload protocol (2026-11-28): S-B-81: §6 step 6; S-B-85, S-B-86: §4 (the retry table, a refusal of a retry Unknown), §6 step 7 (`NotSent`); S-B-87: §6 step 8 (the counterpart read).
- Build-out, the live cases of E-10 (2026-12-26): S-B-119: §6 step 8 (each counterpart read right before it is
  marked; one cleared or reconciled already is recorded Cleared without a write).
- Build-out, §7 D3 (2026-12-26), the Operator's approval: S-B-121: §8 (the restart in Uploading sets the Comparison
  marker in its own commit).
- Build-out, the fixes of the audit A1 (2026-12-26), the Operator's approval: S-B-125: §6 step 7 (an item
  that was certainly in no request is recorded as not sent, never Unknown).
- Build-out, the questions left by the audit A1 (2026-12-26), the Operator's approval: S-B-129: §6 step 7 (the
  time of sending comes back too); S-B-131: §6 step 8 (a linked transfer the Budget App matched).
