# Build-out: the operator's end list

For the merge of draft PR #37 (branch `build-out`). Drawn from `docs/build_out_plan.md` §0, §6 and §7 and from the reviews in `docs/reviews/build_out_reviews/`, as of 2026-12-11 (commit 73cf3da, before Wave 7's closing).

**Answered on 2026-12-11:** every S-B row approved as amended (S-B-63 and S-B-85 subject to §7 A1's audit); the answers to the questions are in the plan's §0 (2026-12-11). New rows from those answers, S-B-112 to S-B-116, are in group L, approved the same day. S-B-117 and S-B-118, from live cases 13 and 8, are in group M, approved on 2026-12-27; S-B-119, from case 28, approved on 2026-12-26 and built; G-53 decided the same day as the reader change, S-B-120, built. S-B-121, from checklist row D3, approved on 2026-12-26 and built. S-B-122 to S-B-126, from the audit A1, approved on 2026-12-26 and built; S-B-127, from live case 31, and S-B-128 to S-B-131, from the questions G-55, G-50, G-56 and G-57, approved on 2026-12-26 and built.

**New on 2026-12-27:** S-B-132 and S-B-133 (the lines of the HSA on the SimpleFIN feed that only move its own cash) are built and approved ("Yes, approve both"). They are on the phone, and G-65 is settled: the real lines are recognised.

## 1. How to use this list

- **Approve or refuse** each specification change in section 2. A refusal means rework before the merge (plan §2, point 3).
- **Answer** the questions in section 3, the first table first. Where you give no answer, what is built stays.
- **Before the first real Upload, run the plan's §7 in the order you decided on 2026-12-11:** the Windows gate (part B), then every E-10 live case on a throwaway Budget (part F), so the live results firm up the specification; then the strongest model's audit of C3, C5a and C5b, once, on the result (row A1); the first real Upload (part G) last.

## 2. Specification changes to approve (S-B-nn)

All 111 rows of plan §6 (S-B-01 to S-B-111). "Status" says whether you have already given your word. Everything not marked otherwise is **to approve**. "Your answer Q-nn" means the row writes down an answer you gave on 2026-11-26. You gave the substance, but the wording is still to approve.

**Already decided by you (plan §0):**
- **2026-12-10, G-47 yes:** S-B-98, S-B-100 and S-B-101 (group D). You set one condition: the Bank Account's key never changes. The details the reviews added afterwards are still to approve.
- **2026-12-10, "write them, each proposed for approval at merge":** S-B-88 to S-B-97. You allowed them to be written, but not yet approved them. For S-B-96 you chose the narrow form.

### A. Transfers and Transfer Decisions

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-02 | A decided Transfer keeps its decision when things around it change. It is dissolved, journaled and detected again only when its own sides are no longer valid. Retiring a Bank Account keeps the decision until Restore. | UC-005, UC-003, entity model, ADR-002 O-5 | Your answer Q-11 |
| S-B-03 | The grace period ends only a Lonely Transfer you have not decided. A decided one waits, and its missing side joins it when it arrives. | UC-005, FR-051, entity model, ADR-002 O-5, `transfers.html` | Your answer Q-12 |
| S-B-04 | Choosing another Budget Account for a Transfer takes the other side in a fixed order. It is refused, with the reason, when every candidate is already decided or uploaded, so the same money is never written twice. | UC-005 (A3, new A10, BR-016), entity model, ADR-002 O-13, ADR-007, mockups | Your answer Q-13 |
| S-B-05 | A Transfer's paying Budget Account may stay empty while Slussen proposes none. Confirm then needs both sides chosen. | entity model, UC-005, ADR-002, `transfers.html` | Approved 2026-12-11 |
| S-B-08 | Split stays until you change it: its Transfer Legs are compared as ordinary transactions and join no other Transfer. | UC-005, entity model, `transfers.html` | Approved 2026-12-11 |
| S-B-09 | A Transfer Leg whose decision no longer holds keeps its whole Transfer back until you decide again. | UC-005, UC-004, entity model | Approved 2026-12-11 |
| S-B-13 | Slussen proposes whether to keep your answer as a Funded By or Transfer Partner, but only your answer sets one. | UC-005 | Approved 2026-12-11 |
| S-B-15 | A Funded By that no longer applies is named and said not to apply, never called missing. | UC-005, `transfers.html`, `index.html` | Approved 2026-12-11 |
| S-B-17 | A Transfer you split or hold back is never dissolved by a change around it. Holding back wins over a Re-upload. | UC-005, UC-004, entity model | Approved 2026-12-11 |
| S-B-64 | The late other side of an uploaded Lonely Transfer is Needs Review, never New, so it is not written a second time beside its Transfer Counterpart. | UC-003, UC-004, UC-005, entity model | Your answer Q-10 |
| S-B-65 | A transaction already uploaded as ordinary never becomes a Transfer Leg. A deleted linked send's other side takes its status from the Transfer Counterpart instead of staying stuck. | UC-005, entity model | Your answer Q-07 |

### B. The Comparison and Review Decisions

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-06 | States which decisions are locked once something was sent, and which you can still change. | UC-004, UC-005, entity model, `review-decision.html` | Approved 2026-12-11 |
| S-B-07 | A Review Decision gives way to an earlier rule (Before Start Date, Too Old, In The Future). It is kept, and applies again later. | UC-004, UC-003, entity model, `review-decision.html` | Approved 2026-12-11 |
| S-B-14 | A Re-upload of a Bank Transaction that was never sent takes the first Re-upload number. | ADR-008 §5, entity model | Approved 2026-12-11 |
| S-B-16 | A Re-upload is used up by its send. If the Budget App deletes that copy again, only a new choice of yours sends it again. | UC-004, UC-003, entity model, `review-decision.html` | Your answer Q-09 |
| S-B-26 | While a Budget owes a read of its read period, no decision is taken on its transactions, and the read is offered. | UC-004 (new A12), UC-005 (new A11), UC-003, ADR-002, ADR-007 | Approved 2026-12-11 |
| S-B-66 | A sent transaction is always compared with where it was sent. A send the Budget App no longer holds is Deleted In Budget App (Re-upload only), never New, and only after a read made after the send. | UC-003, entity model | Approved 2026-12-11 |
| S-B-67 | A transaction that looks like an earlier Upload of Slussen's that nothing here holds (an earlier installation's, or a file cut differently) is Needs Review, never New. | UC-003 | Approved 2026-12-11 |
| S-B-73 | At review, a transaction that differs from one already sent only in its text, or in a date close by, is shown with that hint. | UC-004 A4 | Approved 2026-12-11 |
| S-B-82 | A Re-upload's identifier found in the Budget App counts as present. The Re-upload is used up and never sent again under a later number. | UC-004, UC-003, ADR-008, entity model | Approved 2026-12-11 |
| S-B-88 | Your two answers to an unknown outcome become stored outcomes of their own: Operator Confirmed here, Operator Set Aside in S-B-91. A Budget the Budget App no longer lists is blocked. | entity model, UC-003, UC-004, UC-005, UC-008, UC-009, ADR-002, ADR-007 | You allowed it to be written (2026-12-10); to approve |
| S-B-89 | Reasons that mean "never New" come first. An Import Anyway holds only against the one Budget App Transaction it was decided on. | UC-003, UC-004, UC-009, entity model, ADR-002 | Allowed 2026-12-10; to approve |
| S-B-90 | A send found under its Import Identifier in any Budget Account is settled as written there and never sent again. | UC-003 | Allowed 2026-12-10; to approve |
| S-B-91 | "It is not" gets its own outcome, Operator Set Aside, instead of staying unknown for good. | entity model, UC-004, ADR-007 | Allowed 2026-12-10; to approve |
| S-B-92 | The other side of a deleted linked send, with no counterpart ever known, is Transfer Counterpart Changed. It is never treated as arrived. | UC-005 | Allowed 2026-12-10; to approve |
| S-B-93 | While a linked send is not settled, a transaction that could be its late other side offers Defer only. | UC-004 | Allowed 2026-12-10; to approve |
| S-B-95 | You can withdraw either answer to an unknown outcome, within limits that keep a send from being doubled. | UC-004, entity model | Allowed 2026-12-10; to approve |
| S-B-108 | The choice "It is in the Budget App" or "It is not" is offered for every unknown outcome that Slussen will not send again as it was. | UC-004 A13 | Approved 2026-12-11 |

### C. Account Mappings

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-10 | A move or a new Account Mapping never targets a Manually Kept Account. The mockup is corrected. | UC-009, ADR-002, `account-mappings.html` | Approved 2026-12-11 |
| S-B-11 | A Funded By or Transfer Partner is kept through a move of the Account Mapping, and applies again once it fits. | UC-005, entity model | Approved 2026-12-11 |
| S-B-12 | After a change of an Account Mapping, the statuses are given again from stored data only. Uploads wait until that is done. | UC-009 (new BR-015), UC-005, ADR-002, ADR-007 | Approved 2026-12-11 |
| S-B-71 | A Transfer Counterpart that a send created counts in the guard that stops a move or removal of an Account Mapping. | UC-009, ADR-002 | Approved 2026-12-11 |

### D. The Import Identifier and `slussen.db` version 7 (its own change, as you asked)

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-98 | Only points on: the audit's finding 8 is done by S-B-100 and S-B-101. Finding 12 changed code only. | none | Decided by you 2026-12-10 |
| S-B-100 | Import Identifier version 2 adds the Bank Account's own key. The key is set once and never changed, so the same Bank Account always gives the same identifiers, also after a new installation or Start Over. No transaction is ever sent under version 1. | ADR-008, UC-003, FR-074, entity model, ADR-002 O-15 | The substance decided by you 2026-12-10 (G-47). The `B:` key and the no-send rule, added later, are to approve |
| S-B-101 | `slussen.db` version 7 adds the key column. In one step, all or nothing, it rewrites the stored identifiers, but only while nothing was ever sent. | ADR-002 §7, entity model | The substance decided by you 2026-12-10 (G-47). The later `B:` amendment is to approve |

### E. Uploads

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-61 | "Review Upload Plan" reads and compares that Budget first, then prepares the plan. | UC-006 (new A15), ADR-007, UC-003, `upload-plan.html` | Your answer Q-06 |
| S-B-62 | How the YNAB part writes and reads each answer. A refused list is sent again one by one, so only the refused item is Rejected. | ADR-001 §4.2.4, new §4.2.5, UC-006 | Your answer Q-08 |
| S-B-63 | If the credentials are refused or the request gate stops a call during an Upload, everything left is Unknown and nothing more is sent. | ADR-007 §6 | Approved 2026-12-11 |
| S-B-68 | One Upload Plan covers one Budget. Its header row holds that Budget's change cursor. | ADR-002, ADR-007 | Approved 2026-12-11 |
| S-B-69 | A decision taken while a plan is open replaces the plan. A Scheduled Fetch that waited starts however the pause ends. | ADR-007 | Approved 2026-12-11 |
| S-B-74 | Says what "leaving" a plan means, and how the outcome is shown again later. | UC-006, entity model, `upload-outcome.html` | Approved 2026-12-11 |
| S-B-75 | A payee or memo that is too long is shortened cleanly. The Import Identifier is made from the full text. | ADR-001 §4.2.4 | Approved 2026-12-11 |
| S-B-76 | The evidence before the first real Upload is your own checklist with the live tests. The app has no switch for it. | ADR-005 §7, plan §7, `requirements.md` C-009, ADR-002, UC-003, UC-006, UC-008, mockups | Your answer Q-04 |
| S-B-78 | A send whose outcome is unknown is tried again only to its own Budget Account and Budget, never elsewhere. | UC-006, UC-003, UC-009, ADR-007, ADR-001, entity model | Approved 2026-12-11 |
| S-B-79 | The writer checks the Budget's Budget Accounts before it sends, and sends nothing to one that is gone. A refusal that is not about the token keeps its own reason. | ADR-001 §4.2.5, ADR-005 E-10 | Approved 2026-12-11 |
| S-B-81 | A retry records whether it went as a linked transfer. | ADR-002, ADR-007 | Approved 2026-12-11 |
| S-B-85 | A new outcome, NotSent, for an item that never left. A Bank Account mapped to a Budget Account the Budget App no longer lists is blocked. | ADR-001, ADR-002 O-8, ADR-007, UC-008, UC-004 (new A13), UC-003 | Approved 2026-12-11 |
| S-B-86 | A refused retry of an unknown send stays Unknown. Rejected is only for a send that no earlier request could have stored. | UC-006, ADR-007 | Approved 2026-12-11 |
| S-B-87 | Says in which Budget an unknown outcome is counted, and adds the one extra read needed to clear a new counterpart. | UC-008, ADR-007, ADR-001 | Approved 2026-12-11 |
| S-B-94 | A send that is not settled is tried again whatever the Upload Window and the Start Date say. | UC-003, ADR-007 | Allowed 2026-12-10; to approve |
| S-B-97 | One plan never holds an ordinary item for the unsettled side of its own linked transfer. | ADR-007 §4 | Allowed 2026-12-10; to approve |
| S-B-99 | Adds the E-10 live cases 25 to 30. | ADR-005 §7 | Allowed 2026-12-10; to approve |
| S-B-106 | With a Budget App that accepts a reused Import Identifier, one Import Anyway allows only one resend. | ADR-007 §4, UC-004 | Approved 2026-12-11 |
| S-B-107 | A Re-upload of a Transfer Leg that was never sent goes in its own shape. Operator Confirmed offers no Re-upload. | ADR-007 §4 | Approved 2026-12-11 |

### F. First Upload Matching

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-70 | Its Comparison counts as done only after a read of every Budget with a mapped Bank Account. | UC-003 | Approved 2026-12-11 |
| S-B-77 | Its page no longer says that the Comparison is not built. | `first-upload-matching.html` | Approved 2026-12-11 |
| S-B-83 | Its Comparison reads every Budget the Budget App lists, served or not, so an earlier Upload is found wherever it is. | UC-003, UC-008, entity model, ADR-002 | Approved 2026-12-11 |
| S-B-84 | While it is open, a match to a Typed Entry waits as Needs Review. The explanation no longer promises that nothing ends up twice. | UC-003, UC-008, mockups | Approved 2026-12-11 |
| S-B-102 | It can be confirmed only once every Bank Transaction is compared. The counts not compared are shown for each Budget. | UC-008, UC-013, ADR-002 | Approved 2026-12-11 |
| S-B-103 | A Budget you do not serve owes a read only while it is open, or when you serve that Budget again. | UC-003, UC-013, ADR-002 | Approved 2026-12-11 |
| S-B-104 | Making the read period longer opens a new First Upload Matching, because the added days may hold earlier Uploads. | UC-010, UC-008, ADR-002, entity model | Approved 2026-12-11 |
| S-B-105 | When a complete first read no longer returns a stored copy, that copy is marked deleted, so a Re-upload becomes your decision. | UC-003, ADR-002 O-4 | Approved 2026-12-11 |

### G. Settings and the Decision Journal

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-18 | The mockup follows the use case: the Fetch Schedule's range, and the default Bank Transfer Descriptions as UC-010 lists them. | `settings.html` | Approved 2026-12-11 |
| S-B-19 | How the Decision Journal's size is measured, and when its oldest entries are removed. | UC-010, entity model, ADR-002 §9 | Approved 2026-12-11 |
| S-B-20 | "Added by you" on a description is worked out, not stored. Entries are trimmed, and a list may be empty. | UC-010, entity model | Approved 2026-12-11 |
| S-B-21 | A change of settings gives the statuses again. If the change makes the read period longer, each Budget owes a full read before any Upload Plan; this closes a way to a duplicate. | UC-010, UC-003, UC-006 (new A14), UC-013, ADR-002, ADR-007, mockups | Approved 2026-12-11 |
| S-B-22 | Stored times stay as they were stored. Keeping fewer recent Fetches removes the older ones. | UC-010, entity model, ADR-002 | Approved 2026-12-11 |
| S-B-23 | The Journal Export is one JSON file. The row says what that file holds and how. | UC-011, `journal-export.html` | Approved 2026-12-11 |
| S-B-24 | An export that fails removes its partial file, or names it as incomplete. | UC-011, ADR-002, `journal-export.html` | Approved 2026-12-11 |
| S-B-25 | A Decision Journal entry never holds a payee or memo. | entity model, UC-011, `journal-export.html` | Approved 2026-12-11 |
| S-B-27 | A description made only of stars is refused. | UC-010, entity model | Approved 2026-12-11 |
| S-B-28 | The export reads the Decision Journal in short reads, so that it never holds the Decision Journal up. | ADR-002 §9, UC-011 | Approved 2026-12-11 |

### H. Transaction Files and the Scheduled Fetch

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-29 | The exact format of the HSA CSV export and the recipe for its reference, with test vectors. Anything the description leaves open rejects the file. | ADR-001 new §4.3.1 | Your answer Q-01 (the sample) |
| S-B-30 | How a file's lines are counted against stored ones, so that no transaction gets a second Import Identifier. | UC-002, ADR-002 O-3, ADR-008, glossary | Approved 2026-12-11 |
| S-B-31 | Says what a file's transaction count means. | UC-002, entity model, `budget.html` | Approved 2026-12-11 |
| S-B-32 | A transaction with no currency is in the Bank Account's currency. Another currency rejects the whole file. | UC-002, ADR-001 | Approved 2026-12-11 |
| S-B-33 | A later file's copy of a stored transaction leaves the stored one as it is. | UC-002 | Approved 2026-12-11 |
| S-B-34 | Says where later files are imported from. A file has no size limit. | UC-002, `connections.html`, `index.html` | Approved 2026-12-11 |
| S-B-35 | If the Comparison after an import cannot read the Budget App, the import stays and its transactions wait as not compared yet. | UC-002 | Approved 2026-12-11 |
| S-B-36 | A rejection names the line and the column, never a value from the file. | ADR-001, entity model | Approved 2026-12-11 |
| S-B-37 | The list of device permissions, and nothing beyond it. | NFR-022, ADR-001 §5 | Your answer Q-14 |
| S-B-38 | How the Scheduled Fetch runs. It waits while an Upload Plan is open or being written. It never uploads and is never retried. | UC-001, UC-010, ADR-007, `budget.html` | Your answer Q-14 |
| S-B-39 | The New Transaction Notification's number, and the one time the device asks for permission. | UC-001, `overview.html`, `settings.html` | Your answer Q-14 |
| S-B-40 | A Fetch of one Budget fetches only what that Budget needs. | UC-001 A11 | Approved 2026-12-11 |
| S-B-41 | The mockups call the File Format "HSA CSV export". | `budget.html` | Approved 2026-12-11 |
| S-B-80 | A line the Bank rewords or moves within the dates of a later file is Needs Review, never New. | UC-002 | Approved 2026-12-11 |
| S-B-96 | The same rule, for a line moved to just before the file's oldest date, kept narrow as you asked. A moved line outside both cases still comes in New. | UC-002 | Narrow form your choice 2026-12-10; to approve |

### I. Enable Banking and Bank Consents

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-42 | The Bank Consent contract and the Enable Banking part, each rule taken from its documentation. | ADR-001 (new §4.1.1), UC-009 | Approved 2026-12-11 |
| S-B-43 | You choose the Bank by country. The row sets the return address, with pasting the address as the way back. | UC-007, ADR-001 §5 | Your answers Q-02, Q-03 |
| S-B-44 | Adds the flows UC-007 lacked: unreachable, held back, abandoned, no browser. | UC-007, UC-001, ADR-002, ADR-007 | Approved 2026-12-11 |
| S-B-45 | `device.db` version 2, for Bank Consents. | ADR-002, entity model | Approved 2026-12-11 |
| S-B-46 | Which requests count as made with you present, and how Unattended Access is counted. Slussen looks up no IP address. | UC-001, ADR-001, glossary, entity model | Approved 2026-12-11 |
| S-B-47 | The Enable Banking Fetch, and how each field is mapped. | ADR-001 | Approved 2026-12-11 |
| S-B-48 | Removing credentials keeps the Bank Consents. Start Over ends them first. | UC-014, UC-010 | Approved 2026-12-11 |
| S-B-49 | The mockup states for choosing the Bank and for waiting. | `consent.html`, `index.html` | Approved 2026-12-11 |
| S-B-50 | For a Data Provider that needs a Bank Consent, the Fetch Cooldown starts only when the Fetch read something. | UC-001 | Approved 2026-12-11 |
| S-B-51 | The return address you registered is an optional field of the credentials. | UC-014, ADR-001, UC-007, `connections.html` | Approved 2026-12-11 |
| S-B-52 | The one allowed one-way digest of a secret. A consent answer that arrives while credentials are missing is kept. | ADR-001, ADR-006, UC-007 | Approved 2026-12-11 |
| S-B-53 | An unclear answer sends nothing. A completion Slussen cannot use is ended at the Data Provider. | ADR-001 | Approved 2026-12-11 |
| S-B-54 | The consent mockup follows UC-007. | `consent.html`, `connections.html`, `index.html` | Approved 2026-12-11 |
| S-B-55 | One Bank's failure stops only that Bank, and what was read is kept. | ADR-001, UC-001 | Approved 2026-12-11 |
| S-B-56 | The Unattended Access limit as built: each kind of read is counted apart, and only a Scheduled Fetch is refused. | ADR-001, UC-001, entity model | Approved 2026-12-11 |

### J. Storage, restart and Start Over

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-01 | The notices shown after stored data could not be read, and the warning about the backup's size. | UC-008, `overview.html` | Approved 2026-12-11 |
| S-B-57 | Start Over runs in a safe order: the Bank Consents are ended first, and the deletion happens at the next start. | ADR-002 | Approved 2026-12-11 |
| S-B-58 | When Start Over is allowed, and what it waits for. | ADR-007 | Approved 2026-12-11 |
| S-B-59 | What Start Over tells you and what it sets back. | UC-010 A12 | Approved 2026-12-11 |
| S-B-60 | The Start Over mockup. | `settings.html`, `index.html` | Approved 2026-12-11 |
| S-B-72 | Stored data that cannot be read while Slussen runs leads to a restart from the last good copy, never to "try again". | ADR-002 §8, ADR-005 | Approved 2026-12-11 |
| S-B-109 | The check at start covers everything the app cannot read, so it can never loop through restarts. | ADR-002 §8 | Approved 2026-12-11 |
| S-B-110 | Damage to `device.db` or `journal.db` never ends a running Upload. | ADR-002 | Approved 2026-12-11 |

### K. The mockups at the close

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-111 | The temporary "-this-build" mockup states are gone (issue #27). Three drawings the app still follows stay as permanent states: the Bank Account's list by date (your decision of 2026-10-28), "What the statuses mean", and the sheet of a Match For Typed Entry. Mockups no longer say "later version" for what is built. | `docs/mockups/` | Approved 2026-12-11 |

### L. The operator's answers of 2026-12-11 (approved 2026-12-11)

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-112 | Start Over is confirmed by typing DELETE, not by two taps (your answer 5). | UC-010 A12, `settings.html` | Approved 2026-12-11 |
| S-B-113 | The Matching Date Window is an Operator Setting; its default and floor are what the Budget App's part declares (YNAB: 10); raising it owes a full read; the plain explanation with its example (your answer 6 and its addition). | UC-010, UC-002, UC-003, UC-004, UC-011, requirements, glossary, vision, mockups | Approved 2026-12-11 |
| S-B-114 | The backup warning says what a lost phone loses since the last backup (your answer 7). | UC-008, `overview.html` | Approved 2026-12-11 |
| S-B-115 | The last-good-copy notice also says settings and decisions went back (your answer 8). | UC-008 BR-012, `overview.html` | Approved 2026-12-11 |
| S-B-116 | `slussen.db` version 8, its own change: the setting's column, and the read period each full read covered, so a later build with a larger window can never leave Slussen's copy of the Budget App short. The first start on version 8 reads every Budget once more. | ADR-002, entity model | Approved 2026-12-11 |

### M. From the live cases of E-10, the audit and the phone

| Id | What changes, and why | Files | Status |
|---|---|---|---|
| S-B-117 | YNAB accepts a new transaction into a closed Budget Account (live case 13, 2026-12-21), so Slussen's YNAB writer refuses it itself: such a transaction is not sent and shows "Its Budget Account is closed in YNAB, so the transaction was not sent." It stays available for Upload and is tried again by a later Upload Plan (reopen the Budget Account in YNAB, or change the Account Mapping). | ADR-001 §4.2.5, ADR-005 §7 | Approved 2026-12-27 ("Yes, do all of it") |
| S-B-118 | Live case 8 found that when you approve a match in YNAB, YNAB gives your typed entry Slussen's Import Identifier and keeps the imported copy hidden (it still comes back in Slussen's reads by cursor, never as removed). So Slussen counts the transaction as already in YNAB because the typed entry holds its Import Identifier, and never sends it twice. The test now checks exactly that and prints what YNAB reports. Nothing Slussen does changes. | ADR-001 §4.2.5, ADR-005 §7 | Approved 2026-12-27 ("Yes, do all of it") |
| S-B-119 | Live case 28: when Slussen marks a transfer's other side cleared in YNAB and you had reconciled it, YNAB takes it back to cleared (you lose the reconciled mark on that one transaction; no money moves). Slussen already never clears one its last read shows cleared or reconciled, and a change before writing stops the Upload; only a reconciliation in the last seconds before the send can be lost. Proposal: read it right before marking it and skip it when it is already cleared or reconciled (one extra read per clearing). Approve, or accept the few seconds' risk? | UC-006, ADR-001 §4.2.5, ADR-007 §6 | Approved 2026-12-26 ("Make both"); built: one already cleared or reconciled gets no write; a reconciliation in the second between that read and the write can still be lost |
| S-B-120 | G-53, decided: Slussen's YNAB reader recognises the hidden copy YNAB keeps after you approve a match and reads it as merged into your typed entry. So reason lines name your typed entry, doubt sheets don't list the hidden copy, and no choice rests on it. | ADR-001 §4.2.5 | Approved 2026-12-26 ("Make both"); built |
| S-B-121 | From checklist row D3: if Slussen is ended in the middle of an Upload, the outcome screen says "Outcome Unknown" at the next opening, but the lists still show those transactions as New until YNAB is read again. Nothing is sent twice. Proposal: the opening recalculates the statuses at once, so the lists say Outcome Unknown too. Approve? | ADR-007 §8 | Approved 2026-12-26 ("Yes, build S-B-121"); built |
| S-B-122 | Audit A1, finding 1: YNAB leaves an imported transaction out of a full read while it is matched to one you typed. Slussen took it as deleted and offered Re-upload. Now the typed one, which names it, keeps it (and the other side of its transfer) as it was. | UC-003 BR-004, ADR-001 §4.2.3 | Approved 2026-12-26 ("I approve these five") |
| S-B-123 | Finding 2: a transfer you unlink in YNAB before Slussen saw its link is now recognised, so its received side is shown for your decision instead of being hidden for good. | UC-005 BR-009 | Approved 2026-12-26 ("I approve these five") |
| S-B-124 | Finding 3: when a transfer's other side is gone in YNAB, a bank transaction that arrives for it late is treated like any other and can be uploaded. It is not proposed as a transfer back to the side already sent, which would write that side twice (added while building). | UC-005 BR-005, BR-010 | Approved 2026-12-26 ("I approve these five") |
| S-B-125 | Finding 4: a transaction Slussen certainly never sent is shown as not sent and stays available, never as Outcome Unknown. One that was in a request YNAB did not settle stays Outcome Unknown. | UC-006 A8, ADR-007 §6 | Approved 2026-12-26 ("I approve these five") |
| S-B-126 | G-54: a send with an unknown outcome is counted only in the Budget it was sent to; when you mapped its Bank Account elsewhere, that Budget shows it on its own line, with the Bank Account and its new Budget. | UC-008 BR-003 | Approved 2026-12-26 ("I approve these five") |
| S-B-127 | Live case 31: when YNAB matches a transfer Slussen sent to one you typed yourself, it gives Slussen's copy no link, which finding 2's rule alone would have read as "unlinked", offering to upload the received side a second time. Now such a transfer is recognised by your typed one (same two accounts, same amount, close in date) and its received side is not offered. In return, if you really unlinked a transfer while another typed one of the same amount stands close to it, the received side shows as arrived, though it may be missing. | UC-005 BR-009, BR-010 | Approved 2026-12-26 ("Yes, do all of it"); recognised by the stored match since S-B-128 |
| S-B-128 | G-55: Slussen now stores which of your entries YNAB matched a send to (a change of the database, version 9). A matched send is never shown as deleted, and a transfer you really unlinked is recognised even beside a similar typed one. After the update Slussen reads the whole read period of each Budget once. | UC-003 BR-004, UC-005 BR-009, BR-010 | Approved 2026-12-26 ("Yes, do all of it") |
| S-B-129 | G-50: a transaction that was never sent gets back its earlier time of sending, so an earlier Import Anyway still counts and the outcome shown later says not sent. | UC-006 A8, ADR-007 §6 | Approved 2026-12-26 ("Yes, do all of it") |
| S-B-130 | G-56: no more "its other side did not arrive" when the other side had been uploaded already. | UC-005 A5 | Approved 2026-12-26 ("Yes, do all of it") |
| S-B-131 | G-57: a transfer YNAB matched to one it already held says so, and that nothing is cleared, instead of "Next plan". | UC-006 A11 | Approved 2026-12-26 ("Yes, do all of it") |
| S-B-132 | The HSA on the SimpleFIN feed: the line that puts a dividend back into the account's own cash is shown as Cash Position Move and never uploaded; the dividend itself is. No decision of yours can upload it. Only a Bank whose name holds Fidelity, a line beginning with REINVESTMENT, the fund (FDRXX), and money out. | UC-003 A8, BR-001, BR-022; UC-004 BR-006; UC-005 BR-002, BR-016; ADR-001 §4.1 | Approved 2026-12-27 ("Yes, approve both") |
| S-B-133 | The same for the lines that put money into the HSA's core account or take it from there (G-64): only a Bank whose name holds Fidelity, and a line beginning with PURCHASE INTO CORE ACCOUNT or REDEMPTION FROM CORE ACCOUNT. The contribution or payment behind them is uploaded. | UC-003 BR-022; ADR-001 §4.1 | Approved 2026-12-27 ("Yes, approve both") |
| S-B-134 | The audit's finding 6: the details of a transaction whose send has an unknown outcome and that is sent again say so, instead of "Eligible: No". | UC-008 BR-003 | Approved 2026-12-27 ("Yes, do all of it") |
| S-B-135 | G-62: Settings follows the device's notification setting when you come back to Slussen. | UC-001 BR-014 | Approved 2026-12-27 ("Yes, do all of it") |
| S-B-136 | G-63: Start Over says nothing of Bank Consents when none was stored. | UC-010 A12, ADR-002 §3 | Approved 2026-12-27 ("Yes, do all of it") |
| S-B-137 | The card of a Bank Account on a Budget's tab as the mockup has it: chips, balances in bold on lines of their own, and a tap anywhere on it opens the Bank Account. | UC-008 BR-003, BR-005 | Approved 2026-12-27 ("Yes, approve the cards") |
| S-B-138 | Enable Banking asks for the web address you registered; a missing or wrong one is refused at the field, and Slussen's own address is no longer offered for registration. | UC-014 A1, BR-002; UC-007 BR-011; ADR-001 | You said yes to building it 2027-01-01 |
| S-B-139 | A balance your Bank gives only a date for shows that date, with no time; it counts as outdated from the end of that date. | UC-001, UC-008 BR-004, BR-005; entity model; ADR-002 | You said yes to building it 2027-01-01 |
| S-B-140 | A Fetch with nothing mapped yet says so and leads to Account Mappings. | UC-001 BR-008 | You said yes to building it 2027-01-01 |

### Rows amended by later rows

When you approve an earlier row, approve it as the later rows change it.

- S-B-02 is changed by S-B-17 (held or split is never dissolved) and S-B-64 (retiring releases no Transfer with an uploaded Transfer Leg).
- S-B-03 is changed by S-B-17 and S-B-64 (the grace period never ends a Lonely Transfer with an uploaded Transfer Leg).
- S-B-09 is changed by S-B-17 (holding back wins over Re-upload).
- S-B-12 is extended by S-B-21 and S-B-26 (an owed read), and by S-B-89 (a move clears an Import Anyway).
- S-B-14 is changed by S-B-107 (own shape, number 1 or more).
- S-B-16 is changed by S-B-82 (an identifier found present uses the Re-upload up).
- S-B-21 is changed by S-B-103 and S-B-104.
- S-B-24 is replaced in part by S-B-28 (no single long read).
- S-B-30 has its step 2 replaced by S-B-80.
- S-B-42 is extended by S-B-46 and S-B-51.
- S-B-43 is changed by S-B-51.
- S-B-44 is followed in the mockup by S-B-54.
- S-B-45's "`slussen.db` stays at version 6" is overtaken by S-B-101.
- S-B-46 is changed by S-B-53 and S-B-56.
- S-B-47 is changed by S-B-55.
- S-B-47 is also changed by S-B-139, S-B-51 by S-B-138, and S-B-55 by S-B-140.
- S-B-62 is changed by S-B-79, S-B-85 (NotSent) and S-B-86.
- S-B-63 is changed by S-B-125 (what was in no request is not sent, not Unknown).
- S-B-64 is narrowed by S-B-91, S-B-92 and S-B-93.
- S-B-66 is narrowed by S-B-90.
- S-B-67 is ranked by S-B-89 and widened by S-B-100 (during a First Upload Matching it looks in every Budget Account).
- S-B-70 is changed by S-B-83 and S-B-102.
- S-B-76 is extended by S-B-79 (case 17) and S-B-99 (cases 25 to 30).
- S-B-78 and S-B-79 are changed by S-B-85 (NotSent).
- S-B-80 is extended by S-B-96.
- S-B-84 is ranked by S-B-89.
- S-B-85 is widened by S-B-108 (when the choice for an unknown outcome is offered). G-50 asks about one of its effects. S-B-125 widens it to what the Upload stopped before sending.
- S-B-88 is filled in by S-B-89 (which replaces C3's rule based on time), S-B-91, S-B-92 and S-B-95.
- S-B-100 and S-B-101 were amended together after the review of G-47 (the `B:` key).

Many rows were also amended in their own text after their review. Those amendments are part of the row.

## 3. Questions for you (G-nn)

The plan's G table has no column of its own for a question. Each row records a guess that was built, and what another answer would cost. So every row that no later row or decision settled is listed here as a question, most consequential first. "Yes" keeps what is built.

### Money or a duplicate

| Id | Question | Built meanwhile | What each answer changes |
|---|---|---|---|
| G-44 (1) | If you ever type a transfer in YNAB before the Bank books it, is a second pair an acceptable risk? | No rule stops it. Slussen sends linked transfers at once, because you answered Q-04 "I don't pre-type anything". | Yes: nothing. No: a rule holds such a Transfer for review. Live case E-10 (6) shows what YNAB does. |
| G-44 (3) | If YNAB lets a deleted Import Identifier be used again, a transaction you deleted can come back once after a new installation, a restore or Start Over (unapproved, never beside a copy). Is that enough? | As described. Live case E-10 (2) tells whether it can happen. | Enough: nothing. Not enough: a check before such a send, or a stored list of deleted identifiers. |
| G-30 | A later Slussen build whose YNAB part declares a longer Matching Date Window lengthens the read period without owing a full read. Accept? | No read is owed in that case. The added days are not in Slussen's copy, so a transaction there could look New. | Yes: nothing. No: store the window the last read used (a schema column) and owe a read when it grows. |
| G-23 | A decided Transfer that is dissolved because its own sides changed can come back as a Transfer Slussen proposes, eligible without a new decision. Only the Decision Journal says so. Accept? | As described. A held or split Transfer is never dissolved (S-B-17). | Yes: nothing. No: a notice on screen (a new requirement), or a stored mark so it comes back as a Guessed Transfer (a schema version). |
| G-35 | Does your HSA export ever hold a pending line? | Every line is taken as booked. An export whose oldest line is a reinvestment is rejected and must be exported again from an earlier date. | No: nothing. Yes: a rule for how a pending line is marked. It widens what is accepted and changes no reference. Until then a pending line would be uploaded before the Bank booked it. |
| G-42 | Once real Enable Banking data is seen: are amounts signed, and does a Bank rewrite texts or dates between Fetches? | An amount with a minus sign is unreadable. A rewritten text or moved date gives a second Bank Transaction, Needs Review, with the hint of S-B-73. A refused fetch period fails that read. Every such Bank Transaction is Needs Review (Q-05). | Answered by real data: a rule for signed amounts, a "longest period" strategy, a text for a Bank that asks you to act. |
| G-46 | (a) A Rejected Re-upload is tried again under its own number. (b) A Rejected send may go to another Budget before a read confirms the refusal. Both are safe only if a refused list stores nothing. | As described. Live case E-10 (4) checks it. | If E-10 (4) passes: nothing. If it fails: read the Budget before a Rejected send is sent elsewhere. |
| G-51 | Should the choice for an unknown outcome (UC-004 A13) reach a Retired Bank Account? | It says "cannot be retried", but the review sheet says "not compared" until you restore the Bank Account. Nothing is sent. | Yes: A13 is offered on a Retired Account. No: restore it first, as now. |
| G-50 | Should NotSent also put back the send's `sent_at` and `first_sent_at`? | They keep this plan's times. An Import Anyway made before the plan no longer allows the resend, so you decide again. The outcome shown later is the restored one, not NotSent. Nothing is sent twice. | Yes: those times are put back too, and the texts become exact. No: as built. **Decided 2026-12-26: yes (S-B-129).** |
| G-48 | A Transfer Counterpart written while Upload as Cleared was off is marked Cleared once you turn the setting on. Is that right? | Built as UC-005 BR-010 reads. | Yes: as built. No: such a counterpart is left as it is (UC-005 BR-016's reading). |
| G-44 (2) | If the other side YNAB creates for a transfer arrives approved, what should Slussen do? | Nothing. Live case E-10 (5) prints it. | A clearing rule or a review rule. |
| G-44 (4) | An amount finer than the Budget's currency allows is sent as it is. Accept? | As described. | No: a rule that rounds or refuses it. |
| G-44 (5) | YNAB refuses dates from some age on, and such a refusal is Rejected. Accept? | As described. | No: a limit declared by the YNAB part. |
| G-26 | Where two rules of UC-005 could be read to disagree, the Transfer Leg's own status wins. Import Anyway gives New even when a Typed Entry matches. Accept? | Both readings keep the whole Transfer out of every Upload Plan. | No: a line of text in UC-005, one line of code and a test. |
| G-25 | A Transfer Decision is locked by Sent Records only. A Transfer Leg merely found in YNAB by its Import Identifier does not lock it. Accept? | As described. While a Transfer Leg waits for a Review Decision, only Split is taken. | No: one rule each. |
| G-24 | Confirming or holding a Lonely Transfer can take its other side from a pair Slussen had only proposed. That pair is then dissolved. Accept? | As UC-005 BR-005 reads. The sheet says that a Lonely Transfer can become a pair. | No: one condition in the join. |

### What you see, your data, or a delay

| Id | Question | Built meanwhile | What each answer changes |
|---|---|---|---|
| G-44 (6) | Move the YNAB reads and writes from the `/budgets` paths to the documented `/plans` paths? | `/budgets`, as the reads use today. Live case E-10 (16) compares the two. | Yes: the paths and answer keys of the YNAB part change. |
| G-45 | A Bank Account mapped to a Budget Account YNAB no longer lists is blocked, but only the process that read the list knows it. Keep the block across restarts? | Between reads the writer answers NotSent for such items, so nothing is sent, and you are told at every Upload. | Yes: a column on `budget_account` (a schema version). |
| G-49 | Slussen refuses a YNAB part whose limits fall outside ranges Slussen chose itself: payee and memo at least one character, Upload Window from 0 to 366 days. ADR-001 names no source for these. Are the ranges right? | Those ranges. | Another range is one change in `BudgetAppCompositionCheck`. |
| G-39 | Enable Banking: (1) your own Fetches at a Bank that needs the device's address count against that Bank's daily limit, and the Fetch Schedule does not leave such a Bank out; (2) one Unattended Access is one read of a Bank Account, not one per page; (4) a credit card read through Enable Banking gets no Account Balance. Accept? (3) is a check on the device: see section 4. | As described. | (1) leaving such Banks out of the Fetch Schedule is one rule. (2) counting pages is one rule. (4) a balance for cards needs a sign that is documented. |
| G-22 | Above its size limit, the backup warning says no action "is needed", though a lost phone then loses every mapping, setting and decision since the last backup. Keep this wording, or ask for a retention rule? | The wording as described. | A retention rule is a new requirement with a schema version. |
| G-21 | After a start from the last good copy, the notice names the Budgets, Bank Accounts and Account Mappings to check. Settings and decisions made after that copy are back at their earlier state too. Should the notice say so? | The Bank Consent part of the notice is now built (`Texts.kt`). Whether the settings and decisions part is in UC-008 BR-012 was not confirmed, so this stays a question. | Yes: text in BR-012 and in the app. |
| G-20, G-01 | A notice about stored data set aside, and a failed read of a Budget, live only in the process that found them. After a Scheduled Fetch in the background you may never see them. Accept? | UC-001 BR-013 states this limit (S-B-38). | No: a stored flag (a schema column) or a notification. |
| G-34 | A Bank Account's name as the Data Provider gives it appears in clear in a coded Journal Export, and some providers put digits of the number in that name. Accept? | As UC-011 allows a name. | No: code Bank Account names in a coded export. |
| G-43 | Start Over is confirmed with two taps, the same as clearing the Decision Journal. Is that guard enough for an action that deletes the credentials and the Sent Records? | Two taps, as the specification asks. | No: press and hold, or a typed word. |
| G-27 | A mapping change runs while its screen is open. Leaving the screen too early leaves Uploads blocked until the next start or change. Accept? | As described (ADR-007 §3a allows it). | No: run the conclusion outside the screen. |
| G-28 | A rejected proposed match stores only a Decision Journal entry. Identifying, moving and removing are allowed on a Retired Account. Accept? | As described. | Text and one condition each. |
| G-33 | Entries about the Decision Journal's own settings are written without trimming. Entries still waiting in the recorder's queue are lost, uncounted, when the process ends. Accept? | As described. | BR-003's wording; a bound or a count for the queue. |
| G-38 | A Scheduled Fetch that the device held back can start in the first seconds after you open Slussen. Accept? | No guard. The screen says the Fetch Schedule started it. | No: a guard with an Operator Setting of its own. |
| G-40 | Enable Banking edge cases: an answer of any size is read; a device clock far off looks like refused credentials; two registration codes have no text of their own; changing only the return address means entering the key again; a Bank can offer more Bank Accounts than the stored session can hold. Accept? | As described. | Texts for the two codes, a way to change one credential field, a longer session column (a schema version). |
| G-41 | If the process ended while you were at the Bank, an answer that was used up while no Bank Consent was stored is not mentioned at the next start. Accept? | A Consent Request that timed out is mentioned once. | No: store the outcome of a used-up answer (`device.db` schema version). |
| G-53 | YNAB keeps the hidden copy of a matched import (live case 8). Slussen's stored copy can then hold it beside your typed entry. Nothing is sent twice, but a reason line may name the hidden copy's payee and date, a doubt sheet of another payment of the same amount may list both, and an Already Present choice made on the hidden copy can later need choosing again. Accept? | As described. | No: the YNAB reader leaves out such a hidden copy, which it can tell apart because the two name each other in YNAB's answer (one line of ADR-001 and the reader, with tests). **Decided 2026-12-26: the reader change (S-B-120), built.** |
| G-54 | When a transaction's send has an unknown outcome and you later map its Bank Account into another Budget, Slussen counts it in the old Budget (where alone it can be sent again), in that Budget's total but on no Bank Account line there, and not on the Bank Account's line in its new Budget. So the old Budget's total can be higher than the sum of its lines. Accept? | As built. | Or also show it on the Bank Account's line in the new Budget, marked as counted in the old one. **Decided 2026-12-26: a line of its own in the old Budget (S-B-126).** |
| G-55 | Should Slussen store which entry YNAB matched a send to? It needs a change of the database. | Not stored. If the read right after an Upload fails and the next one is a full read, a matched send can show as deleted, with Re-upload offered, and its received side with Import Anyway; either would double it. Nothing is sent unless you choose it. | Store it (a Migration). Until then: look in YNAB before choosing Re-upload or Import Anyway. **Decided 2026-12-26: yes (S-B-128).** |
| G-56 | What should a late other side say once its waiting time is over, when the other side had been uploaded already? | It says the other side did not arrive, though it did. Status and choices are right. | Say nothing of the other side. **Decided 2026-12-26: yes (S-B-130).** |
| G-57 | What should the outcome say of clearing a transfer YNAB matched to one you typed? | "Not Cleared · Next plan", but no later plan does it. Nothing wrong is written. | Say that YNAB matched it and nothing is cleared. **Decided 2026-12-26: yes (S-B-131).** |
| G-58 | YNAB says "already present" of a send without naming the transaction, and Slussen's copy never held it. If YNAB matched it to your typed entry and the next read is a full one, Slussen can't tell that your entry stands for it. Accept? | It can show as deleted, with Re-upload offered. YNAB refuses the same send again while it keeps the first, and nothing is sent unless you choose it. | Ask YNAB for the transaction's id after such an answer. **Accepted 2026-12-26 as it is.** |
| G-59 | A refused send, tried again after you mapped its Bank Account elsewhere and then not sent, stays recorded at the new Budget Account. Should it go back to the old one? | Changing that mapping again can count it as refused there, though nothing went there. A wrong count only. | Put the old Budget Account back too. **Accepted 2026-12-26 as it is.** |
| G-60 | You delete both a sent transaction and the typed entry it was matched to, and Slussen loses its place in YNAB's list of changes. May the deletion stay unseen when the typed entry is older than the read period? | The send stays "already in YNAB", without Re-upload. It never doubles anything. | Ask YNAB for such an entry before relying on it. **Accepted 2026-12-26 as it is.** |
| G-61 | Matches made before database version 9 can't all be learned by the one read after the update. Accept? | Only throwaway data can meet this, since no real Upload was made before version 9, if you install this build before your first one. | A rule for older sends. **Accepted 2026-12-26 as it is, provided version 9 is installed before your first real Upload.** |

### Wording and layout only

| Id | Question | Built meanwhile | If you want it otherwise |
|---|---|---|---|
| G-02 | The YNAB line's result clears only at the next tap. | As described. | A small change in two ViewModels. |
| G-03 | An outdated balance of a Bank Account that comes from a file says "Fetch again". It was waiting for Wave 5; whether it was revisited is not recorded. | As described. | A text and a condition. |
| G-04 | The read shows "Reading YNAB", without the mockup's "Budgets: n of m". | As described. | A progress report through the coordinator. |
| G-05 | A Fetch of one Budget has its rule but no button in the mockups. | No button. | A mockup state first, then the button. |
| G-06 | Times show as in the mockups (time today, date and time this year, full date before that). | As described. | Text only. |
| G-07 | A line that left the Upload Window since the latest Comparison still shows as Eligible until the next one. | Only "statuses as of" says so. An Upload Plan always compares first (S-B-61). | Status given again more often. |
| G-08 | "Its other side did not arrive in time" is given for New only. | As described. | Text and one condition. |
| G-09 | "Fetched, and nothing in it" names no dates. | As described. | A field on `FETCH` (a schema version). |
| G-11 | A Guessed Transfer shows today's reason, without "as the latest Comparison left it". | As described. | One comparison of the two reasons. |
| G-13 | Turning the phone reopens or closes the selected Transfer or sheet. | As described. | Saved screen state. |
| G-15 | A later Fetch that leaves Bank Accounts out for a missing Bank Consent may show no Fetch saying the consent is needed. It was to be handled in Wave 6; nothing records that it was. | Not confirmed. | A rule in `FetchHistoryRules`. |
| G-16 | Bank Accounts under a Fetch served from the Fetch Cooldown are chosen from today's data. | As described. | Store them with the Fetch (a schema version). |
| G-17 | "A later Fetch" names the newest later one, and two mockup footers are not built. | As described. | Text and one lookup. |
| G-18 | An old Fetch's Request Limit note describes today's Request Limit. | As described. | Store it with the Fetch. |
| G-29 | Four states of `review-decision.html` were waiting for Sent Records (`#counterpart-changed`, `#outcome-unknown`, `#outcome-unknown-auto`, `#reupload-unavailable`). C6 built A13 and the hint, but whether all four states are now built is not recorded. A sheet cannot be left while its change is on its way. | Not confirmed for all four. | Layout and navigation only. |
| G-31 | While a read is owed, the banner names both possible causes. `settings.html#upload-running` was waiting for Wave 4; not confirmed built. | As described. | Naming the one cause needs a stored field. |
| G-32 | Small points of the description lists (two entries may match the same texts; removing asks no confirmation). | As described. | A stricter duplicate check; text. |
| G-37 | The choice of Bank Account for a file has no mockup state. A file is read whole into memory. | "For which Bank Account is the file?" | A mockup state; streaming the conversion. The device checks are in §7. |

### Already settled

- **G-10, G-12, G-14:** ended by phase B6, which built the decision screens. G-12 also by S-B-15.
- **G-19:** settled by W4-05 and S-B-72, built in C7.
- **G-36:** settled by W4-10 and S-B-67, built in Wave 4.
- **G-47:** your yes of 2026-12-10, built as S-B-98, S-B-100 and S-B-101 (its row is now in §6).

## 4. Owed after the merge

**W rows still open: none.** Rows W4-01 to W4-13 were all built in C3, C5a, C5b or C7 (run log, C7 with B7). What only a device can prove of them is in §7 rows C3, C5 and C7b.

**Owed to the device, as the reviews named them. All of it is already in plan §7:**
- C5b: the retry paths of `UC006UploadWritingPersistenceIT` → §7 row C3.
- C6: the screen tests, a rotation on the outcome, and a double tap on Confirm → §7 rows C10, D1 and D2.
- E1: the version code above the installed one, and `DeviceDatabaseMigrationIT` → §7 "Before any build goes onto the phone" and rows C6, C8.
- W2-1: the Migration tests written but never run → §7 row C6.
- D4: Android's document dialog → §7 Wave 5, item 2.
- E4: the return from the Bank (G-39 (3) is answered: Enable Banking does not accept `slussen.app://consent`, S-B-138) → §7 "Wave 6, the Bank Consent".
- A-11: Start Over by hand → §7 "Start Over".
- C2, W4-R1, the audit of Wave 4, S-B-99: the live cases → §7 part F (cases 1 to 30).

**Owed to you:**
- **The new audit by the strongest model** of C3 (round 4 was not reviewed on its own), C5a and C5b → §7 row A1.
- **After real data:** whether to trust a Bank's own references (Q-05, issue #7), and G-35 and G-42 from section 3.
- **The HSA file's first overlapping export** (§7 Wave 5, item 1). A line the Bank moves outside the later export's dates still comes in New (W4-R2, S-B-96 kept narrow). Watch for one.
- **G-52 (C4's assumption, now in §6):** Read Period Lengthened opens a First Upload Matching only if one was confirmed before. Confirm it, or ask for another rule.
- **The smaller choices taken without asking** (§6, after Q-15): the Journal Export as one JSON file; the backup-size wording (see G-22); Start Over deletes everything; the screens built in their final form; issue #6's evidence is your checklist; no outside lookup of the device's address; and the surveys' 48 or so safe guesses. Confirm them, or name the ones to change.
- **The version.** Wave 7 raises `VERSION` from 0.1.15 to 0.2.0. AGENTS.md §5 leaves a minor step to you alone. Say yes, or ask for 0.1.16.

**Owed by the plan's closing** (AGENTS.md §1, §6): every item still open in this list becomes a GitHub issue with its label, and the plan moves to `docs/archive/`. One small debt to add: `ComparisonStore.comparisonDataOf` has no instrumented test of its own (phase A-2).

- **Requirement statuses.** Left as they are: a requirement's status follows the `**Status:**` of the use cases that link it, and the strict check fails the build on any other value. The code's markers and tests show UC-001, UC-004, UC-008 and UC-013 complete. Gaps in the others, to close before their use cases are raised to Implemented: UC-002 (BR-004, BR-005 have no marker; BR-004 no test); UC-003 (BR-015 no marker); UC-005 (A6 no test; BR-009 no test under UC-005); UC-006 (A12 no test; BR-014 no marker); UC-007 (BR-001, BR-005 no marker); UC-009 (BR-002, BR-006, BR-010 no marker; BR-002 no test; BR-006 tested on the device only); UC-010 (BR-005 no marker); UC-011 (BR-004, BR-006 no test under UC-011); UC-012 (mostly process rules without a marker; A6 no test); UC-014 (BR-001, BR-004, BR-006 no marker). Every one also waits on a check of §7.

## 5. Roadmap (RM-nn)

- **RM-01:** No Data Provider can reach Skatteverket's skattekonto (the tax balance), since Skatteverket is not a Bank. Keep it as a Manually Kept Account for now. Later, look first for a file export (then a File Format), and only then at Skatteverket's own API, if a private person may use it.
