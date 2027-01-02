# Plan: UI/UX Tightening Initiative

**Initiative (`AGENTS.md` §6):** Tighten the Overview, Budget, Bank Account, Review Decision, Transfer Decision, and Upload screens to match the mockups and reduce chrome bloat, unify the balance list per Budget (`FR-109`) with copy-all-balances (`FR-110`, `UC-015`), move both Review Decisions and Transfer Decisions into single-tap auto-closing in-place overlay sheets, and restrict Upload Plans to Budget scope only.  
**Target repo / branch:** `flylasse/slussen`, branch `ui-ux-improvements` (from `main` at `b73749c`, `VERSION` `0.2.0`).  
**Issue taken on:** [#39](https://github.com/flylasse/slussen/issues/39) (`FR-109`, `FR-110`, `UC-015`).  
**Requirements added/changed:** `FR-033`, `FR-049`, `FR-050`, `FR-061`, `FR-063`, `FR-109`, `FR-110`, new `NFR-024`, new `NFR-025`.  
**Use cases changed:** `UC-004`, `UC-005`, `UC-006`, `UC-008`, `UC-015` (promoted from Draft to Reviewed for Operator approval).  
**Schema / ADR notes:** `docs/entity_model.md` keeps `UPLOAD_PLAN.bank_account_id` as a nullable legacy column (`slussen.db` stays at version 9 with no database migration); `docs/adr/ADR-007-operation-coordinator-and-upload-protocol.md` §4 records that Upload Plans are Budget-scoped only.  
**Mockups aligned:** `docs/mockups/overview.html`, `docs/mockups/budget.html`, `docs/mockups/bank-account.html`, `docs/mockups/review-decision.html`, `docs/mockups/upload-plan.html`, `docs/mockups/index.html`.  
**Status:** Phase 1 approved by the Operator (2027-01-01, by asking for its implementation on this branch); code phases under way.

## 1. Diagnosis of v0.2.0 UI/UX Findings

Audited from the live v0.2.0 build running on the USB-connected phone alongside `docs/mockups/` and the Compose UI sources (`app/src/main/kotlin/slussen/app/ui/`). Structural observations only (no real Bank Account, Budget, payee, or balance data):

1. **Compose component inflation on Overview and Budget tabs:**
   - `BudgetAppLine` renders `Read YNAB again` as a full-height filled Material 3 pill button on its own row below the timestamp instead of the inline action shown in the HTML mockups.
   - `FetchResultLine` stays expanded across multiple wrapped lines (including verbose Fetch Cooldown and offered/added counts) above the Budget cards, pushing the third Budget card partly off-screen.
   - On the Budget tab, the top header card, `Read YNAB again` pill, `Review Upload Plan · Eligible 0` pill, unasked-for `Outcome of the last Upload ›` card, static `Transfers ›` card (shown even when `0` Guessed Transfers wait), and 5-line `Sources` card consume the entire first viewport before the first Bank Account even starts.
2. **Repetitive per-Bank-Account cards:**
   - Every healthy Bank Account card repeats `Source Health` and `Freshness` verbatim even when identical to its Source card above it.
   - `Balances()` stacks `Bank balance`, `Budget Account balance`, and `Difference` vertically with two lines of timestamps each, making one Bank Account occupy roughly one third of the screen height instead of allowing ~8–10 Bank Accounts to fit together.
   - `BankAccountScreen` leads with a tall summary card (~65% of the viewport) plus a redundant per-Bank-Account `Review Upload Plan for this Bank Account` pill button.
3. **Low transaction density on Bank Account screen:**
   - Routine settled (`Already In Budget App`) and ready (`New`) rows carry verbose two-line boilerplate explanation text (e.g., repeating that the Budget App holds it under Slussen's own Import Identifier).
   - Right after a January 1 year rollover, `Formats.day` switches prior-month dates (e.g., late December) to full `yyyy-MM-dd` format, squeezing the payee column onto two lines so only ~5 transactions fit per screen.
4. **Screen-jumping and multi-tap decisions:**
   - `BankAccountScreen` and `TransfersScreen` render detail and decision views via early-return full-screen replacements instead of overlay bottom sheets, dropping visual context of the list.
   - `BankAccountViewModel.decide()` leaves the sheet open after storing, forcing an extra `Close` tap on every decision.
   - `Already Present` with exactly one resembling Import opens a second confirmation step instead of committing immediately.
   - `TransfersScreen`'s `Chooser` requires radio-select + separate `Use` + `Close`.
   - Guessed Transfer rows on `BankAccountScreen` bounce the Operator over to `TransfersScreen` and back instead of opening a Transfer Decision overlay in place.
5. **Testing gap:**
   - Existing Compose `*ScreenIT.kt` tests verify semantic text presence using `performScrollToNode`, never asserting single-tap overlay auto-dismissal, absence of zero-state top cards, omission of boilerplate row sub-lines, or compact viewport density.

## 2. Operator Decisions (`D-01`..`D-04`, 2027-01-01)

| ID | Decision |
|---|---|
| `D-01` | **Unified dense Bank Account & balance list on Budget tab:** Unify `FR-061` and `FR-109` (`UC-008` step 7, `BR-003`, `BR-005`, `BR-013`) into one concise, dense Bank Account list per Budget under a shared check/read timestamp header. Each row is 1–2 compact lines showing the Bank Account (and Budget Account where different), non-zero pending/blocked chips only (omitting `"Eligible 0"` and repeated healthy `Source Health`/`Freshness` prose), bold Account Balance, and balance difference (highlighted when non-zero, subtle match marker when `0`, hidden when outdated or currency-mismatched), plus a per-row time only when it differs from the shared header — targeting ~8–10 Bank Accounts per screen, opening the Bank Account on tap. |
| `D-02` | **In-place overlay decision sheets, 1-tap commit & unified decision queue:** Both Review Decisions (`UC-004`) and Transfer Decisions (`UC-005`) open in place in an overlay bottom sheet over the active list (inside a Bank Account, inside the Budget's unified `"Waiting for your decision"` list, or inside an Upload Plan), preserving list scroll position. Selecting any complete choice (`Import Anyway`, `Defer`, `Re-upload`, `Confirm`, `Split`, `Hold back`, `Already Present` when one Budget App Transaction resembles it, or tapping a target Budget App Transaction / Budget Account in a picker with the Funded By / Transfer Partner remember toggle pre-set) stores immediately with `0` extra save or close taps and auto-closes the overlay so the updated status is visible in place. Hide the Transfers / decision banner on the Budget tab when `0` items wait for a decision. |
| `D-03` | **Budget-level Upload only, separating review from Upload:** Reviewing and deciding happen on stored data in Budget and Bank Account views; Upload / Upload Plan (`FR-033`, `UC-006`) is strictly Budget-level (remove per-Bank-Account Upload Plans from `FR-033`, `UC-006`, and `BankAccountScreen`). Show primary `"Upload (N)…"` on the Budget tab only when Eligible Transactions > 0 (or a Transfer Counterpart awaits clearing); show quiet `"Nothing to upload"` text when `0` are eligible. |
| `D-04` | **Last Upload outcome placement (`UC-006 BR-019`):** Show a top banner for an Upload outcome only while unseen or when that latest Upload has rejected or Outcome Unknown items; once an all-confirmed outcome has been seen, show no top card on the Budget tab — tuck at most a subtle 1-line link at the bottom of the Budget tab. |

## 3. Phases & Gates

| Phase | Scope | Gate | Status |
|---|---|---|---|
| **Phase 1** | Specification & mockup alignment (`docs/` only, no code changes). Stops for Operator review & approval (promoting `UC-015` to `Approved`). | `lint_specs.py --strict`, `check_project_rules.py`, `check_mockup_links.py` exit `0` | Done, a05d523 |
| **Phase 2** | `:core` — `UC-015` Copy All Balances text formatter, unified balance list read-model (`FR-109` + `FR-061`), and Budget-only Upload scope (`FR-033` / `UC-006`). | Gradle `:core:test` + architecture checks green | Done |
| **Phase 3** | `:app` — Tightened Overview & Budget workspace (`NFR-025`), `Copy balances` action (`FR-110`), dense ~8–10-row Bank Account list (`FR-109` + `FR-061`), unified `"Waiting for your decision"` entry, conditional `"Upload (N)…"`, and `D-04` outcome link placement. | Gradle unit + screen IT compilation green | Done |
| **Phase 4** | `:app` — Dense Bank Account screen (compact header + info overlay, quiet routine rows, recent cross-year compact date formatting) & 1-tap in-place overlay sheets for `UC-004` and `UC-005` (`NFR-024`). | Gradle unit + screen IT compilation green | Done |
| **Phase 5** | Usability NFR screen ITs (`NFR-024`, `NFR-025`), full build & lint gate, and connected phone visual verification on `ui-ux-improvements`. | Full gate + device tests + Operator sign-off | Built; full gate and every `:app` screen IT passed on the connected phone (Galaxy, 2027-01-01), screens seen there with invented data; waits for the Operator's sign-off |

## 4. Methodology Evaluation Log (`AGENTS.md` §1)

- **Observation (2027-01-01):** During the v0.2.0 build-out, AIUP's business-level use case steps (`UC-001`..`UC-014`) and `spec_lint.py` kept functional correctness high (no crashes, accurate state machines), yet allowed large visual drift from the HTML mockups: bloated Material 3 default buttons, repeated healthy metadata, unnecessary intermediate taps (`Close`, `Use`, confirm-single-match), and full-screen replacements instead of overlays.
- **Adjustment within AIUP:** Rather than adding UI implementation details to use case steps (which `use-case-spec` forbids), we capture testable interaction and density invariants as two measurable Usability NFRs (`NFR-024` for single-action in-place overlays, `NFR-025` for zero redundant chrome and dense routine rows) linked from the affected use cases and verified by Compose screen ITs in Phase 5.
- **Deviation check:** Numeric layout goals (such as targeting ~8–10 Bank Accounts visible per Budget tab screen) live in this plan rather than inside `docs/requirements.md` or `UC-*.md`, respecting the project's unsourced-number rule (`AGENTS.md` §2).
- **Schema compatibility:** `docs/entity_model.md` keeps the optional `UPLOAD_PLAN.bank_account_id` attribute row (documented as legacy and always empty for Budget-scoped plans) so `EntityModelSchemaTest` remains aligned with `slussen.db` version 9 without introducing a migration solely for UI/UX tightening.
- **Deviation (Phases 3 and 4 in one commit):** the Budget tab's "Waiting for your decision" entry (Phase 3) opens decisions in the overlay of Phase 4, so neither phase builds into a usable app without the other.
- **Limit of `UC-006` BR-019, "not yet seen":** whether an Upload outcome was seen is known only to the running process, since ADR-002 allows no other file and `slussen.db` stays at version 9. After Slussen's process has ended, an all-confirmed outcome nobody looked at has only its quiet link; one with rejected or Outcome Unknown items keeps its banner, which is read from what is stored.
- **Limit of `UC-008` BR-013, the check time:** `ACCOUNT_BALANCE` does not name the Fetch that brought it. The time shown is the start of the latest Fetch whose Fetch Result for the Bank Account is Fetched, leaving out one whose balance was in another currency while that is known. A Data Provider that answers for a Bank Account but leaves out its balance therefore still moves the time.
- **Mockups ahead of the app, before this plan as now:** the `Fetch` action on a Source's line of the Budget tab, pull to refresh and the badges of the bottom tabs are drawn in the mockups and not built. `review-decision.html#one-resembling` still draws the confirmation step that `UC-004` A3 no longer has.
