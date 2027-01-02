# Use Case: Review Doubtful Transactions

## Overview

**Use Case ID:** UC-004  
**Use Case Name:** Review Doubtful Transactions  
**Primary Actor:** Operator  
**Goal:** Give every doubtful Bank Transaction the Operator's Review Decision, so that it is proposed for the next Upload Plan, held back or recognised as already present exactly as the Operator intends and never silently  
**Trigger:** Operator selects a doubtful Bank Transaction to decide on it  
**Status:** Approved  

**Requirements:** [FR-009, FR-022, FR-023, FR-024, FR-028, FR-029, FR-038, FR-054, FR-066, NFR-002, NFR-010, NFR-024](../requirements.md)

## Preconditions

- The Bank Transactions have Transaction Statuses from a Comparison (UC-003).

## Main Success Scenario

1. Operator selects a Bank Transaction with the status Possible Import By Other Path.
2. Slussen opens an overlay over the current list showing the Bank Transaction with its date, payee, amount, Bank Account and the reason it is doubtful, together with the choices Already Present (naming the single resembling Import directly when there is only one), Import Anyway and Defer.
3. Operator chooses Already Present.
4. Slussen shows the Imports by an Other Import Path that resemble it (UC-003 BR-007), each with its date, payee, amount and Budget Account.
5. Operator selects the Budget App Transaction that is the same as the Bank Transaction, without a separate confirmation step.
6. Slussen stores the Review Decision together with the chosen Budget App Transaction, its Budget Account and its amount.
7. Slussen gives the Bank Transaction the Transaction Status that follows from the decision (BR-006) and updates the number of Eligible Transactions of the Budget.
8. Slussen records in the Decision Journal the Operator's decision together with the status Slussen had proposed.
9. Slussen closes the overlay and shows the Bank Transaction in place in the list with its updated Transaction Status.

## Alternative Flows

### A1: Import Anyway

**Trigger:** Operator chooses Import Anyway (step 3)  
**Flow:**

1. Slussen stores the Review Decision Import Anyway, and, against a reason that says never New, the Budget App Transaction that reason rests on (BR-006).
2. Use case continues at step 7.

### A2: Defer

**Trigger:** Operator chooses Defer (step 3)  
**Flow:**

1. Slussen stores the Review Decision Defer, so that the Bank Transaction stays held back (UC-003 BR-010).
2. Use case continues at step 7.

### A3: Exactly One Resembling Transaction

**Trigger:** Only one Import by an Other Import Path resembles the Bank Transaction (step 3)  
**Flow:**

1. Slussen takes that Budget App Transaction immediately when the Operator chooses Already Present, without opening a second picker step.
2. Use case continues at step 6.

### A4: Transaction Needs Review or Its Transfer Counterpart Changed

**Trigger:** Operator selects a Bank Transaction with the status Needs Review or Transfer Counterpart Changed (step 1)  
**Flow:**

1. Slussen shows the Bank Transaction with the reason it Needs Review and the choices Import Anyway and Defer. When it differs from a Bank Transaction of the same Bank Account that Slussen already sent only in its payee or memo, or only in its date by no more than the Matching Date Window, Slussen says so and shows that one, since a Source that gives no Stable Reference may have delivered the same transaction again with a changed text or date.
2. Use case continues at step 3, where the Operator chooses one of these two, or Already Present where BR-001 offers it, which continues at step 4 with the Transfer Counterparts it could be in place of the Imports.

### A5: Re-upload a Deleted Transaction

**Trigger:** Operator selects a Bank Transaction with the status Deleted In Budget App, Merged In Budget App or Decision No Longer Holds (step 1)  
**Flow:**

1. Slussen shows the Bank Transaction in the overlay with its status and the choice Re-upload, which is off, for Decision No Longer Holds beside the other choices of that status (BR-001).
2. Operator chooses Re-upload.
3. Slussen stores the Review Decision Re-upload.
4. Use case continues at step 7.

### A6: Change or Clear an Earlier Decision

**Trigger:** Operator selects a Bank Transaction that already has a Review Decision (step 1)  
**Flow:**

1. Slussen shows the current Review Decision and the choices that apply to the Bank Transaction, including clearing the decision.
2. Operator chooses another decision or clears it.
3. Slussen replaces or removes the Review Decision.
4. Use case continues at step 7.

### A7: Transaction Already Uploaded

**Trigger:** The Review Decision of the selected Bank Transaction is locked, because the Bank Transaction has been uploaded and is Already In Budget App or is a Transfer Leg that is Arrived As Transfer Counterpart (BR-004) (step 1)  
**Flow:**

1. Slussen shows the Review Decision as locked and offers no choice.
2. Use case ends.

### A8: Upload Plan Awaiting Confirmation

**Trigger:** An Upload Plan awaits confirmation when the decision is stored (step 7)  
**Flow:**

1. Slussen replaces the Upload Plan as UC-006 A3 describes.
2. Use case continues at step 8.

### A9: Unreadable Transaction

**Trigger:** Operator selects an Unreadable Transaction (step 1)  
**Flow:**

1. Slussen shows whatever fields of it could be read, its Bank Account and the reason Slussen could not interpret it, with the choice Defer only (BR-007).
2. Operator chooses Defer.
3. Slussen gives the Unreadable Transaction the status Deferred and updates the number of transactions waiting for a decision.
4. Use case continues at step 8.

### A10: Unknown Outcome Waits for a Decision

**Trigger:** Operator selects a Bank Transaction with the status Outcome Unknown that waits for a Review Decision, because the Budget App does not refuse a reused Import Identifier (step 1)  
**Flow:**

1. Slussen shows the Bank Transaction with its Budget Account, states that the Budget App never confirmed whether it arrived and that the Operator checks the Budget App before deciding, and offers the choices Import Anyway and Defer (BR-008).
2. Use case continues at step 3, where the Operator chooses one of these two.

### A11: Doubtful Transfer Leg

**Trigger:** The selected Bank Transaction is a Transfer Leg (step 2)  
**Flow:**

1. Slussen also shows its Transfer with the other Transfer Leg or the expected other side, and states that the decision applies to the whole Transfer: Import Anyway lets the Transfer Leg rejoin its Transfer, Defer holds the whole Transfer back, and Already Present counts the whole Transfer as already in the Budget App (BR-009).
2. Use case continues at step 3.

### A12: Budget Owes a Read of Its Read Period

**Trigger:** The Budget of the selected Bank Transaction owes a read of its read period, because the read period became longer or the Budget gained a Budget Account (UC-003 BR-016), or a First Upload Matching is open whose Comparison has not run yet (UC-003 BR-019), so that the reasons the Operator would decide on are not shown yet (step 3)    
**Flow:**

1. Slussen refuses the decision and stores nothing: no Review Decision, no Transaction Status, no Transfer change.
2. Slussen shows the reason and offers to read the Budget App again, which gives the Bank Transaction its Transaction Status (UC-003).
3. Use case ends.

### A13: Unknown Outcome That Cannot Be Retried

**Trigger:** Operator selects a Bank Transaction with the status Outcome Unknown whose send cannot be retried as it was sent, because the Budget of its Sent Record's Budget Account is not served or the Budget App no longer lists that Budget Account, or, since no Upload Plan sends it again as it was sent, because its Bank Account is a Retired Account, its currency is not its Budget's, it was sent as a linked transfer whose other Budget Account is not known or no longer listed, or the Budget App links no transfers (S-B-108, proposed) (UC-006 BR-007) (step 1)  
**Flow:**

1. Slussen shows the Bank Transaction with the Budget Account it was sent to, states that the Budget App never confirmed whether it arrived, that Slussen cannot send it there again, and that the Operator looks in the Budget App before deciding, and offers "It is in the Budget App" and "It is not"; while a reason that says never New applies (BR-006), the transaction may be in the Budget App, and only "It is in the Budget App" is offered.
2. Operator chooses "It is in the Budget App": Slussen records the Sent Record's outcome Operator Confirmed, which counts by itself whatever a read shows (UC-003 BR-004), so that the Bank Transaction is Already In Budget App and is never sent again; or "It is not": Slussen records the outcome Operator Set Aside, a settled send that is read no more, counts in no lock (UC-009 BR-003, UC-005 BR-008) and creates no Transfer Counterpart (UC-005 BR-010), and stores the Review Decision Re-upload, which sends the Bank Transaction once, as an ordinary transaction under the next occurrence, to the Budget Account of its current Account Mapping (BR-003, ADR-007 §4).
3. Slussen offers withdrawing the answer later: "It is in the Budget App" at any time, "It is not" only while its Re-upload has no Sent Record and nothing of the other side of its Transfer, nor a Bank Transaction that could be that other side and is no Transfer Leg of it, was decided or sent since. When a reason that says never New arises after "It is not" and before its Re-upload is sent, the Re-upload stops applying (BR-006) and Slussen offers "It is in the Budget App", which records Operator Confirmed and clears the Re-upload, and the withdrawal where its conditions hold, so that the Bank Transaction is never left without a choice. What a read shows wins over "It is not": a read that finds the send's Import Identifier present, in its Sent Record's Budget Account or anywhere in the stored copy, settles it as Written there (UC-003 BR-017), the Bank Transaction is Already In Budget App, and the Re-upload of "It is not" is cleared and recorded in the Decision Journal. Withdrawn, the Sent Record is Unknown again, the Re-upload decision is cleared, the Bank Transaction is Outcome Unknown and this flow is offered again (BR-001); a Review Decision that the Re-upload replaced is not restored, and Slussen says so.
4. Use case continues at step 7.

## Postconditions

### Success Postconditions

- The Bank Transaction has the Operator's Review Decision, and its Transaction Status follows it.
- The Review Decision is kept across later Fetches and Comparisons and across a reinstall of the app.
- The decision is recorded in the Decision Journal, unless the Decision Journal is switched off.

### Failure Postconditions

- Nothing is written to the Budget App.
- An earlier Review Decision stays unchanged unless the Operator replaced it.
- No doubtful Bank Transaction becomes eligible without the Operator's decision.

## Business Rules

### BR-001: Choices per Transaction Status

Possible Import By Other Path offers Already Present, Import Anyway and Defer. Decision No Longer Holds offers Already Present, Import Anyway, Defer and Re-upload. Needs Review and Transfer Counterpart Changed offer Import Anyway and Defer; Needs Review because the Bank Transaction could be a side not settled of a Transfer (UC-005 BR-010) offers Already Present too, choosing among the Transfer Counterparts it could be, which names that one as its other side and settles it; while the linked send of that Transfer is not settled (Not Yet Known or Unknown), it offers Defer only, so that no plan writes it beside a counterpart that send may still create. Deleted In Budget App and Merged In Budget App offer Re-upload. Outcome Unknown, when it waits for a decision, offers Import Anyway and Defer (BR-008); when it cannot be retried, because the Budget of its Sent Record's Budget Account is not served or the Budget App no longer lists that Budget Account, it offers "It is in the Budget App" and "It is not" (A13). A Bank Transaction whose send the Operator settled with "It is in the Budget App" offers withdrawing that answer, and one he set aside with "It is not" offers withdrawing it under the conditions of A13; clearing the Re-upload of "It is not" is that withdrawal, and changing it to another choice is not offered, except that while a reason that says never New voids that Re-upload it also offers "It is in the Budget App" (A13). "It is not" is not offered while a reason that says never New applies. An Unreadable Transaction offers Defer only (BR-007). Deferred offers clearing the decision, and changing it as far as the next sentence gives a choice. A Bank Transaction that already has a Review Decision offers the choices of the Transaction Status it has without that decision (BR-006) and clearing the decision; when that status offers no choice, it offers clearing only. Decision No Longer Holds keeps the choices stated for it above. While a reason that says never New applies (BR-006), Re-upload is not offered, and Import Anyway is offered only when exactly one such reason applies and it rests on exactly one Budget App Transaction; otherwise the choices are Already Present, choosing one of the Budget App Transactions the reasons rest on, and Defer, so that no choice is offered that such a reason would void at once. When the one reason is that its Import Identifier is held only in another Budget Account (UC-003 BR-003), Already Present choosing that Budget App Transaction is offered beside Import Anyway and Defer; it writes nothing. A Transfer Leg of a Transfer that the Operator holds back offers no Re-upload (BR-009).

### BR-002: Already Present Names the Transaction

An Already Present decision always names one specific Budget App Transaction. When several resemble the Bank Transaction, the Operator chooses it from a list that shows date, payee, amount and Budget Account; its Budget Account and amount are recorded so that UC-003 BR-009 can recheck the decision. Already Present is offered only while at least one Import by an Other Import Path resembles the Bank Transaction (UC-003 BR-007).

### BR-003: Re-upload Is Deliberate

Re-upload is chosen per Bank Transaction and is off by default. A re-uploaded transaction is sent as a new transaction under a new Import Identifier derived from its own one and the number of earlier re-uploads (UC-003 BR-002), and only while it lies inside the Upload Window (UC-003 BR-011); once uploaded, it counts as Already In Budget App. A Re-upload decision covers only the send it caused: once that send has the outcome Written or Already Present, or the Budget App is found to hold the Import Identifier of a Re-upload of the Bank Transaction (one made before a restore whose Sent Record the restored data lacks, UC-003 BR-001), the decision is used up and counts as no Review Decision any more, and the Bank Transaction is Already In Budget App. When the Budget App later deletes or merges that transaction too, the Bank Transaction is Deleted In Budget App or Merged In Budget App again, Re-upload is off again, and only a new choice of the Operator sends it once more (UC-003 BR-001).

### BR-004: Decisions Change Until Upload

A Review Decision can be changed or cleared any number of times until its Bank Transaction is uploaded. From then on it is locked: it cannot be changed or cleared while the Bank Transaction is Already In Budget App because Slussen sent it, that is, while its Sent Record has the outcome Written or Already Present and the Budget App has neither deleted nor merged what was sent (UC-003 BR-003). A Bank Transaction Slussen sent that is Deleted In Budget App or Merged In Budget App can be decided again with Re-upload (A5), and one that is Outcome Unknown and waits for a decision can be decided (A10). A locked Transfer Decision (UC-005 BR-008) does not lock the Review Decisions of the Transfer Legs by itself: the Review Decision on a Transfer Leg is locked only while that Transfer Leg is itself Already In Budget App because Slussen sent it, or is Arrived As Transfer Counterpart (UC-005 BR-010). A Transfer Leg of a split Transfer that Slussen has not sent is never locked, also when the other Transfer Leg was uploaded.

### BR-005: Every Decision Is Journaled

Every Review Decision, change and clearing is recorded in the Decision Journal together with the Transaction Status Slussen had given: the status the Bank Transaction has without a Review Decision (BR-006), or Decision No Longer Holds when the decision that is replaced or cleared did not hold any more. Recording never delays or blocks the decision (UC-011 BR-002).

### BR-006: Status After a Decision

Already Present gives the status Already In Budget App while the decision holds (UC-003 BR-009). Import Anyway and Re-upload give the status New, so that the Bank Transaction is eligible for the next Upload Plan as a new transaction, except that on a Transfer Leg the decision applies to its whole Transfer (BR-009); for a transaction without a Stable Reference, its Import Identifier comes from UC-003 BR-002. Defer gives the status Deferred. An Import Anyway holds against a reason that says never New (UC-003 BR-003 held only in another Budget Account, BR-008 resembling Slussen's own Import, BR-006 a Typed Entry while a First Upload Matching is open, UC-005 BR-010 a side not settled) only when that reason was shown when it was decided: the decision keeps the Budget App Transaction that reason rested on (the transaction holding the Import Identifier, the resembling Import, the Typed Entry, or the Transfer Counterpart), and holds while each such reason rests on that one alone (BR-001 offers it only when exactly one reason rests on exactly one); when such a reason rests on another, or applies to an Import Anyway that keeps none, the Import Anyway stops applying and the Bank Transaction is Decision No Longer Holds (UC-003 A4), so that a restore, a later read or a move never makes it New on a decision taken without that reason. A Re-upload not yet sent stops applying in the same way when such a reason applies at all: it was chosen on Deleted In Budget App or Merged In Budget App, where no copy held the transaction, so any such reason is new evidence. A move or removal of its Bank Account's Account Mapping, or identifying it again, clears every Import Anyway of the Bank Account's Bank Transactions that have not been sent (UC-009 BR-015). Clearing a decision gives the status the Comparison gives without a decision (UC-003 BR-001). Slussen works out that status, for clearing and for the choices of BR-001, by the rules of the Comparison from its stored copy of the Budget App Transactions, without reading the Budget App. A Review Decision never sets aside a rule that stands before it in the order of the Comparison (UC-003 BR-001): a Bank Transaction with a Review Decision that is Cash Position Move, Before Start Date, Too Old or In The Future has that status, and Slussen keeps the Review Decision, shows it with the Bank Transaction and follows it again when that rule no longer applies.

### BR-007: Unreadable Transactions Are Never Uploaded

An Unreadable Transaction cannot be uploaded, because Slussen could not read what to send. The Operator can defer it, which takes it out of the transactions waiting for a decision, or clear that decision again. A transaction the Operator wants in the Budget App is entered there by hand as a Typed Entry.

### BR-008: Deciding on an Unknown Outcome

When the Budget App does not refuse a reused Import Identifier, Slussen never sends a transaction with an unknown outcome again on its own (UC-006 BR-007). The Operator checks the Budget App and decides: Import Anyway sends it again in the next Upload Plan, under the same Import Identifier and to the same Budget Account recorded in its Sent Record, and it keeps the status Outcome Unknown until the Budget App confirms it; only an Import Anyway decided after that send allows the resend, and each resend is a new send, so one decision allows one resend and a send whose outcome is unknown again waits for the Operator's decision again (S-B-106, proposed); Defer holds it back, also with the status Outcome Unknown, until the Operator changes the decision. BR-006 does not apply to these two decisions. A Comparison that finds its Import Identifier in its Budget Account settles it without a decision (UC-003 BR-017).

### BR-009: A Decision on a Transfer Leg Decides Its Transfer

On a Transfer Leg that is Needs Review, Possible Import By Other Path or Decision No Longer Holds, the Review Decision decides its whole Transfer (UC-005 BR-013): Import Anyway, or Re-upload where it is offered, lets the Transfer Leg rejoin its Transfer, so that the Transfer goes into the next Upload Plan as one linked transfer; Defer holds the whole Transfer back; Already Present counts the whole Transfer as already in the Budget App, so that neither Transfer Leg is proposed for an Upload Plan. Split (UC-005 A1) is the only way to separate the two Transfer Legs. After Split, each Transfer Leg is decided as an ordinary Bank Transaction (BR-006). A Transfer Leg that Slussen sent and that is Deleted In Budget App or Merged In Budget App offers Re-upload like any other Bank Transaction (A5) and is then sent as a new transaction of its own Budget Account (BR-003), not as a linked transfer; one that is Outcome Unknown and waits for a decision is decided as BR-008 says. While its Transfer is held back, a Transfer Leg offers no Re-upload, and a Re-upload decision it already has gives it no status New and leaves it in no Upload Plan, so that holding never releases one side; the Operator changes the Transfer Decision first (UC-005 BR-007).

### BR-010: In-Place Overlay and Immediate Return

Slussen presents the Review Decision in an overlay over whichever list the Operator is working in (a Bank Account list, a Budget's unified decision list or an Upload Plan) and preserves the list's scroll position. Selecting any complete choice (including Already Present when a single Budget App Transaction resembles the Bank Transaction, or selecting a chosen Budget App Transaction in the picker) stores the decision immediately without a separate save or close action and dismisses the overlay once stored, so that the updated Transaction Status is visible in place on that Bank Transaction. The overlay stays open only while storage or coordination is still running, or to report a refusal with its reason (NFR-023, NFR-024).
