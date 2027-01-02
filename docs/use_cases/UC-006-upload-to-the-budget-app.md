# Use Case: Upload to the Budget App

## Overview

**Use Case ID:** UC-006  
**Use Case Name:** Upload to the Budget App  
**Primary Actor:** Operator  
**Secondary Actors:** Budget App  
**Goal:** Write exactly the confirmed Eligible Transactions of one Budget to the Budget App, each exactly once, and know truthfully what was written  
**Trigger:** Operator asks to upload one Budget  
**Status:** Approved  

**Requirements:** [FR-030, FR-031, FR-033, FR-034, FR-035, FR-036, FR-037, FR-038, FR-039, FR-041, FR-042, FR-044, FR-047, FR-051, FR-052, FR-053, FR-055, FR-064, FR-066, FR-074, FR-075, FR-077, FR-090, FR-094, FR-095, FR-100, NFR-001, NFR-002, NFR-003, NFR-004, NFR-010, NFR-015, NFR-016, NFR-017, NFR-022, NFR-024, NFR-025, C-009, C-011, C-012](../requirements.md)

## Preconditions

- The Bank Transactions have Transaction Statuses from a Comparison (UC-003).
- Every Bank Account in the chosen Budget has an Account Mapping.

## Main Success Scenario

1. Operator asks to upload one Budget.
2. Unless a First Upload Matching is open (A13) or the Budget owes a read of its read period (A14), Slussen first reads the Budget from the Budget App and compares its Bank Transactions (UC-003 steps 1 to 6, for that Budget only), so that the plan starts from what the Budget App holds now, and then prepares an Upload Plan from the Eligible Transactions in that scope on the current date (BR-018) and, while Upload as Cleared is on, from the Transfer Counterparts to be marked Cleared (BR-016), records it in the Decision Journal (UC-011 BR-001), and pauses other work while the plan awaits confirmation (BR-005).
3. Slussen shows the Upload Plan: the Budget, the Budget Accounts, the number of transactions to create (a resend of an earlier send among them) and to send as a match for a Typed Entry, the total inflow, the total outflow, whether the transactions arrive Cleared, every Transfer Counterpart that will be marked Cleared, and when the plan expires.
4. Operator confirms the Upload Plan.
5. Slussen checks that the Upload Plan has not expired and reads the Budget App again to check that the Budget App, the Bank Transactions and the configuration are unchanged since the plan was prepared.
6. Slussen records each Eligible Transaction of the plan in the Sent Record with its Import Identifier, its Budget Account and the outcome not yet known, and records the first send through the Account Mapping of every Bank Account concerned where none is recorded yet (UC-009 BR-003).
7. Slussen sends the Eligible Transactions to the Budget App, each with its Import Identifier, marked Cleared while Upload as Cleared is on and always waiting for the Operator's approval (BR-008), with payee and memo shortened where the Budget App requires it (BR-015), and each Transfer as one linked transfer through one Transfer Leg.
8. Budget App reports for each transaction that it was created or that it already held it.
9. Slussen records the reported outcome of each transaction in the Sent Record.
10. Slussen marks Cleared every Transfer Counterpart that the Upload Plan states, which is none while Upload as Cleared is off (BR-016).
11. Slussen compares the Bank Transactions of the uploaded Budget with the Budget App again (UC-003).
12. Slussen records the Upload with the outcome of each transaction in the Decision Journal and ends the pause.
13. Slussen shows per Budget Account which transactions were written, which were not and which have an unknown outcome.

## Alternative Flows

### A1: Nothing to Upload

**Trigger:** The scope holds no Eligible Transaction and no Transfer Counterpart to be marked Cleared (step 2)  
**Flow:**

1. Slussen shows that there is nothing to upload and prepares no Upload Plan.
2. Use case ends.

### A2: Operator Cancels or Leaves the Upload Plan

**Trigger:** Operator cancels instead of confirming, or leaves the Upload Plan's screen before confirming (step 4)  
**Flow:**

1. Slussen writes nothing, discards the Upload Plan and ends the pause (BR-005, BR-019).
2. Use case ends.

### A3: Decision Changed While the Plan Awaits Confirmation

**Trigger:** Operator changes a Review Decision or a Transfer Decision while the Upload Plan awaits confirmation (step 4)  
**Flow:**

1. Slussen replaces the Upload Plan with a new one prepared from the changed decisions, with a new expiry.
2. Use case continues at step 3.

### A4: Plan Expires Before Confirmation

**Trigger:** The Upload Plan reaches its expiry while it awaits confirmation (step 4)  
**Flow:**

1. Slussen discards the Upload Plan, ends the pause and shows that the plan expired.
2. Use case ends.

### A5: Plan Expired or Something Changed

**Trigger:** The Upload Plan has expired, or the Budget App, the Bank Transactions or the configuration changed since it was prepared (step 5)  
**Flow:**

1. Slussen writes nothing, discards the Upload Plan and ends the pause.
2. Slussen shows why the plan no longer holds and returns the Operator to the review of the Budget.
3. Use case ends.

### A6: Budget App Cannot Be Read or Refuses Slussen's Credentials

**Trigger:** The Budget App does not answer, is unavailable, or answers that the service credentials the Operator entered are not valid or not allowed (step 5)  
**Flow:**

1. Slussen writes nothing, discards the Upload Plan and ends the pause.
2. Slussen shows that the Budget App could not be read, or the Blocked Reason "credentials refused" with the action that removes it: enter the credentials again (UC-014).
3. Use case ends.

### A7: Sent Record Cannot Be Stored

**Trigger:** Slussen cannot store the Sent Record of the plan completely (step 6)  
**Flow:**

1. Slussen sends nothing, discards the Upload Plan and ends the pause.
2. Slussen shows that the Upload did not start and why.
3. Use case ends.

### A8: Outcome Unknown

**Trigger:** The Budget App does not answer within the time limit of NFR-016 or the connection is lost before it reports the outcome (step 8)  
**Flow:**

1. Slussen records the outcome Unknown in the Sent Record for the transactions concerned and shows them as not confirmed, never as written: whether each reached the Budget App is not known; it is checked at the next read of the Budget App and sent to no other Budget Account before. A transaction that was certainly in no request, because the Upload stopped before it was sent, is not Unknown: Slussen shows it as not sent, and its Sent Record has again the outcome and the time of sending it had before the Upload Plan was confirmed, or is removed when there was none before (ADR-007 §6 step 7), so that it is available for Upload as before, a Review Decision that allowed its resend included (BR-007), and the outcome read back (BR-019) still shows it as not sent. When every transaction that would have been the first through an Account Mapping was not sent, that mapping has no first send again (UC-009 BR-003).
2. Slussen keeps these transactions available for Upload under the same Import Identifiers, for the same Budget Accounts and in Upload Plans of their Budgets only, when the Budget App refuses a reused Import Identifier, and otherwise holds them for the Operator's Review Decision (BR-007).
3. Use case continues at step 11.

### A9: Budget App Rejects Transactions

**Trigger:** The Budget App rejects transactions of a Budget Account, each one by itself: a refusal of a Budget Account's whole list rejects no transaction by itself, and the part of Slussen for the Budget App settles each transaction of it in the same Upload, for YNAB by sending each alone, so that only the ones the Budget App refuses are rejected (ADR-001 §4.2.4) (step 8)  
**Flow:**

1. Slussen records the outcome Rejected in the Sent Record for these transactions and keeps them available for Upload, under the same Import Identifiers and for the Budget Account of the current Account Mapping, also when the Operator moves the Account Mapping before the next Upload (BR-020).
2. Slussen shows the rejection with the Budget App's reason. The reason is never stored (ADR-001 §4.2.4): after Slussen has stopped, the outcome shows the rejection without it.
3. Use case continues at step 9 for the transactions of the other Budget Accounts.

### A10: Budget App Cannot Link a Transfer

**Trigger:** The Budget App offers no way to link a Transfer to the other Budget Account (step 7)  
**Flow:**

1. Slussen sends the Transfer Leg as an ordinary transaction.
2. Slussen keeps the other Transfer Leg as an ordinary Bank Transaction, so that it is uploaded too and not suppressed.
3. Use case continues at step 8.

### A11: Marking a Transfer Counterpart Cleared Fails

**Trigger:** While Upload as Cleared is on, the Budget App does not mark a Transfer Counterpart Cleared (step 10)  
**Flow:**

1. Slussen leaves the Transfer Counterpart uncleared, shows that, and includes it again in the next Upload Plan of the Budget. When the Comparison after the Upload shows that the Budget App matched the linked transfer to a transaction it already held (UC-005 BR-009), there is no Transfer Counterpart to clear, now or in a later Upload Plan: Slussen shows that the Budget App matched it and nothing is cleared.
2. Use case continues at step 11.

### A12: Comparison After the Upload Fails

**Trigger:** The Budget App cannot be read after the Upload (step 11)  
**Flow:**

1. Slussen keeps the reported outcomes of the Upload and shows that the Transaction Statuses will be updated at the next Comparison.
2. Use case continues at step 12.

### A13: First Upload Matching Open

**Trigger:** A First Upload Matching is open, because Slussen started from its last good copy of its Decision-Critical Data, from data restored from a device backup or from the empty data of a new installation, and the Operator has not confirmed it yet (step 2)  
**Flow:**

1. Slussen prepares no Upload Plan.
2. Slussen shows that Uploads wait for First Upload Matching, with its explanation and the reason of its cause (UC-008 BR-009), and offers to start First Upload Matching (UC-008 A9).
3. Use case ends.

### A14: Read of the Read Period Owed

**Trigger:** The Budget owes a read of its read period, because it gained a Budget Account (UC-013) or an Operator Setting made its read period longer (UC-010 step 5) since its last read, and that read has not succeeded yet (UC-003 BR-016) (step 2)  
**Flow:**

1. Slussen prepares no Upload Plan.
2. Slussen shows that the Budget must be read from the Budget App first and why, and offers to read it and compare (UC-003).
3. Use case ends.

### A15: Budget App Cannot Be Read Before the Plan

**Trigger:** The read of the Budget before the plan fails, or the Budget App refuses Slussen's credentials (step 2)  
**Flow:**

1. Slussen prepares no Upload Plan, writes nothing and keeps the previous Transaction Statuses of the Budget (UC-003 A1, A2).
2. Slussen shows that the Budget App could not be read, or the Blocked Reason "credentials refused" with the action that removes it (UC-014), and offers to ask again.
3. Use case ends.

## Postconditions

### Success Postconditions

- Every confirmed Eligible Transaction exists exactly once in its Budget Account in the Budget App, marked Cleared exactly when Upload as Cleared was on, and waiting for the Operator's approval.
- The Sent Record holds every transaction sent, with its Import Identifier, its Budget Account and its confirmed outcome.
- For every Account Mapping through which a transaction was sent, the time of its first send is stored, and its Sent Records ensure that it is moved or removed only with the Operator's confirmation (UC-009 BR-003).
- Every Transfer Counterpart the plan stated is marked Cleared.
- The Upload Plan and the Upload are recorded in the Decision Journal, unless the Decision Journal is switched off.
- Other work is available again.

### Failure Postconditions

- Nothing is written without a confirmed Upload Plan that has not expired and still matches the Budget App, the Bank Transactions and the configuration.
- Nothing is sent that is not first recorded in the Sent Record.
- No transaction is shown as written unless the Budget App confirmed it.
- No Bank Transaction whose Sent Record shows it written or already present is sent again, except by a Re-upload decision.
- No existing Budget App Transaction is changed, except that a Transfer Counterpart created by Slussen's own Upload is marked Cleared while Upload as Cleared is on.
- No Upload Plan stays open after the use case ends, so other work is available again.

## Business Rules

### BR-001: Confirmation Before Every Write

Slussen writes to the Budget App only after the Operator confirms an Upload Plan. Nothing is uploaded automatically, in the background or on a schedule; a Scheduled Fetch never prepares an Upload Plan (UC-001 BR-013).

### BR-002: Scope of an Upload Plan

An Upload Plan covers one Budget and states the Budget, the Budget Accounts, the number of transactions to create and to send as a match, the total inflow and total outflow, every Transfer Counterpart it marks Cleared, and its expiry. On the Budget tab, the Upload action is shown as a primary action only while the Budget has at least one Eligible Transaction or a Transfer Counterpart to mark Cleared; while 0 exist, the tab shows quiet "Nothing to upload" text instead of an Upload button. A Bank Account's detail screen shows no Upload Plan action (NFR-025).

### BR-003: Plan Lifetime

An Upload Plan expires when the Upload Plan lifetime has passed after it was prepared (10 minutes by default, a number the Operator can change, UC-010). Confirming an expired plan writes nothing.

### BR-004: Write Exactly What Was Confirmed

Immediately before writing, Slussen checks the Budget App, the Bank Transactions and the configuration again. When any of them changed since the plan was prepared, nothing is written, and Slussen shows why (A5). A change of date is not such a change (BR-018).

### BR-005: Other Work Pauses While a Plan Awaits Confirmation or Is Being Written

At most one Upload Plan awaits confirmation at a time. From the moment it is prepared until it is cancelled, discarded or expires, or, once confirmed, until its Upload is written, also after the Operator has left its screen (BR-019), fetching (a Scheduled Fetch that falls due starts when the pause ends), file imports, reading the Budget App (UC-003, also for a Journal Export, UC-011) and all setup are unavailable: entering, replacing or removing service credentials (UC-014), choosing Budgets and adding Bank Accounts (UC-013), Account Mapping changes (UC-009), granting, renewing or revoking a Bank Consent (UC-007) and changes to Operator Settings (UC-010). While the plan awaits confirmation, only confirming, cancelling and changing Review Decisions or Transfer Decisions are allowed; while its Upload is being written, Slussen shows that setup is paused until the Upload is written. Looking at the import status stays available.

### BR-006: Exactly Once Through the Sent Record

Slussen records each transaction in the Sent Record before it is sent, and never sends again a Bank Transaction whose Sent Record shows that the Budget App created it or already held it, even after a retry, timeout, crash, reinstall or re-mapping of a Bank Account. This is the guarantee Slussen gives on its own. The one case it cannot settle alone is a send whose outcome is unknown, because a request that never arrived and one whose answer was lost leave the same Sent Record; such a send follows BR-007, and sending it again is safe only because the Budget App refuses a reused Import Identifier.

### BR-007: Unknown Outcomes Are Resent Only to a Budget App That Refuses Duplicates

A transaction with an unknown outcome is sent again automatically, as an Eligible Transaction of a later Upload Plan, only when the part of Slussen for the Budget App declares that the Budget App refuses a transaction whose Import Identifier it already holds in the Budget Account, as YNAB does (C-009, NFR-015). It is then sent under the same Import Identifier and to the same Budget Account recorded in its Sent Record, so that the Budget App refuses it if it already arrived, and only by an Upload Plan of that Budget Account's Budget, whatever its Bank Account's Account Mapping now says: in a plan of any other Budget, or while its Bank Account is now mapped elsewhere, it gives no item, its Bank Transaction stays Outcome Unknown, and it is sent to no other Budget Account while its outcome is not known. That Budget is read at every Comparison while such a Sent Record names one of its Budget Accounts (UC-003 step 1), so that its outcome can be settled. A refusal of the Budget App because the Budget Account is not in the Budget the request names is never recorded as Rejected (ADR-001 §4.2.4). With a Budget App that does not refuse a reused Import Identifier, Slussen never sends it again on its own; it waits for the Operator's Review Decision (UC-004 BR-008). In both cases a later Comparison settles the outcome when the Budget App holds the transaction (UC-003 BR-017).

### BR-008: Created Waiting for Approval, Cleared by Setting

Every transaction Slussen creates in the Budget App arrives waiting for the Operator's approval, and marked Cleared while Upload as Cleared is on (on by default, UC-010), using the Budget App's own markers (C-009). While the setting is off, or when the Budget App does not support the Cleared marker, it arrives uncleared.

### BR-009: A Transfer Is Written Through One Transfer Leg

A Transfer is written as one linked transfer through exactly one Transfer Leg, the outflow side when both Transfer Legs are present, never as two separate transactions. When both Transfer Legs are present and Upload as Cleared is on, the Transfer Counterpart is marked Cleared in the same Upload; for a Lonely Transfer, or while the setting is off, it stays uncleared.

### BR-010: Settling a Transfer Counterpart

When the Bank Transaction of the other side of an uploaded Lonely Transfer arrives, Slussen does not upload it (status Arrived As Transfer Counterpart), and, while Upload as Cleared is on, the next Upload Plan marks the Transfer Counterpart Cleared. While the setting is off, the counterpart stays uncleared and clearing is left to the Operator in the Budget App.

### BR-011: Only Own Transfer Counterparts Are Changed

Marking a Transfer Counterpart Cleared is the only change Slussen makes to an existing Budget App Transaction, only while Upload as Cleared is on, and only for a Transfer Counterpart created by a Transfer Slussen uploaded. While the setting is off, Slussen changes no existing Budget App Transaction. Slussen reads the Transfer Counterpart right before marking it and does not change one the Budget App already shows cleared, or settled by the Operator there: marking a settled transaction would take it back to merely cleared (S-B-119).

### BR-012: Failures Stay Within One Budget Account

A rejection or an unknown outcome for one Budget Account leaves the transactions written to the other Budget Accounts of the same Upload unaffected.

### BR-013: Updated Statuses After Upload

Right after an Upload, Slussen compares the uploaded Budget with the Budget App again, so that uploaded transactions are not offered for Upload again.

### BR-014: Sent Record Kept Across a Reinstall, Restore or Upgrade

The Sent Record is included in device backups, restored after a reinstall and kept on an upgrade to a newer build signed with the same key (NFR-017), together with the stored Bank Transactions, the Bank Account identifications and Account Mappings (UC-009 BR-006) and the Review Decisions and Transfer Decisions. Bank Consents with their Bank Sessions and the service credentials are not restored (UC-007 BR-005, UC-014 BR-004). After a restore, Uploads wait for First Upload Matching (BR-017).

### BR-015: Long Payee and Memo

When a payee or memo is longer than the Budget App accepts (C-009), Slussen sends it shortened to the accepted length. The stored Bank Transaction keeps the full text.

### BR-016: Upload as Cleared Applies at Preparation

An Upload Plan follows Upload as Cleared as it stands when the plan is prepared, and states whether its transactions arrive Cleared. While the setting is off, the plan lists no Transfer Counterpart to mark Cleared. Switching the setting changes only what later Upload Plans write and nothing already in the Budget App.

### BR-017: Uploads Wait for First Upload Matching

While a First Upload Matching is open, Slussen prepares no Upload Plan. A First Upload Matching opens whenever Slussen starts from data that may lack what it last recorded: its last good copy after its Decision-Critical Data could not be read, data restored from a device backup, or the empty data of a new installation. It closes only when a Comparison has run after it opened (UC-003 BR-019) and the Operator has confirmed it (UC-008 BR-009). A warning alone is not enough: Sent Records written after that data was saved are missing, and the transactions they covered are then protected against a duplicate only by the Budget App's refusal of a reused Import Identifier and by the Comparison. Damage to data that is not Decision-Critical Data, such as the Decision Journal, opens no First Upload Matching (UC-010 BR-004). The Comparison of a First Upload Matching cannot see a transaction an earlier installation, or the data before a restore or the last good copy, sent and the Operator then deleted in the Budget App, since the first read reports no deletion (UC-003 BR-016); its Bank Transaction is New and is sent again. Only the Budget App's refusal of a deleted transaction's Import Identifier stops that send, and YNAB does not document that refusal (C-009, E-10). When the Budget App does accept it, the transaction arrives once more, waiting for the Operator's approval, in place of the one he deleted and never beside a copy still there, since a copy still there holds its Import Identifier and is found by the Comparison; the explanation of First Upload Matching tells the Operator so (UC-008 BR-009).

### BR-018: Eligibility Is Fixed When the Plan Is Prepared

Which transactions an Upload Plan holds is decided once, when the plan is prepared, from the current date at that moment: the Upload Window and the file upload window (UC-003 BR-011, UC-002 BR-004), the Start Date of each Bank Account (UC-003 BR-018) and the Lonely Transfer grace period (UC-005 BR-005). While the plan awaits confirmation, a change of date changes nothing in it, and confirming writes exactly the transactions the plan showed. The plan is protected by its visible expiry (BR-003) and by the check that the Budget App, the Bank Transactions and the configuration are unchanged (BR-004). The next Comparison after the plan is written, cancelled, discarded or expired gives the Transaction Statuses from the date of that Comparison (UC-003).

### BR-019: An Upload Plan Exists Only While It Is Shown

An Upload Plan exists only while the Operator is shown it. Leaving it means going back from it or to another screen of Slussen; putting Slussen in the background or turning the screen off is not leaving, so the plan stays until it expires (BR-003), and a process that ends makes it expired (ADR-007 §8). When the Operator leaves it without confirming, Slussen discards it as on cancelling (A2): nothing is written and the pause ends. A discarded, cancelled or expired Upload Plan is never shown or confirmed again. Every request for an Upload Plan prepares a new one from the current data. Once the Operator has confirmed the Upload Plan, leaving its screen is not cancelling and changes nothing: Slussen finishes the Upload (steps 5 to 12, including the alternative flows that write nothing) and shows its outcome (step 13) when the Operator next opens the Budget or the outcome. That outcome is read back from what is stored, the latest confirmed Upload Plan of the Budget with the Sent Records and Transfer Counterparts of its transactions, until the next Upload Plan of that Budget is prepared; an Upload that a stopped process cut short shows its unknown outcomes (A8), and a reason the Budget App gave is shown only by the process that received it (A9). On the Budget tab, Slussen shows a prominent top banner leading to that outcome only while it has not yet been seen or while it holds any rejected or Outcome Unknown item; once an all-confirmed outcome has been seen, Slussen shows no top card for it and places only a subtle single-line link at the bottom of the Budget tab to inspect it again (NFR-025).

### BR-020: A Rejected Transaction Follows the Current Account Mapping

A transaction the Budget App rejected was not written, so the Budget App holds it in no Budget Account. It stays available for Upload and is sent again, under the same Import Identifier, to the Budget Account of its Bank Account's current Account Mapping, also when the Operator has moved the Account Mapping since the rejection; moving the mapping is often what fixes the rejection. Its Sent Record then names the Budget Account it was sent to. While the Bank Account has no Account Mapping, it is not offered for Upload (UC-009 A11). Rejected is recorded only for a send no earlier request of which can have been stored: a first send, or a retry of a Rejected one. The Budget App's refusal of a retry of a send whose outcome is not known leaves that outcome not known, with the reason shown, since the earlier request may have arrived (ADR-007 §6 step 7). This differs from a transaction whose outcome is unknown, which keeps the Budget Account recorded in its Sent Record (BR-007, UC-009 BR-003), and from one the Budget App created or already held, which is never sent again because of a move (BR-006, UC-003 BR-021).
