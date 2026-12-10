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

The current mock `policies.csv` has no policy rows and the procedure coverage
rules have no entries. Therefore the current sample data cannot establish a payer
order, member IDs, policy numbers, or procedure coverage. Add verified mock data
before expecting insurer-specific documents. No physiotherapy support letter is
generated unless a corresponding requirement is represented in the configured
coverage rules.
The output directory contains patient and claim data; restrict its filesystem
access and apply appropriate retention and deletion policies.

## Running tests

From this directory, run:

```powershell
.\mvnw.cmd test
```

On macOS or Linux, use `./mvnw test`.
