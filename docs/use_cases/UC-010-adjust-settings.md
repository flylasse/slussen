# Use Case: Adjust Settings

## Overview

**Use Case ID:** UC-010  
**Use Case Name:** Adjust Settings  
**Primary Actor:** Operator  
**Goal:** Set Slussen's Operator Settings to how the Operator wants to work, including the Fetch Schedule, the size and contents of the Decision Journal and Detailed Logging  
**Trigger:** Operator asks to change an Operator Setting  
**Status:** Approved  

**Requirements:** [FR-001, FR-012, FR-014, FR-016, FR-017, FR-030, FR-046, FR-051, FR-062, FR-065, FR-066, FR-067, FR-069, FR-076, FR-081, FR-087, FR-088, FR-089, FR-090, FR-094, FR-103, FR-104, FR-108, NFR-003, NFR-006, NFR-007, NFR-008, NFR-010, NFR-013, NFR-016, NFR-017, NFR-019, NFR-023, FR-107](../requirements.md)

## Preconditions

- No Upload Plan is awaiting confirmation and no Upload is being written (UC-006 BR-005).

## Main Success Scenario

1. Slussen shows the current value of each Operator Setting that applies to everything: Upload Window, file upload window, Matching Date Window with its explanation (BR-012; S-B-113, proposed), fetch period, Fetch Schedule, default wait, Request Limit warning pause, request timeout, Upload Plan lifetime, Consent Request lifetime, number of recent Fetches kept, Card Payment Descriptions, Bank Transfer Descriptions, transfer pairing days, Lonely Transfer grace period, outdated-balance limit, consent warning lead time, Decision Journal on or off with its size limit, warning threshold and current size, backup warning threshold, and Detailed Logging. The Operator Settings that belong to one service are shown with that service, which Settings lists directly (BR-010): the Fetch Cooldown of each Data Provider, with the default its part declares, and the Request Limit of a Data Provider that publishes none, with the default and the range its part declares, with the Data Provider, and Upload as Cleared, only when the Budget App supports the Cleared marker, with the Budget App. Slussen also shows the version name of the app and, for a debug build, that it is one (BR-011).
2. Operator changes the value of an Operator Setting.
3. Slussen checks that the value lies within the allowed range of the Operator Setting (BR-002).
4. Slussen stores the value and applies it from the next Fetch, Scheduled Fetch, Comparison, Upload or opening of the app on. What Slussen stored earlier keeps the time it was stored with, such as the end of a Back-off and the expiry of a Consent Request. A lower number of recent Fetches kept shows only that many of the most recent Fetches from the change on, and the older ones are removed at the next Fetch (ADR-002 §10); a higher one brings back none that was removed.
5. When the Operator Setting is one that a Transaction Status depends on (the Upload Window, the file upload window, the Matching Date Window (S-B-113, proposed), the Card Payment Descriptions, the Bank Transfer Descriptions, the transfer pairing days or the Lonely Transfer grace period), Slussen gives every stored Bank Transaction of a Budget that owes no read of its read period its Transaction Status again under the new value and detects the Transfers among those not yet uploaded again, as UC-009 BR-015 says: by the rules of the Comparison and from its stored copy of the Budget App Transactions, without contacting the Budget App or any Source, with the time shown with the statuses unchanged; the Bank Transactions of a Budget not read yet stay not compared yet, a Transfer Decision is kept or dropped as UC-005 BR-015 says, every Transaction Status that changed is recorded in the Decision Journal, and when Slussen stops before the statuses are given again, no Upload Plan is prepared until they are. Any other Operator Setting changes no Transaction Status. When a change makes the read period of UC-003 BR-016 longer, the longest of the fetch period, the Upload Window and the file upload window or the Matching Date Window added to it (S-B-113, proposed), while a First Upload Matching is open, each Budget that Slussen has read before, served or not, owes a read of the longer read period instead (UC-003 BR-016), and that First Upload Matching's Comparison must run again (UC-008 BR-009); while none is open, the change opens a First Upload Matching of its own cause (UC-008 BR-009, UC-006 BR-017) with no stored cursor left, so that every Budget's next read is a first read over the longer period, and each served Budget then owes that read: its Bank Transactions get no Transaction Status again from stored data and keep the ones the latest Comparison gave them, the Budget shows that a read of the Budget App is owed and why, that read gives them their statuses under the new value, and no Upload Plan is prepared for the Budget before it (UC-006 A14). A Budget not read yet gets the longer period at its first read.
6. Slussen records the change in the Decision Journal.

## Alternative Flows

### A1: Value Outside the Allowed Range

**Trigger:** The value lies outside the allowed range of the Operator Setting (step 3)  
**Flow:**

1. Slussen refuses the value, keeps the previous one and shows the allowed range.
2. Use case continues at step 2.

### A2: Lower the Decision Journal Size Limit

**Trigger:** Operator sets the Decision Journal size limit below its current size (step 2)  
**Flow:**

1. Slussen asks the Operator to confirm, stating that the oldest entries will be removed.
2. Operator confirms, or cancels and the use case ends.
3. Use case continues at step 3.

### A3: Clear the Decision Journal

**Trigger:** Operator chooses to clear the Decision Journal (step 2)  
**Flow:**

1. Slussen asks the Operator to confirm.
2. Operator confirms.
3. Slussen removes every entry of the Decision Journal and frees the space they took (ADR-002 §9), records that the Decision Journal was cleared as its first new entry (none while the Decision Journal is switched off), and changes nothing else.
4. Use case ends.

### A4: Decision Journal Near Its Limit

**Trigger:** The Decision Journal has reached the journal warning threshold of its size limit (step 1)  
**Flow:**

1. Slussen shows a warning with the current size and the limit.
2. Use case continues at step 2.

### A5: Switch On Detailed Logging

**Trigger:** Operator switches Detailed Logging on (step 2)  
**Flow:**

1. Slussen states that the device logs will then contain transaction data and Bank Account numbers, stay on the device, and never contain credentials or Bank Consent data.
2. Use case continues at step 4.

### A6: Change the Fetch Schedule

**Trigger:** Operator changes the Fetch Schedule (step 2)  
**Flow:**

1. Slussen states how many Scheduled Fetches it will make in any 24 hours under the new Fetch Schedule (2 by default), or that it will make none when the value is 0, and that a Scheduled Fetch never uploads. The schedule is set again from the time of the change (UC-001 BR-013).
2. Use case continues at step 3.

### A7: Edit a Description List

**Trigger:** Operator chooses to add, change or remove an entry of the Card Payment Descriptions or the Bank Transfer Descriptions (step 2)
**Flow:**

1. Slussen checks that the entry is not empty and that the same list holds no equal entry (BR-008).
2. Slussen stores the changed list and detects the Transfers among the Bank Transactions not yet uploaded again (BR-009).
3. Slussen records the list before and after the change in the Decision Journal as a configuration change.
4. Use case continues at step 5.

### A8: Restore a Default Description List

**Trigger:** Operator chooses to restore the default list of Card Payment Descriptions or of Bank Transfer Descriptions (step 2)
**Flow:**

1. Slussen asks the Operator to confirm, showing the default list.
2. Operator confirms, or cancels and the use case ends.
3. Slussen records the current list in the Decision Journal as a configuration change, then replaces it with the default list (BR-007).
4. Slussen detects the Transfers among the Bank Transactions not yet uploaded again (BR-009).
5. Use case continues at step 5.

### A9: Switch Upload as Cleared

**Trigger:** Operator switches Upload as Cleared on or off on the Budget App's page (step 2)
**Flow:**

1. Slussen states that the change applies only to Upload Plans prepared from now on, changes nothing already in the Budget App, and that while the setting is off Slussen marks nothing Cleared, including Transfer Counterparts, so that clearing is left to the Operator in the Budget App.
2. Use case continues at step 4.

### A10: Reset a Fetch Cooldown to Its Default

**Trigger:** Operator chooses, on a Data Provider's page, to reset its Fetch Cooldown to the default its part declares (step 2)  
**Flow:**

1. Slussen takes the default the Data Provider's part declares as the new value.
2. Use case continues at step 4.

### A11: Reset a Request Limit to Its Default

**Trigger:** Operator chooses, on the page of a Data Provider that publishes no limit of its own, to reset its Request Limit to the default its part declares (step 2)  
**Flow:**

1. Slussen takes the default the Data Provider's part declares as the new value.
2. Use case continues at step 4.

### A12: Start Over

**Trigger:** Operator chooses, on Settings, to start Slussen over (step 2)  
**Flow:**

1. Slussen states everything it will delete: the chosen Budgets and their Budget Accounts, the Bank Accounts with their Account Mappings and Start Dates, the Left-Out Bank Accounts, the Bank Transactions with their Review Decisions and Transfer Decisions, the Sent Record, the service credentials, the Bank Consents, which it first asks the Data Provider to end (step 4), stating that a Bank Consent it cannot end stays at the Bank until it expires, the Operator Settings and the Decision Journal, with the number of Bank Accounts and Bank Transactions; and that, as after a new installation, nothing is uploaded until First Upload Matching is confirmed (UC-006 BR-017).
2. Operator confirms by typing the word the statement shows, exactly as shown; until that word is typed exactly, the deletion cannot be confirmed, and a word typed otherwise confirms nothing (S-B-112, proposed). Or the Operator cancels, and the use case ends with nothing deleted.
3. When something else is under way (another operation runs or waits, a Consent Request waits for the Bank's result, a Journal Export is being written, or an Upload Plan awaits confirmation or an Upload is being written), Slussen says what is under way and that Start Over can be chosen once it has ended, deletes nothing, and the use case ends.
4. Slussen first asks the Data Provider to end each Bank Consent, as UC-007 A7 step 3 does, then deletes everything it stores, whatever the answers, cancels the Scheduled Fetches the Fetch Schedule had set and removes the New Transaction Notification, and starts as a new installation, opening a First Upload Matching (UC-006 BR-017) and setting the Fetch Schedule as the first start of a new installation does (UC-001 BR-013); it names each Bank whose Bank Consent the Data Provider did not confirm as ended at the Bank, also one it could not contact, so that the Operator can end it at the Bank. It says that every Bank Consent was confirmed as ended only when at least one was stored; when none was, it says nothing of Bank Consents (S-B-136). The names are read from the record of Start Over by the start that finishes it and shown until the Operator closes them; no later start shows them.
5. Use case ends.

## Postconditions

### Success Postconditions

- The Operator Setting has the new value, and the Transaction Statuses reflect it when they depend on it (step 5).
- The change is recorded in the Decision Journal, unless the Decision Journal is switched off. Switching it off is recorded as its last entry before it stops recording: that entry is handed to the Decision Journal before the new value is stored and is never refused for the Decision Journal being off. Switching it on is recorded as its first entry after.

### Failure Postconditions

- Every Operator Setting keeps its previous value.
- No Transaction Status, Upload Plan or Upload is affected by the Decision Journal.

## Business Rules

### BR-001: Operator Settings and Defaults

By default the Upload Window is 7 days, the file upload window 60 days, the Matching Date Window the value the Budget App's part declares (BR-012; S-B-113, proposed), the fetch period 30 days, the Fetch Cooldown of each Data Provider the default its Data Provider's part declares, the Request Limit of a Data Provider that publishes none the default its part declares, the Fetch Schedule 2 Scheduled Fetches in any 24 hours, the default wait 8 hours, the Request Limit warning pause 24 hours, the request timeout 30 seconds, the Upload Plan lifetime 10 minutes, the Consent Request lifetime 15 minutes, the number of recent Fetches kept 60, Upload as Cleared on, the transfer pairing days 5, the Lonely Transfer grace period 6 days, the outdated-balance limit 36 hours, the consent warning lead time 7 days, the Decision Journal on with a size limit of 50 MB and a warning threshold of 80%, the backup warning threshold 80% of the backup size limit Android sets (C-015), and Detailed Logging off. Transfer detection is always on and is not an Operator Setting (UC-005 BR-001). The default Card Payment and Bank Transfer Descriptions are listed in BR-007. A Request Limit that the Data Provider publishes is declared by its part and is not an Operator Setting, because it protects the Data Provider's own limit (UC-001 BR-007); the chosen Budgets, the Bank Accounts with their names and Start Dates and the Account Mappings are set in the app (UC-013, UC-009), not here. Numbers fixed by an outside party are not Operator Settings either: the PSD2 access limit (C-006), the consent length the Bank or Data Provider reports (C-007), the Budget App's own rules (C-009) and the backup size limit Android sets (C-015). The one exception is the Matching Date Window, an Operator Setting that follows a rule of the Budget App (BR-012; S-B-113, proposed).

### BR-002: Allowed Ranges

The Upload Window lies between 1 and 60 days, the file upload window between 7 and 365 days, the Matching Date Window between the value the Budget App's part declares and 366 days, never below the declared value (BR-012; S-B-113, proposed), the fetch period between 7 and 180 days, the Fetch Cooldown of each Data Provider between 0 and 1440 minutes (0 switches it off), the Request Limit of a Data Provider that publishes none within the range its part declares, in requests in any 24 hours, the default wait between 1 and 48 hours, the Request Limit warning pause between 1 and 72 hours, the request timeout between 10 and 120 seconds, the Upload Plan lifetime between 1 and 60 minutes, the Consent Request lifetime between 5 and 30 minutes, the number of recent Fetches kept between 10 and 500, the Fetch Schedule between 0 and 2 Scheduled Fetches in any 24 hours (0 switches them off), the transfer pairing days and the Lonely Transfer grace period between 0 and 30 days, the outdated-balance limit between 1 and 720 hours, the consent warning lead time between 1 and 60 days, the Decision Journal size limit between 10 and 500 MB, its warning threshold between 50% and 95% of the size limit, and the backup warning threshold between 50% and 95% of the backup size limit. Every value is a whole number.

### BR-003: Journal Size Limit

The Decision Journal stays within its size limit by removing its oldest entries, and Slussen warns when it reaches the warning threshold (80% of the limit by default). Its size is the space it takes on the device (ADR-002 §9). Entries are removed only while that size is above the size limit: after an entry is recorded, and right after a lower size limit is stored (A2), also while the Decision Journal is switched off; they are removed oldest first until the size is within the limit. Raising the size limit, changing the warning threshold or switching the Decision Journal off or on removes no entry, and no entry is removed for any other reason than the size limit or a clearing (A3).

### BR-004: Journal Never Affects Decisions

Switching off, clearing, filling, losing or damaging the Decision Journal changes no Transaction Status, Upload Plan or Upload and opens no First Upload Matching, because the Decision Journal is not Decision-Critical Data; and a failure to record an entry never fails or delays an Operator action.

### BR-005: Detailed Logging Boundaries

With Detailed Logging off, device logs contain no transaction amounts, payees, memos or Bank Account numbers. In every mode, device logs contain no credentials, Bank Consent data, Bank Sessions, authentication codes or one-time values.

### BR-006: Settings Are Kept

The Operator Settings are included in device backups, restored after a reinstall and kept on an upgrade to a newer build signed with the same key (NFR-017). There is no action that resets them to their defaults, with these exceptions: the Card Payment Descriptions and the Bank Transfer Descriptions can each be restored to their default list (A8), and the list they replace is recorded in the Decision Journal first; and the Fetch Cooldown of a Data Provider, and the Request Limit of a Data Provider that publishes none, can each be reset to the default its part declares (A10, A11), recorded like any other change.

### BR-007: Default Description Lists

The default lists ship with the build from the repository.

| Card Payment Descriptions | Bank Transfer Descriptions |
|---|---|
| AUTOPAY | ÖVERFÖRING |
| AUTOMATIC PAYMENT | INTERNET TRANSFER |
| PAYMENT - THANK | EXPRESS INTERNET TRANSFER |
| AUTO-PMT | AMERICAN EXPRESS TRANSFER |
| ACH PMT | ONLINE TRANSFER |
| AMERICAN EXPRESS ACH PMT | TRANSFER |
| CITI AUTOPAY | XFER |
| CRD AUTOPAY |  |
| CITICARDAP |  |

ÖVERFÖRING also matches OVERFORING, since entries are compared without regard to accents (BR-008, UC-005 BR-012). An entry that equals no entry of the default list of its own list, compared as BR-008 compares, is shown as added by the Operator; this is worked out each time it is shown and not stored.

### BR-008: Valid Description Entries

An entry is a non-empty text no longer than its stored length (`TRANSFER_DESCRIPTION`). Spaces at its start and end are removed before it is checked and stored, so that an entry of spaces only is empty. Within one list, no two entries are equal when compared without regard to case and accents. A `*` stands for any characters (UC-005 BR-012); no other character has a special meaning. An entry holds at least one character other than `*`, since an entry of stars only would match nothing. A list may hold no entry.

### BR-009: Description Changes Apply Only Before Upload

A change to either list, including a restore, applies only to Transfers none of whose Transfer Legs has been uploaded. An uploaded Transfer keeps its outcome. A Transfer that has a Transfer Decision of the Operator keeps that decision; the changed lists only decide which Transfers Slussen proposes among the other Bank Transactions not yet uploaded.

### BR-010: Each Service's Settings Come From Its Part

Settings keeps the Operator Settings that apply to everything. Above them, at its top and with no level between, it lists the services directly, in the order of setting up: the Budget App, each Data Provider and each File Format of the build, set up or not, each with its status, and then the Account Mappings (UC-014 BR-007, UC-013 BR-008, UC-013 BR-015); there is no separate setup screen and no other entry for Bank Accounts. Each service has one page that holds its status, its credentials (UC-014) and everything else that belongs to it: for a Data Provider its Fetch (UC-001), its Fetch Cooldown with the default its part declares, its Request Limit (the limit the Data Provider publishes, shown with its source and not changeable, or, when it publishes none, a value the Operator can change within the range its part declares, shown with that default as not published by the Data Provider, UC-001 BR-007), its Offered Bank Accounts with the import switch of each (UC-013 BR-012) and, when it needs a Bank Consent, its Bank Consents (UC-007); for the Budget App the choice of the Budgets Slussen serves, the Budget Accounts of each with whether each receives from Slussen (UC-013 BR-014) and, when it supports the Cleared marker, Upload as Cleared; for a File Format its Bank Accounts and the action to add one (UC-013 A4). A service's entry, page and settings are generated from what its part declares: its name, the credentials it asks for, its default Fetch Cooldown, its Request Limit, published or a default with its range, whether it needs a Bank Consent and whether it supports the Cleared marker; a File Format's entry and page need only its name. Adding a Data Provider's part to a build brings its own entry, page and settings; nothing per service is written into the screens, and the Adopting Developer configures nothing (UC-012 A2).

### BR-011: Settings Shows the App's Version

Settings shows the version name of the build the Operator runs, the one the build takes from `VERSION` (ADR-005), and says when it is a debug build, which can be installed beside a release build. It is shown, not an Operator Setting: nothing changes it in the app.

### BR-012: Matching Date Window (S-B-113, proposed)

The Matching Date Window (glossary) is an Operator Setting meant to follow the Budget App's own rule for pairing an Import with a Typed Entry. Its default and its floor are the value the Budget App's part declares (ADR-001 §4.2; for YNAB 10 days, C-009): Slussen fixes no number of its own for it, and it can never be set below the declared value. A lower value is refused at its control (A1), keeping the previous one, because too low a window risks a double upload. While the Operator has set none, the declared value applies, also after a later build's part declares another; a value read back above the top of the range is used as that top (S-B-113 amended, proposed). A later build's part that declares a larger value lengthens the read period as the Operator's raise does, so it owes the same read: at every start, Slussen compares the read period it now asks for with the one its copy of each Budget was last fully read with, and a Budget whose copy was read with a shorter one, or with one not known, as for a copy read before this rule, owes the full read of its read period before any Upload Plan, or, after a confirmed First Upload Matching and while none is open, one of the cause Read Period Lengthened opens (UC-003 BR-016; S-B-113 amended, proposed). Its line on Settings says to set it to the Budget App's own matching rule and shows the declared value, for YNAB "YNAB: 10 days". Settings explains it in plain words with an example, as its help says: "YNAB can pair an import with an entry up to that many days apart, so Slussen keeps that many extra days of YNAB: a 30-day Upload Window keeps 40. Too low risks a double upload; too high only reads more. Change it only when YNAB changes its rule." More exactly, Slussen's copy of the Budget App reaches back the read period of UC-003 BR-016: the longest of the fetch period, the Upload Window and the file upload window, plus the Matching Date Window that applies. Slussen uses that Matching Date Window wherever it finds a Match For Typed Entry or a Possible Import By Other Path (UC-003 BR-006, BR-007) and wherever the read period counts it. Raising it makes the read period longer, so it owes a full read of the Budget App's read period before any Upload Plan, exactly as a longer Upload Window does (step 5, UC-003 BR-016, UC-006 A14), and opens a First Upload Matching of the cause Read Period Lengthened while none is open (UC-008 BR-009). Lowering it, never below the declared value, gives the Transaction Statuses again from stored data, as step 5 says. A Budget App's part whose declared value is not at least one day or is above the top of the setting's range is refused at composition, and every Upload with it (ADR-001 §4.2.4).
