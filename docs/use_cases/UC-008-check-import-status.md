# Use Case: Check Import Status

## Overview

**Use Case ID:** UC-008  
**Use Case Name:** Check Import Status  
**Primary Actor:** Operator  
**Goal:** See at a glance, for every Budget, whether the Budget App is up to date with each Source and Bank Account, how each Account Balance compares with its Budget Account, and what to do wherever something is blocked  
**Trigger:** Operator opens Slussen  
**Status:** Approved  

**Requirements:** [FR-003, FR-011, FR-012, FR-032, FR-060, FR-061, FR-062, FR-063, FR-064, FR-065, FR-066, FR-095, FR-103, FR-109, FR-110, NFR-005, NFR-018, NFR-019, NFR-023, NFR-025, C-015](../requirements.md)

## Preconditions

_None — opening Slussen before any Bank Account is added is handled by A10._

## Main Success Scenario

1. Slussen shows, from what it last stored and without contacting any Source or the Budget App, a compact overview of every Budget with its number of Eligible Transactions, its number of Bank Transactions waiting for a decision, and any Blocked Reason, together with inline actions to read the Budget App again (UC-003), fetch all Data Providers (UC-001 A11) and copy all Account Balances as text (UC-015).
2. Slussen shows every Bank Consent that expires within the consent warning lead time, with its expiry date and the action that renews it (UC-007).
3. Slussen records the start of the session in the Decision Journal (UC-011 BR-001).
4. Operator selects a Budget.
5. Slussen shows only that Budget's Sources, Bank Accounts and Bank Transactions with their Transaction Statuses.
6. Slussen shows each Source's Source Health with its time and, separately, its Freshness concisely, and shows a Bank Account's Source Health, Freshness or non-zero count of Bank Transactions not yet uploaded on the Budget's list only when it differs from its Source or is blocked (BR-003, NFR-025).
7. Slussen shows the Bank Accounts mapped into the Budget in one concise list (BR-013) under the shared times they were last checked and the Budget App was last read, giving each Bank Account's Account Balance beside its balance difference from its Budget Account (highlighting non-zero differences, marking zero difference subtly, and showing a Bank Account's own time only when it differs from the shared header).
8. Slussen shows, for every Bank Account or Source that cannot be fetched or uploaded, its Blocked Reason together with the action that removes it or the time it ends.

## Alternative Flows

### A1: Stored Data Cannot Be Read

**Trigger:** A part of the stored data cannot be read (step 1)  
**Flow:**

1. Slussen keeps the unreadable original unchanged and starts that part from its last good content, or from its default content when there is none.
2. Slussen shows a notice naming the part that could not be read, what that part started from and the next action, or that none is needed (BR-012).
3. When the part holds Decision-Critical Data, Slussen opens a First Upload Matching, so that no Upload Plan is prepared until the Operator has confirmed it (BR-009); damage to any other part, such as the Decision Journal, opens none and changes no Upload Plan or Upload.
4. Use case continues at step 2.

### A2: Account Balance Outdated

**Trigger:** The Account Balance of a Bank Account is older than the outdated-balance limit (step 7)  
**Flow:**

1. Slussen hides the difference and marks the Account Balance as outdated, also in the list of BR-013, where it stays.
2. Use case continues at step 7 for the next Bank Account.

### A3: Currency Mismatch

**Trigger:** The Bank Account's currency differs from its Budget's currency (step 7)  
**Flow:**

1. Slussen hides the difference and shows the Blocked Reason "currency mismatch"; in the list of BR-013 the Account Balance stays, with the Bank Account's own currency.
2. Use case continues at step 7 for the next Bank Account.

### A4: Balance Not Known

**Trigger:** No Account Balance is stored for a Bank Account, or the Budget App has not yet reported the balance of its Budget Account (step 7)  
**Flow:**

1. Slussen shows which balance is not known and shows no difference; in the list of BR-013 a Bank Account without an Account Balance stays and says so.
2. Use case continues at step 7 for the next Bank Account.

### A5: Recent Fetch Outcomes

**Trigger:** Operator asks for the recent Fetch outcomes (step 8)  
**Flow:**

1. Slussen shows the most recent Fetches (BR-008) with Source, time, whether the Operator or the Fetch Schedule started them, and outcome.
2. Use case ends.

### A6: Operator Takes the Remedy

**Trigger:** Operator chooses the action of a Blocked Reason (step 8)  
**Flow:**

1. Slussen starts the use case that removes the reason: Grant Bank Consent (UC-007) for a missing or expiring Bank Consent, Manage Account Mappings (UC-009) for an unrecognised Bank Account, Fetch Transactions (UC-001) for a failed Fetch.
2. Use case ends.

### A7: Backed-Up Data Nears the Backup Limit

**Trigger:** The data Slussen includes in device backups has reached the backup warning threshold of the backup size limit Android sets (step 1)  
**Flow:**

1. Slussen shows a warning with the current size of the backed-up data and Android's limit, that Android makes no backup at all once the limit is passed, what a lost phone then loses since the last backup, and that Slussen offers no action that makes the backed-up data smaller (BR-010; S-B-114, proposed).
2. Use case continues at step 2.

### A8: First Upload Matching Open

**Trigger:** A First Upload Matching is open (step 1)  
**Flow:**

1. Slussen shows that Uploads wait for First Upload Matching, with its explanation, the reason line of the cause of each open one and the action "Start First Upload Matching", as information and not as an error (BR-009).
2. Use case continues at step 2.

### A9: Operator Confirms First Upload Matching

**Trigger:** Operator chooses the action "Start First Upload Matching" of the Blocked Reason "Uploads wait for First Upload Matching" (step 8)  
**Flow:**

1. Slussen starts Compare With the Budget App (UC-003), which reads every Budget the Budget App lists (UC-003 BR-019), when no Comparison that read every Budget has run since First Upload Matching opened, or when the Operator asks to compare again, showing each Budget as it is read; when the Budget App cannot be read, First Upload Matching stays open, Slussen says which Budget could not be read, also one it does not serve, and the use case ends.
2. Slussen shows the result, the Transaction Statuses of every Budget with every Bank Transaction the Budget App already holds marked, for each Budget the time of its read, the number already in the Budget App, the number that would be uploaded, the number waiting for a decision and the number not compared yet, and the time of the last Comparison that read every Budget, and asks the Operator to tick that they have looked at it and checked the Budget App.
3. Operator ticks it and confirms, or cancels and the use case ends. While a Bank Transaction of a mapped Bank Account is not compared yet, Slussen refuses the confirmation, says how many there are in each Budget and offers to compare again.
4. Slussen closes First Upload Matching, so that Uploads are available again, and records the confirmation in the Decision Journal.
5. Use case ends.

### A10: No Bank Account Added Yet

**Trigger:** No Bank Account is added yet, for example on the first opening after a new installation (step 1)  
**Flow:**

1. Slussen shows, instead of the overview, only the notices of stored data that could not be read (A1), if any, and below them one card that leads to Settings and names what comes next in setting up Slussen, for example entering the Budget App's credentials (BR-011, UC-013 BR-008).
2. Slussen records the start of the session in the Decision Journal (UC-011 BR-001).
3. Use case ends.

## Postconditions

### Success Postconditions

- The Operator has seen, for every Budget, its number of Eligible Transactions and whether anything is blocked, and for the selected Budget the Source Health, Freshness, transactions not yet uploaded, Account Balances, differences and Blocked Reasons of every Source and Bank Account.

### Failure Postconditions

- No Source and no Bank is contacted, and nothing is written to the Budget App.
- Unreadable stored data is kept unchanged and is never shown as valid.
- A First Upload Matching is never closed without a Comparison that read every Budget and the Operator's confirmation.

## Business Rules

### BR-001: Opening Costs No Bank Access

Opening Slussen shows only stored data. It never contacts a Source, a Bank or the Budget App.

### BR-002: Expiry Warning

Every opening of Slussen shows each Bank Consent whose reported expiry date lies within the consent warning lead time (7 days by default, a number the Operator can change, UC-010), with its expiry date and the renew action. The warning never blocks a Fetch. It appears only when Slussen is opened and is never a notification.

### BR-003: Health and Freshness Are Separate

Source Health shows only the outcome of the last Fetch, or of the last Transaction File import for a file-imported Bank Account (UC-002 BR-006). Freshness shows only how old the data is. Old data never changes the Source Health. On a Budget tab, each healthy Source shows Source Health and Freshness concisely in one summary block. On the Budget's Bank Account list, a healthy Bank Account whose Source Health and Freshness match its Source omits repeated Source Health, Freshness and zero-count badges (NFR-025), and displays only non-zero counts of Eligible Transactions, Bank Transactions waiting for a decision (counting those in Guessed Transfers apart when non-zero), or a Blocked Reason; full Source Health and Freshness are always available in the Bank Account's detail view (BR-014). A Bank Transaction that is Outcome Unknown is counted in the Budget of its Sent Record's Budget Account, where alone it can be sent again (UC-006 BR-007), not in the Budget its Bank Account is now mapped into. Its details agree with the counts: one counted as an Eligible Transaction says that it is sent again under the same Import Identifier, never that it is not Eligible (S-B-134). When its Bank Account is no longer mapped into that Budget, that Budget shows the count on a line of its own, which names the Bank Account and the Budget it is now mapped into, or says that it is mapped into none, so that the count of the Budget equals the sum of its lines.

### BR-004: Outdated Balances

When an Account Balance is older than 36 hours (36 by default, a number the Operator can change, UC-010), its difference is hidden and the Account Balance is marked as outdated. An Account Balance the Data Provider gives only a date for holds for that whole date, so its age counts from the end of that date in UTC, or from the time Slussen received it when that came first (S-B-139).

### BR-005: Balance Difference

The difference is the Account Balance minus the balance of the Budget Account as the Budget App last reported it (UC-003), both in the Budget's currency, shown with the time each balance was read: for the Account Balance, the time the Data Provider says it was reported ("balance as of …"), or that date alone when the Data Provider gives a date and no time, as the Bank means it and not moved into the device's time zone (S-B-139). Slussen says that the balances match only where it shows a difference and that difference is zero; never where the difference is hidden or a balance is not known. A non-zero difference is visually highlighted for reconciling; a zero difference is shown subtly on the line.

### BR-006: Blocked Reasons and Their Remedies

Each Blocked Reason is shown with the action that removes it: missing or expired Bank Consent, grant it (UC-007), and for one the Bank refused before its expiry (UC-001 A9), that time and that the Bank refused it, with the action that renews it; unrecognised Bank Account, confirm or identify it (UC-009); waiting for the provider, the time the wait ends; a failed Fetch, the time of the failure and the action that fetches again (UC-001); Request Limit reached or access limit reached, the time the limit frees up; credentials refused or missing, enter them (UC-014); not delivered by the Data Provider, the time of the Fetch, the action that fetches again and the advice to check the Bank Account at the Data Provider (UC-001 A19); the Bank's sign-in at the Data Provider needs you, sign in to the Bank again at the Data Provider and fetch again (UC-001 A20); currency mismatch, move the Account Mapping (UC-009 A8); Import Identifiers of an earlier version, for a Bank Account that has no identifier key (ADR-008 §2a): nothing of it is uploaded, since its earlier Uploads could not be found again after a new installation, and Start Over gives it a key (UC-010 A12); Budget no longer in the Budget App, for a stored Budget the Budget App no longer lists: its Budget Accounts count as not listed, so that an unsettled send to one of them offers the Operator's decision of UC-004 A13, and nothing of it is read or sent until the Budget App lists it again; Budget Account no longer in the Budget App, for a Bank Account whose Account Mapping names a Budget Account the Budget App's latest list of the Budget's Budget Accounts no longer holds: nothing of it is planned or sent until the Operator maps it again (UC-009 A8); Uploads wait for First Upload Matching, start First Upload Matching: compare with the Budget App and confirm (BR-009).

### BR-007: One Budget at a Time

Each Budget, with its own currency, is shown as its own workspace with only its own Sources, Bank Accounts, Bank Transactions and number of Eligible Transactions. The overview of every Budget shows counts and blocked states only and never mixes the transactions of two Budgets. It pairs the Fetch all Data Providers action with the action that copies the Account Balances of all Budgets as text, each Budget apart (UC-015), presents the Budget App read time and its Read again action inline, keeps Fetch feedback concise, omits "Nothing blocked" and zero-count badges on clean Budget cards (NFR-025), and shows no Account Balance itself.

### BR-008: Recent Fetches

Slussen keeps the most recent Fetches with Source, time, who started them and outcome: 60 by default, a number the Operator can change (UC-010). Every time Slussen shows is in the device's local time.

### BR-009: First Upload Matching

After Slussen starts from Decision-Critical Data that may lack what it last recorded (UC-006 BR-017), every opening shows that Uploads wait for First Upload Matching, until the Operator confirms it. Its short name is First Upload Matching, its Blocked Reason reads "Uploads wait for First Upload Matching", and its action reads "Start First Upload Matching". It holds Uploads back and is not a failure, so it is always shown as information and never as an error: as plain information after a new installation, and as a caution after a restore from a device backup or a start from the last good copy, also while one of those is open beside one of a new installation.

The explanation is the same in every case, with the Budget App's name where it says the Budget App: "Before Slussen uploads anything, it compares the transactions it fetched with what is already in the Budget App and marks every match, so that what is already there is not uploaded again; a transaction that resembles one typed there waits for your review. You look at the result and confirm; until then nothing is uploaded. Fetching works as usual. A transaction you deleted in the Budget App after Slussen had uploaded it may come back there once, waiting for your approval; delete it again." The last sentence says what UC-006 BR-017 allows.

Below it, Slussen shows one reason line for what it started from. After a new installation: "This is a new installation. Your earlier importer, the Budget App's own bank import or you by hand may already have added some of these transactions to the Budget App." After a restore from a device backup: "Slussen was restored from a backup. It may have uploaded transactions after the backup was made that its records no longer show." After a start from the last good copy: "Slussen's records could not be read, so it started from its last good copy, or from empty records when it had none. Anything uploaded after that copy was made is not in its records." Slussen knows neither the date of the backup nor the date of the last good copy, so no line names a date. While more than one First Upload Matching is open, the line of each cause is shown once.

The Operator can confirm First Upload Matching only after a Comparison that read every Budget has run since it opened (UC-003 BR-019) and while no Bank Transaction of a mapped Bank Account is not compared yet, since after the confirmation the rules that hold only while a First Upload Matching is open no longer apply to it; one confirmation closes every open one. A read of a read period that becomes owed while First Upload Matching is open, by a longer read period (UC-010 step 5) or by a served Budget that gains a Budget Account (UC-013 step 4), undoes that Comparison: it must run again before the Operator can confirm. The confirmation is recorded in the Decision Journal.

After a change that makes the read period longer while no First Upload Matching is open (UC-010 step 5), a First Upload Matching opens with its own cause, since the days added may hold transactions an earlier installation uploaded that only its rules recognise; its reason line reads "The period Slussen reads from the Budget App became longer. The days added may hold transactions uploaded before that Slussen's records do not show." It is shown as plain information.

### BR-010: Backup Size Warning

Android backs up at most 25 MB of an app's data and makes no backup at all when the data is larger, a limit Android sets (C-015). When the data Slussen includes in device backups reaches the backup warning threshold of that limit (80% by default, a number the Operator can change, UC-010), every opening of Slussen shows a warning with the current size and the limit. The Decision Journal, logs, Bank Consents, Bank Sessions and other data that are never backed up do not count.

Slussen has no action that makes the backed-up data smaller and keeps what it stores; only Start Over (UC-010 A12) makes it smaller, by deleting everything. So the warning also says honestly what that costs (S-B-114, proposed): Slussen goes on working above the limit, but a lost or replaced phone then loses everything changed since the last backup Android made, the Account Mappings, the Operator Settings and the Review Decisions and Transfer Decisions among it; after a restore of that older backup, First Upload Matching only prevents duplicates (BR-009) and brings none of them back. Slussen offers no action for it and keeps no rule of its own on what it stores, so that nothing is deleted to make the backup fit.

### BR-011: First Opening Leads to Settings

While no Bank Account is added, opening Slussen shows nothing but the notices of stored data that could not be read (A1, BR-012), if any, and below them one card that leads to Settings, where setting up Slussen starts (UC-013 BR-008), and names the next thing to do there, the first one UC-013 BR-008 recommends that is not yet done: for example entering the Budget App's credentials, choosing the Budgets, fetching a Data Provider or granting a Bank Consent, or mapping the imported Bank Accounts. Nothing else is shown, not even the First Upload Matching that a new installation opens (A8, UC-006 BR-017), since nothing can be prepared for Upload before a Bank Account is added. From the first added Bank Account on, opening Slussen shows the overview of the main success scenario.

### BR-012: Notices of Stored Data That Could Not Be Read

The notice of A1 names the part that could not be read with the name below, says that its unreadable original is kept unchanged on the device, and says what the part started from and what comes next:

- Stored transactions, decisions and settings: Slussen started from its last good copy, made at an earlier start of Slussen, so anything changed after that copy was made is not in it: the Operator Settings and the Review Decisions and Transfer Decisions went back to that copy too (S-B-115, proposed). The next actions are to check in Settings that the Budgets, Bank Accounts and Account Mappings are as the Operator left them and, while one is open and shown with the notice, the First Upload Matching (BR-009). Without a last good copy Slussen started from empty records with every default, so what was set up before is not in Slussen's records; no Bank Account is then added, so the notice stands above the card of BR-011 and names setting Slussen up again with that card as the next action.
- Service credentials, Bank Consents and Offered Bank Accounts: this part has no last good copy, so it started empty. The next actions are to enter the credentials of each service again on its page in Settings (UC-014) and to grant each Bank Consent again (UC-007); the Offered Bank Accounts come back with the next Fetch or Bank Consent. Nothing else is affected, and no First Upload Matching is opened.
- Decision Journal: it has no last good copy, so it started empty and is never said to start from one. Nothing else is affected and no action is needed (NFR-006).

### BR-013: Balance List

A Budget tab unifies its Bank Account cards and its balance overview into one concise list of every Bank Account mapped into it, one compact entry per Bank Account, under the shared header naming when the Bank Accounts were last checked and when the Budget App was last read. Each entry shows the Bank Account name (and its Budget Account name in the Budget App where different, never a Bank Account number), its Account Balance (a debt as a negative amount, as in the Budget App), its balance difference (BR-005), and any non-zero pending count or Blocked Reason. A Bank Account whose Account Balance is outdated (A2), currency-mismatched (A3) or not known (A4) stays in the list and says so; it is never left out, and a balance that is not known is never shown as 0. Tapping an entry opens that Bank Account's detail view (BR-014).

The shared check time above the list is the start of the most recent Fetch that brought an Account Balance of one of the mapped Bank Accounts. A Bank Account whose Account Balance came with another Fetch shows the start of that Fetch on its own entry when the shown times differ. A Fetch that brought no Account Balance of a Bank Account changes no time for it. The time of the check is distinct from the time the balance holds for, which BR-005 shows.

While at least one Bank Transaction or Guessed Transfer of the Budget waits for a decision, the Budget tab shows a single unified "Waiting for your decision" entry above the list combining both counts (UC-005 BR-017); when 0 wait, no separate Transfers or decision banner appears at the top of the Budget tab (NFR-025). Showing the list uses only stored data (BR-001) and changes nothing in the Budget App: reconciling stays with the Operator.

### BR-014: Concise Bank Account Detail and Dense Transaction Rows

A Bank Account's detail screen shows a compact header naming its Account Mapping and balance comparison summary, with Source Health, Freshness, Start Date, Funded By or Transfer Partner, and status definitions placed in an info overlay rather than occupying space above the list; any Blocked Reason or outdated-balance notice remains visible at the top. Each Bank Transaction line keeps date, payee, amount and Transaction Status on one compact line. Dates omit the year when unambiguous within the current or recent period and show the full year for older dates. Routine Already In Budget App and New entries omit boilerplate explanation sub-lines; a reason sub-line appears only when the status requires specific context (doubtful statuses, Match For Typed Entry, Transfer details, Outcome Unknown, boundary statuses such as Before Start Date or Too Old, or an Operator decision) (NFR-025). No Upload Plan button appears on a Bank Account screen (UC-006 BR-002).
