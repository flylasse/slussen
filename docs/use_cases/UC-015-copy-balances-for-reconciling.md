# Use Case: Copy Balances for Reconciling

## Overview

**Use Case ID:** UC-015  
**Use Case Name:** Copy Balances for Reconciling  
**Primary Actor:** Operator  
**Goal:** Have the Account Balances of all Budgets as plain text, ready to paste where the Operator reconciles, by hand or with an AI assistant  
**Trigger:** Operator chooses on the Overview to copy all balances  
**Status:** Approved  

**Requirements:** [FR-003, FR-032, FR-060, FR-110, NFR-018, C-001](../requirements.md)

## Preconditions

- At least one Bank Account is mapped into a Budget.

## Main Success Scenario

1. Slussen puts together, from what it last stored, one text with every Budget that has a mapped Bank Account and, under each, one line for every Bank Account mapped into it (BR-001, BR-002).
2. Slussen places the text on the device's clipboard.
3. Slussen confirms that the balances are copied, with the number of Bank Accounts in the text and how many of them have an Account Balance that is not known or outdated.

## Alternative Flows

### A1: Balance Not Known

**Trigger:** No Account Balance is stored for a Bank Account (step 1)  
**Flow:**

1. Slussen writes on its line "no balance from the bank" in place of the amount, the balance date and the number not uploaded.
2. Use case continues at step 1 for the next Bank Account.

### A2: Account Balance Outdated

**Trigger:** The Account Balance of a Bank Account is older than the outdated-balance limit (step 1; UC-008 BR-004)  
**Flow:**

1. Slussen keeps the amount and its balance date on the line and adds "outdated".
2. Use case continues at step 1 for the next Bank Account.

### A3: Currency Mismatch

**Trigger:** The Bank Account's currency differs from its Budget's currency (step 1)  
**Flow:**

1. Slussen writes the Bank Account's own currency after the amount and adds "currency mismatch"; no amount is converted.
2. Use case continues at step 1 for the next Bank Account.

### A4: Text Cannot Be Copied

**Trigger:** The device does not take the text (step 2)  
**Flow:**

1. Slussen shows that nothing was copied and that the Operator can try again.
2. Use case ends.

## Postconditions

### Success Postconditions

- The device's clipboard holds the text, with one line for every Bank Account mapped into a Budget.

### Failure Postconditions

- No text with only some of the Bank Accounts is presented as complete.
- What Slussen stores is unchanged.
- No Data Provider and no Bank is contacted, and nothing is read from or written to the Budget App.

## Business Rules

### BR-001: Contents of the Text

The first line says that these are Slussen's balances and when they were copied. Each Budget follows with its name, its currency and the time its Bank Accounts were last checked, as the list of UC-008 BR-013 shows it; a Bank Account checked at another time has its own time on its line. The line of each Bank Account holds:

- the name of its Budget Account in the Budget App, never a Bank Account number;
- its Account Balance, a debt as a negative amount, as in the Budget App, with a point before the decimals and no thousands separator;
- the date of the Account Balance as the Data Provider gives it ("as of", UC-008 BR-005);
- the number of its Bank Transactions not yet uploaded (UC-008 BR-003), also when it is 0, since they often explain a difference.

A Bank Account whose Account Balance is not known or outdated is never left out, and a balance that is not known is never written as 0. An example with invented names and amounts:

```
Slussen balances, copied 2027-01-15 08:20

Household (USD), checked 2027-01-15 08:03
Checking: 4210.55, as of 2027-01-15, 0 not uploaded
Credit Card: -318.20, as of 2027-01-14, 2 not uploaded

Summer House (EUR), checked 2027-01-15 08:05
Everyday: 1930.00, as of 2027-01-15, 0 not uploaded
Savings: no balance from the bank
```

### BR-002: Stored Data Only

Copying uses only what Slussen last stored. It never contacts a Data Provider, a Bank or the Budget App.

### BR-003: No Reconciling

Slussen changes nothing in the Budget App here: it reconciles nothing, marks nothing and adds no adjustment. Reconciling stays with the Operator, or with the assistant the Operator gives the text to.

### BR-004: Copied Only by the Operator

Slussen copies the balances only when the Operator chooses it, and sends the text nowhere itself. Where the text goes from the clipboard is the Operator's choice.
