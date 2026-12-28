# Use Case: Compare With the Budget App

## Overview

**Use Case ID:** UC-003  
**Use Case Name:** Compare With the Budget App  
**Primary Actor:** Operator  
**Secondary Actors:** Budget App  
**Goal:** Give every stored Bank Transaction a current Transaction Status from what the Budget App holds, so that the Operator sees per transaction whether it is new, already there or needs a decision, without spending any Bank access  
**Trigger:** Operator asks Slussen to read the Budget App again, or Fetch Transactions, Import a Transaction File or Upload to the Budget App reaches its Comparison step  
**Status:** Approved  

**Requirements:** [FR-009, FR-019, FR-020, FR-021, FR-023, FR-024, FR-025, FR-026, FR-027, FR-030, FR-031, FR-032, FR-038, FR-040, FR-046, FR-061, FR-066, FR-074, FR-075, FR-094, FR-095, FR-100, NFR-002, NFR-004, NFR-015, NFR-016, NFR-020, NFR-022, NFR-023, C-009, C-011, C-012](../requirements.md)

## Preconditions

- Every Budget Slussen serves exists in the Budget App (UC-013).
- No Upload Plan is awaiting confirmation and no Upload is being written (UC-006 BR-005).

## Main Success Scenario

1. Slussen reads from the Budget App, for every Budget that a Bank Account is mapped to, for every Budget one of whose Budget Accounts is named by a Sent Record that is not yet known or unknown, or by one other than Operator Confirmed and Operator Set Aside sent after that Budget's last read (its `sent_at` later than the Budget's `last_read_at`, BR-004), mapped or not and served or not (UC-006 BR-007), and, while a First Upload Matching is open, for every Budget the Budget App lists (BR-019), the transactions of the Budget App Read Period (BR-016), the transactions deleted or merged there since the last read, and the balance of each Budget Account, and stores them as its copy of the Budget App Transactions, each with the other side of its linked Transfer, the transaction it was merged into, and whether it is Cleared and approved (BR-020).
2. Slussen compares each stored Bank Transaction of a Bank Account that is not a Retired Account with the Budget App Transactions of its Budget Account and with the Sent Record.
3. Slussen gives each Bank Transaction a Transaction Status in the order of BR-001.
4. Slussen detects Transfers among the Bank Transactions (UC-005 BR-001, UC-005 BR-002) and gives their Transfer Legs their status (UC-005 BR-010).
5. Slussen determines the Eligible Transactions (BR-014).
6. Slussen records in the Decision Journal every Transaction Status that changed and what the Budget App reported for each transaction Slussen sent (UC-011 BR-001).
7. Slussen shows for each Budget the Transaction Status of every Bank Transaction, the number of Eligible Transactions and the time of the read, and, while a First Upload Matching is open and every Budget was read, records that this Comparison ran (BR-019).

## Alternative Flows

### A1: Budget App Cannot Be Read

**Trigger:** The Budget App does not answer within the time limit of NFR-016, is unavailable or refuses the read for a Budget (step 1)  
**Flow:**

1. Slussen keeps the previous Transaction Statuses and the stored Budget App Transactions of that Budget.
2. Slussen shows that these statuses come from the last successful read, with its time, and that the read failed. A Bank Transaction of that Budget stored since its last successful read, or before any successful read, has no Transaction Status yet: Slussen shows it as not compared yet and counts it neither as an Eligible Transaction nor as waiting for a decision, and the action that reads the Budget App again.
3. Use case continues at step 2 for the other Budgets, or ends when no Budget could be read.

### A2: Budget App Refuses Slussen's Credentials

**Trigger:** The Budget App answers that the service credentials the Operator entered are not valid or not allowed (step 1)  
**Flow:**

1. Slussen keeps the previous Transaction Statuses and the stored Budget App Transactions of every Budget.
2. Slussen shows the Blocked Reason "credentials refused" with the action that removes it: enter the credentials again (UC-014).
3. Use case ends.

### A3: Currency Mismatch

**Trigger:** The currency of a Bank Account differs from the currency of the Budget it is mapped to (step 2)  
**Flow:**

1. Slussen blocks the Bank Account from Upload and makes none of its Bank Transactions eligible.
2. Slussen shows the Blocked Reason "currency mismatch" for the Bank Account.
3. Use case continues at step 2 for the other Bank Accounts.

### A4: Review Decision No Longer Holds

**Trigger:** The Budget App Transaction that the Operator chose as already present was deleted, is now in another Budget Account, or has another amount, or an Import Anyway, or a Re-upload not yet sent, no longer holds against a reason that says never New (UC-004 BR-006) (step 3)    
**Flow:**

1. Slussen gives the Bank Transaction the status Decision No Longer Holds and returns it to the Operator for review (UC-004).
2. Use case continues at step 3 for the next Bank Transaction.

### A5: Transaction Leaves the Upload Window While Waiting

**Trigger:** A Bank Transaction that waits for a Review Decision or a Transfer Decision is now dated before the Upload Window, or for a transaction from a Transaction File before the file upload window (step 3)  
**Flow:**

1. Slussen gives the Bank Transaction the status Too Old and keeps it visible with the reason that it can no longer be uploaded.
2. Use case continues at step 3 for the next Bank Transaction.

### A6: Outcome of an Earlier Send Found

**Trigger:** A Bank Transaction has a Sent Record whose outcome is not yet known, unknown or Rejected, or Already Present without the Budget App's identifier (step 2)  
**Flow:**

1. Slussen applies BR-017: when its Budget Account holds the Import Identifier, the Sent Record becomes Written and the Bank Transaction Already In Budget App; otherwise a send not yet known or unknown stays Outcome Unknown, eligible or waiting for the Operator's Review Decision as BR-017 says, a Rejected one stays Rejected, and one Already Present without the identifier follows BR-004.
2. Use case continues at step 3 for the next Bank Transaction.

### A7: Transaction Before the Start Date

**Trigger:** A Bank Transaction that has not been sent is dated before the Start Date of its Bank Account (step 3)  
**Flow:**

1. Slussen gives the Bank Transaction the status Before Start Date and keeps it visible with the reason that it lies before the Start Date (BR-018).
2. Use case continues at step 3 for the next Bank Transaction.

### A8: Cash Position Move

**Trigger:** A Bank Transaction that has not been sent is known to its Data Provider's part as a Cash Position Move (step 3)  
**Flow:**

1. Slussen gives the Bank Transaction the status Cash Position Move and keeps it visible with the reason that the Bank only moved money within the Bank Account's own cash (BR-022).
2. Use case continues at step 3 for the next Bank Transaction.

## Postconditions

### Success Postconditions

- Every stored Bank Transaction of a Bank Account that is not a Retired Account has exactly one Transaction Status from this Comparison.
- Slussen's stored copy of the Budget App Transactions and Budget Account balances matches what the Budget App reported, with the time of the read.
- The number of Eligible Transactions per Budget is up to date.

### Failure Postconditions

- Nothing is written to the Budget App and no Bank is contacted.
- A Transaction Status that was not confirmed by this read is never shown as current.

## Business Rules

### BR-001: Order of the Comparison

The first rule that applies gives the Transaction Status: a Bank Account with a currency mismatch is blocked (BR-013); a transaction whose Import Identifier, or the Import Identifier of a Re-upload of it (of each occurrence up to the first that neither a Sent Record nor the stored copy holds, ADR-008 §5), is held in its Budget Account, or in the Budget Account recorded in its Sent Record (BR-021), is Already In Budget App (BR-003); one whose send the Operator confirmed (Operator Confirmed, UC-004 A13) is Already In Budget App, whatever a read shows (BR-004); one Slussen sent that was deleted or merged in the Budget App is Deleted In Budget App or Merged In Budget App (BR-004, BR-005), unless the Operator chose Re-upload and that decision is not used up by the send it caused (UC-004 BR-003); one whose earlier send has an unknown outcome is Outcome Unknown (BR-017); a send the Operator set aside (Operator Set Aside) counts as no send from here on, until a read finds its Import Identifier present in the Budget App: what a read shows wins over the Operator's "It is not", and the send is then settled as Written where it is found (BR-017), so that the Bank Transaction is Already In Budget App and the Re-upload of that answer no longer applies (UC-004 A13); one its Data Provider's part knows as a Cash Position Move is Cash Position Move (BR-022; S-B-132, proposed); one dated before the Start Date of its Bank Account is Before Start Date (BR-018); one dated outside the Upload Window is Too Old or In The Future (BR-011); one with a Review Decision follows that decision, an Import Anyway against a reason of the next four only as UC-004 BR-006 says (BR-009, BR-010, UC-004 BR-006); the reasons that say never New come next, each shown as the reason, ahead of every other reason for review: one whose Import Identifier is held only in a Budget Account other than its own and its Sent Record's (BR-003) is Needs Review; one that resembles an Import whose Import Identifier begins with Slussen's marker in a form Slussen does not support, or an Import of Slussen's own whose Import Identifier no Bank Transaction and no Sent Record holds, is Needs Review (BR-008); one that could be a side not settled of a Transfer Slussen sent as a linked transfer (a send the Operator set aside counts for nothing), or of a Budget App Transaction entered as a Transfer Counterpart, and is no Transfer Leg of that Transfer, is Needs Review, whether or not a Transfer Counterpart or a Sent Record is recorded (UC-005 BR-010); while a First Upload Matching is open, one that matches a Typed Entry is Needs Review (BR-006); one without a Stable Reference is Needs Review (BR-012); one that resembles an Import by an Other Import Path is Possible Import By Other Path (BR-007); each of these also when it is a Transfer Leg, whose Transfer then waits for the Operator's Review Decision (UC-005 BR-013); one that is a Transfer Leg follows the Transfer, which gives it Transfer Leg, Guessed Transfer, Held Transfer, Arrived As Transfer Counterpart or Transfer Counterpart Changed (UC-005 BR-010); one that matches a Typed Entry is Match For Typed Entry (BR-006); every other transaction is New.

### BR-002: Import Identifier

Slussen derives the Import Identifier of each Bank Transaction itself, the same way every time, from its Bank Account's identifier key, which never changes once the Bank Account is added (ADR-008 §2a), the Source Key of its Data Provider or File Format and its Stable Reference. A Bank Transaction without a Stable Reference takes, in place of the Stable Reference, its date, amount, payee and memo together with its position among the identical transactions of its Bank Account, so that each such transaction keeps its own Import Identifier when the Operator decides to import it. A Re-upload adds the number of the Re-upload (UC-004 BR-003). The same inputs always give the same Import Identifier. Different inputs give the same one at most as rarely as two random UUIDs do (NFR-020), and such a collision is still detected when a new Bank Transaction is stored: from a Data Provider, the new transaction is kept as an Unreadable Transaction with the reason "Import Identifier collision" (UC-001 BR-016); from a Transaction File, the whole file is rejected with that reason (UC-002 A6). Every Import Identifier begins with a fixed marker that identifies Slussen and fits the length the Budget App accepts (C-009). Slussen does not take over the Import Identifiers of the Predecessor App or of any Other Import Path.

### BR-003: Already in the Budget App

A Bank Transaction whose Import Identifier is held by a transaction of its Budget Account is Already In Budget App and is never sent again. One whose Import Identifier, or that of a Re-upload of it, Slussen's stored copy holds only in another Budget Account, neither its own nor the one recorded in its Sent Record (BR-021), and that no Sent Record of it was sent with (a send held elsewhere settles by BR-017), is Needs Review and never New: the Budget App refuses a reused Import Identifier only within one Budget Account (C-009), so a send would not be refused there. This happens when a restored backup lost a move of its Account Mapping together with the Sent Record.

### BR-004: Deleted in the Budget App

A Bank Transaction that Slussen sent and that was later deleted in the Budget App is Deleted In Budget App. It is not sent again unless the Operator chooses Re-upload (UC-004 BR-003). A Bank Transaction whose Sent Record is Written or Already Present while the stored copy holds no transaction with its Import Identifier in that Sent Record's Budget Account is Deleted In Budget App too, never New and never eligible: the Budget App may have removed it without a deletion Slussen read, or the Operator may have moved it to a Budget Account Slussen does not read. Either is concluded only from a read of that Budget Account's Budget made after the send, that is, while the Budget's `last_read_at` is later than the Sent Record's `sent_at`. A first read of a Budget (no stored cursor, BR-016) that the Budget App answered completely and that no longer returns a transaction of Slussen's copy dated within the read period reports a deletion it cannot name: that transaction becomes deleted in the copy, so that its Bank Transaction is Deleted In Budget App and a Re-upload is the Operator's decision (UC-004 BR-003); a transaction of the copy dated before the read period is kept as last reported, and a read that failed changes nothing. A transaction the read left out is no such deletion while a transaction it returned, not deleted, names it as the one it is matched to, or a present transaction of the copy dated before the read period names it or is named by it so: the Budget App leaves out an import it matched to a Typed Entry, so the copy keeps it as last reported, and with it the other side linked to it, which the same read may leave out too; its Bank Transaction stays Already In Budget App and no Re-upload is offered. When the naming transaction itself holds the Import Identifier of the one left out, as after the Operator approved the match, it stands for it (BR-003) and the one left out is no longer present, also when the other side linked to it is kept. Nor is a Written or Already Present send deleted that the copy does not hold, while a present transaction of the copy names, as the one it is matched to, the transaction the Budget App created for that send: its Bank Transaction is Already In Budget App, also when the read right after the Upload failed and the next one is a first read. A Sent Record the Operator settled by UC-004 A13 counts by itself whatever a read shows: Operator Confirmed as Already In Budget App, never sent again and nothing offered that would write it; Operator Set Aside as no send, so that its Budget is no longer read for it. Until such a read, also when the statuses are given again from a copy older than the send, the Bank Transaction counts by its Sent Record: Already In Budget App when it is Written or Already Present, Outcome Unknown when it is not yet known or unknown; and that Budget is read at the next Comparison (step 1).

### BR-005: Merged in the Budget App

A Bank Transaction that the Budget App merged into a Typed Entry after Slussen sent it is Merged In Budget App and is not sent again unless the Operator chooses Re-upload (UC-004 BR-003).

### BR-006: Match for a Typed Entry

A Bank Transaction for which the Budget Account holds a Typed Entry with the same amount, dated within the Matching Date Window in effect before or after it, the Operator Setting whose default and floor are the value the Budget App's part declares (UC-010 BR-012; S-B-113 amended, proposed), is Match For Typed Entry. While a First Upload Matching is open, it is Needs Review instead: a transaction an earlier installation sent that the Budget App merged into that Typed Entry may be read without Slussen's Import Identifier, and only the Operator can tell. It is shown with the number of such Typed Entries and is sent on Upload, so that the Budget App pairs the two (C-009).

### BR-007: Possible Import by Another Path

A Bank Transaction for which the Budget Account holds an Import created by an Other Import Path, with the same amount and dated within the Matching Date Window before or after it, is Possible Import By Other Path. Such Imports are the ones that resemble it. It is held back from every Upload Plan until the Operator decides (UC-004), also when it is a Transfer Leg (UC-005 BR-013). This is what protects a Bank Account that another import path, such as the Predecessor App, fed before Slussen took it over: a transaction that looks like one that path already sent is never written without the Operator's decision. Slussen guarantees no duplicate only for what it sent itself, through its Sent Record and its own Import Identifiers; a resemblance to an Import by an Other Import Path or to a Typed Entry is a reason for review, not a guarantee, and keeping the Budget App consistent with Other Import Paths and Typed Entries is the Operator's responsibility.

### BR-008: Own Uploads Recognised

An Import whose Import Identifier begins with Slussen's marker (BR-002) is Slussen's own and is never treated as an Import by an Other Import Path, also when the rest of its Import Identifier has a form Slussen does not support. Because Slussen cannot match such an Import to one of its own Bank Transactions, a Bank Transaction that resembles it (same amount, within the Matching Date Window) is Needs Review and goes to the Operator for review (UC-004). The same holds for an Import of Slussen's own in a form Slussen supports whose Import Identifier no Bank Transaction of a Bank Account mapped to its Budget Account and no Sent Record holds: an earlier installation sent it, or files imported on this installation cut the history of a Bank Account differently from the files it was sent from (UC-002 BR-003), so that the same transaction got another Import Identifier. A Bank Transaction that resembles such an Import is Needs Review, never New. While a First Upload Matching is open, the resemblance is looked for in every Budget Account of every Budget the Budget App lists (BR-019), not only in the Bank Transaction's own, so that a Bank Account whose identifier key cannot be derived again (ADR-008 §2a) is held for review wherever its earlier Uploads are. This holds before Transfer detection: when that Bank Transaction is a Transfer Leg, its Transfer waits for the Operator's Review Decision on it (UC-005 BR-013). An Import of the Predecessor App or of any other importer is an Import by an Other Import Path.

### BR-009: Already-Present Decision Rechecked

A Review Decision Already Present holds only while the chosen Budget App Transaction exists, is in the Budget Account recorded with the decision and has the amount recorded with it. Otherwise the Bank Transaction becomes Decision No Longer Holds.

### BR-010: Deferred Stays Held

A Bank Transaction with the Review Decision Defer stays Deferred across every later Fetch and Comparison, also when the resembling Import disappears, until the Operator changes the decision. Only a rule that stands before the Review Decision in BR-001 gives it another status, such as Too Old; the Review Decision is kept then and applies again when that rule no longer does (UC-004 BR-006).

### BR-011: Upload Window

Only a Bank Transaction dated within the Upload Window (the last 7 days by default, a number the Operator can change, UC-010) and not after today can be in an Upload Plan. A transaction outside the window is shown as Too Old or In The Future and never disappears, also when it leaves the window while waiting for a decision. A Bank Transaction from a Transaction File uses the file upload window instead (the last 60 days by default, a number the Operator can change, UC-002 BR-004). A Re-upload is possible only inside the window. The window never hides what is already known about a sent transaction: Already In Budget App, Deleted In Budget App, Merged In Budget App and Outcome Unknown are decided before it.

### BR-012: No Stable Reference or Unreadable

A Bank Transaction without a Stable Reference is Needs Review, also when it is a Transfer Leg (UC-005 BR-013). It is never uploaded, merged or dropped without the Operator's decision (UC-004). An Unreadable Transaction (UC-001 BR-016) is Needs Review too, but is never uploaded at all; the Operator can only defer it (UC-004 BR-007).

### BR-013: Currency Mismatch

A Bank Account whose currency differs from its Budget's currency is blocked from Upload with the reason shown, and its balance difference is hidden (UC-008). No amount is ever converted.

### BR-014: Eligible Transactions

A Bank Transaction is an Eligible Transaction when its status is New, Match For Typed Entry, Outcome Unknown under the conditions of BR-017 (whatever the Upload Window and the Start Date, which never bar the retry of an unsettled send, UC-006 A8), or Transfer Leg for the Transfer Leg that writes its Transfer (UC-006 BR-009) when no Transfer Leg of that Transfer waits for a Review Decision (UC-005 BR-013) or has a status that an earlier rule gave it (UC-005 BR-010) and the Bank Account of neither side of that Transfer is a Retired Account (UC-005 BR-015), it lies in the Upload Window that applies to it (BR-011) and not before the Start Date of its Bank Account, and its Bank Account is neither blocked nor a Retired Account.

### BR-015: Comparing Never Writes

A Comparison reads the Budget App only. It never writes to the Budget App and never contacts a Bank or Data Provider.

### BR-016: Budget App Read Period

The first read of a Budget covers the transactions dated from today back by the longest of the Fetch period (UC-001 BR-009), the Upload Window and the file upload window, plus the Matching Date Window in effect (UC-010 BR-012; S-B-113 amended, proposed). Every later read takes all changes since the previous read, including deletions and merges, so that a transaction Slussen sent is always found again. A start that opens a First Upload Matching (UC-006 BR-017) leaves no stored cursor to read from (ADR-002 §6 step 5): the next read of every Budget is a first read over the read period, since a cursor from a restored backup or the last good copy may be older than what the Budget App still answers. The stored copy is kept; a transaction within the read period that a complete first read no longer returns is taken as deleted (BR-004), and one dated before the read period stays in the copy as last reported, which keeps a Bank Transaction from being sent rather than sending it. A served Budget that gains a Budget Account, when the Operator chooses the Budgets again (UC-013), is read again over the read period of its first read, together with all changes since the previous read, so that the earlier transactions of the new Budget Account are in Slussen's copy before a Bank Account is mapped to it and no deletion or merge since the previous read is missed. Likewise, after the Operator makes the longest of the fetch period, the Upload Window and the file upload window longer, or the Matching Date Window larger (UC-010 step 5), and at a start whose read period is longer than the one a Budget's copy was last read with over its read period, or than one not known, as when a later build's part declares a larger Matching Date Window (UC-010 BR-012; S-B-113 amended, proposed), every served Budget that Slussen has read before, and while a First Upload Matching is open every Budget read before, served or not, is read again over the read period under the new values, from today back, together with all changes since the previous read, so that the earlier transactions the longer period brings in are in Slussen's copy before any of them can be uploaded; a Budget not read yet gets the longer period at its first read. A Budget not served owes no read of its read period while no First Upload Matching is open; when the Operator serves it again (UC-013 step 4), it owes one if Slussen has read it before. In either case, until that read of the Budget, no Upload Plan is prepared for it (UC-006 A14, ADR-007 §3), no conclusion from stored data changes the Transaction Statuses of its Bank Transactions (UC-009 BR-015, UC-010 step 5, a Comparison concluded again from the stored copy), and no Review Decision or Transfer Decision is taken on them (UC-004 A12, UC-005 A11): they stay as the latest Comparison that read the Budget left them, and the Budget shows that a read of the Budget App is owed and why.

### BR-017: Unknown Outcome Resolved

At every Comparison, a Sent Record whose outcome is not yet known, unknown or Rejected is checked against its Budget Account: when the Budget Account holds its Import Identifier, the outcome becomes Written with the Budget App's identifier of the transaction, and the Bank Transaction is Already In Budget App; a Rejected one is settled so because a refusal can come after part of a write was stored. A Sent Record Already Present without the Budget App's identifier gets it the same way. When a present transaction of another Budget Account in the stored copy holds the Import Identifier of a send (the Operator moved it there by hand, as UC-009 BR-003 tells him to), that is evidence that it arrived: the Sent Record is settled as Written with that Budget Account and that transaction's identifier, and the Bank Transaction is Already In Budget App, never retried and never Deleted In Budget App. Otherwise the Bank Transaction is Outcome Unknown. It stays eligible under the same Import Identifier and for the same Budget Account, in an Upload Plan of that Budget Account's Budget only, only when the Budget App refuses a reused Import Identifier (UC-006 BR-007). Otherwise it waits for the Operator's Review Decision (UC-004 BR-008): Import Anyway makes it eligible under the same Import Identifier and for the same Budget Account, and Defer holds it back. When the send was a Transfer Leg sent as a linked Transfer, the other side stored with the found transaction (BR-020) names its Transfer Counterpart, which Slussen records, so that an Upload whose answer was lost is settled after a restart too.

### BR-018: Start Date

A Bank Transaction that has not been sent and is dated before the Start Date the Operator set for its Bank Account is Before Start Date. It stays visible with that reason and is never offered for Upload, also not through a Review Decision. A Bank Account without a Start Date has no such limit; its transactions are bounded by the Upload Window only.

### BR-019: Comparison for First Upload Matching

While a First Upload Matching is open (UC-006 BR-017), the Comparison reads every Budget the Budget App lists, served or not, for the Import Identifiers that begin with Slussen's marker: a Budget Slussen holds no record of is stored as one it does not serve, and every Budget Account a listed Budget lists that Slussen holds no record of is stored too, also in a Budget Slussen holds, mapped to nothing (a Budget not served stays not served), each read as any read is (O-4), so that a transaction uploaded into a Budget the data Slussen started from no longer maps makes its Bank Transaction Already In Budget App or Needs Review (BR-003), never New. Such a Budget is not read again afterwards unless step 1 names it for another reason. A Comparison that read every Budget the Budget App lists records that it ran, so that the Operator can then confirm First Upload Matching (UC-008 BR-009). A Comparison in which a Budget could not be read records nothing for First Upload Matching, and neither does a conclusion from stored data without a read (statuses given again after a change, UC-009 BR-015, UC-010 step 5, or a pending Comparison concluded again, ADR-007 §3a), nor the read of one Budget before an Upload Plan (UC-006 step 2).

### BR-020: What the Stored Copy Keeps

For each Budget App Transaction, Slussen's stored copy keeps, as the Budget App last reported them, its date, payee, memo, amount and Import Identifier, whether it is present, deleted or merged and the transaction it was merged into, the other side of the linked Transfer it belongs to, the transaction the Budget App matched it to, and whether it is Cleared and approved. The copy and the point up to which the Budget App was read are stored together, so that nothing the Budget App reported is lost when Slussen stops between two steps.

### BR-021: Sent Transactions After a Moved Account Mapping

After the Operator moved or removed an Account Mapping (UC-009 BR-003), a Bank Transaction with a Sent Record is compared with the Budget Account recorded in its Sent Record as well as with its current one, from the stored copy of that Budget Account's Budget, also when the Bank Account is now mapped into another Budget, into a Budget not read yet, or into none, and also when the change emptied its status (UC-009 BR-015); its Import Identifier there includes those of its Re-uploads. Found by its Import Identifier in either, it is Already In Budget App; deleted or merged in the Budget App, it is Deleted In Budget App or Merged In Budget App and can be sent again only by a Re-upload decision (UC-004 BR-003). It is never New and never an Eligible Transaction because of the move. A Bank Transaction whose Sent Record is Rejected was not written; the move changes nothing for it except that its next send goes to the current Budget Account (UC-006 BR-020).

### BR-022: Cash Position Move

A Bank Transaction that has not been sent, of a Bank Account whose transactions a Data Provider reads, is Cash Position Move when that Data Provider's part knows it as a line by which the Bank only moves money within the Bank Account's own cash position, such as a dividend put back into the fund that holds the cash (ADR-001 §4.1; S-B-132, proposed), or money put into or taken from the core account that is the cash position (S-B-133, proposed). Uploading it would change the Budget Account by money that never came into or left the Bank Account. The dividend, the contribution or the payment behind it is no Cash Position Move and is compared like any other Bank Transaction. The part judges by the Bank it names for the Bank Account, the payee and the amount, never by another Bank Transaction, so that the answer does not change with what was fetched; it recognises only lines of a Bank it knows, and a line it is not sure of is compared like any other. A Cash Position Move stays visible with that reason, is a Transfer Leg of no Transfer Slussen detects (UC-005 BR-002), and is never offered for Upload, also not through a Review Decision. One that was sent before the part knew the line keeps the status its send gives it; when it was deleted or merged in the Budget App and the Operator chooses Re-upload, it is Cash Position Move and is not sent again. The status is given at every Comparison from the stored Bank Transaction, so it also reaches one stored before the part knew the line. A line of a Transaction File is judged by its File Pre-processor instead (ADR-001 §4.3.1).
