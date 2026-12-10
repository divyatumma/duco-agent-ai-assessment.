# DuCO Agent Backend

## COB determination

Retrieve the coordination-of-benefits decision for a patient:

```http
GET /api/cob/{patientId}
```

The response uses the existing `CobResultResponse` shape: `patientId`,
`primaryPlan`, `secondaryPlan`, `reason`, `warnings`, and `reviewRequired`.
When policy data cannot determine payer order, the endpoint returns `200 OK`
with `reviewRequired: true` and the reason/warnings; it does not invent an
ordering. A blank patient ID returns `400 Bad Request`.

## Authorization letter drafts

After analyzing a claim, use the claim ID returned by the analysis endpoint:

```http
POST /api/claims/{claimId}/letters
```

For example:

```http
POST http://localhost:8080/api/claims/CLM001/letters
```

There is no request body. A successful response contains the claim ID, overall
draft status, submission readiness, missing required fields, and each generated
document's filename and text. For example, with verified primary and secondary
payer data, filenames follow this pattern:

```text
CLM001_Insurer2_PreAuth.txt
CLM001_Insurer1_PreAuth.txt
```

The response shape is:

```json
{
  "claimId": "CLM001",
  "draftStatus": "DRAFT_NEEDS_INFORMATION",
  "readyForSubmission": false,
  "missingRequiredFields": ["primaryInsurerAdjudication"],
  "documents": [
    {
      "filename": "CLM001_Insurer2_PreAuth.txt",
      "insurer": "Insurer2",
      "payerRole": "Primary",
      "status": "DRAFT_NEEDS_INFORMATION",
      "missingRequiredFields": [],
      "content": "PRE-AUTHORIZATION REQUEST - DRAFT..."
    },
    {
      "filename": "CLM001_Insurer1_PreAuth.txt",
      "insurer": "Insurer1",
      "payerRole": "Secondary",
      "status": "DRAFT_NEEDS_INFORMATION",
      "missingRequiredFields": ["primaryInsurerAdjudication"],
      "content": "COORDINATION OF BENEFITS AND PRE-AUTHORIZATION REVIEW - DRAFT..."
    }
  ]
}
```

The response marks letters as drafts, distinguishes billed, requested, eligible,
and estimated amounts, and never represents an estimate as a confirmed insurer
payment. A secondary draft explicitly leaves payment subject to the insurer's
coordination review.

If the payer order is unresolved, the endpoint returns `409 Conflict` and creates
no insurer-specific files:

```json
{
  "error": "A verified primary and secondary payer order is required before insurer-specific drafts can be created.",
  "missingRequiredFields": [
    "primaryInsurer",
    "secondaryInsurer",
    "payerOrder"
  ]
}
```

Drafts are written outside the packaged application to
`./runtime-data/letters/`. Override the location with the
`DUCO_LETTERS_DIRECTORY` environment variable. Existing document files are not
overwritten; a duplicate filename returns `409 Conflict`.

## Assessment fixture and mock assumptions

The assessment supplies the Plan A/Plan B member relationships and the surgery
and PT billed-charge scenario. The stable `APP-GENERATED-*` policy and patient
IDs are application fixture identifiers, not IDs supplied by the assessment.
Member IDs and policy numbers remain blank.

The fixture intentionally contains **MOCK ASSESSMENT ASSUMPTIONS** so that the
COB and calculation paths can be demonstrated. These values are illustrative
test data only; they are not actual Insurer1 or Insurer2 policy terms, eligibility
decisions, negotiated rates, or payer determinations.

| Configured value | Plan A / Insurer1 | Plan B / Insurer2 |
| --- | ---: | ---: |
| Mock active status | true | true |
| Mock eligibility verified | true | true |
| Mock effective dates | 2026-01-01 to 2027-12-31 | 2026-01-01 to 2027-12-31 |
| Mock remaining deductible | INR 20,000 | INR 10,000 |
| Mock coinsurance rate | 20% | 10% |
| Mock copay | INR 0 | INR 0 |
| Mock remaining plan limit | INR 500,000 | INR 400,000 |

`coverage_rules.json` labels the assumptions at runtime and configures the
demonstration payer-order rule: the assessment's `primary` member role is mapped
to the configured subscriber role, and that role is treated as primary for this
mock scenario. This yields Plan B first for Aarav and Plan A first for Priya.
This is a configurable demonstration rule, not a claim about applicable insurer
or legal COB rules.

Per-procedure allowed amounts and coverage statuses are also mock values in
`coverage_rules.json`. CPT 29888 and 29881 are configured as covered but require
pre-authorization; the mock authorization status is pending/not approved. Thus
the upcoming surgery is treated as a prospective authorization request, and the
backend withholds payment calculations until authorization is confirmed. CPT
97161 and 97110 are configured for demonstration without pre-authorization, but
the claim still requires those suggested codes and line amounts to be verified
against Priya's actual invoice and clinical documentation.

### Calculation order

1. Validate the submitted claim, service date, policy eligibility, verified
   procedure codes, and that itemized charges equal the billed total.
2. For each procedure and plan, use the lower of the billed line amount and the
   configured mock allowed amount. The combined eligible expense is capped at
   the billed amount.
3. Apply the primary plan's remaining deductible, then copay, then member
   coinsurance. The remaining eligible amount is the primary insurer's payment,
   capped by that plan's remaining limit.
4. For each line, calculate the secondary base from eligible expense remaining
   after the primary payment, capped by the secondary plan's allowed amount.
   Apply the secondary plan's own deductible, copay, coinsurance, and remaining
   plan limit to that base.
5. Cap combined insurer payments at eligible expenses. Patient responsibility is
   the billed amount minus the combined calculated payments; it includes
   non-eligible charges and cost sharing.

These are deterministic mock estimates, not insurer adjudications or paid
claims. Missing, invalid, or unverified inputs continue to require manual review.
No physiotherapy support letter is generated unless a corresponding requirement
is represented in the configured coverage rules.
The output directory contains patient and claim data; restrict its filesystem
access and apply appropriate retention and deletion policies.

## Running tests

From this directory, run:

```powershell
.\mvnw.cmd test
```

On macOS or Linux, use `./mvnw test`.
