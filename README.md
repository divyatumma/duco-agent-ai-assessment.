# DuCO-Agent: Dual-Coverage Claims Coordination (prototype)

A prototype that coordinates two health insurance plans for a married couple and estimates what they will pay out of pocket.

- **Plan A (Insurer1):** Priya is the policyholder, Aarav is a dependent.
- **Plan B (Insurer2):** Aarav is the policyholder, Priya is a dependent.
- **Claims:** Aarav's planned ACL surgery (₹4,50,000) and Priya's physical therapy bill (₹30,000).

For each claim the system reads the supporting documents, decides which insurer pays first (Coordination of Benefits), applies each plan's deductible, copay and coinsurance, and drafts pre-authorization letters for both insurers.

> **All data is synthetic.** The policies, allowed amounts, deductibles, dates and documents are made up for this prototype. Results are estimates, not insurer decisions or approvals.

## How it works

```
Streamlit UI (agent/app.py)
    │  uploads + claim form
    ▼
LangGraph agent (agent/graph.py)
    multimodal_extract → validate_input → policy → cob → claim_analysis → claim_result → letters → finalize
    │  REST (agent/api_client.py)
    ▼
Spring Boot backend (backend/)
    PolicyService · CobService · ClaimService · CalculationService · ValidationService · AuthorizationLetterService
    │
    ▼
Files: policies.csv · coverage_rules.json · results/*.json · letters/*.txt   (no database)
```

- **Deterministic decisions.** Payer order, validation and every payment figure come from the Spring Boot backend. The agent only coordinates the calls. No language model makes insurance or money decisions.
- **Documents.** `agent/document_extraction.py` reads PDF text (pypdf), scanned images (Tesseract OCR) and plain text, and pulls out labeled fields with regular expressions. `agent/multimodal_check.py` cross-checks those fields against the repository data (patient identity, procedure codes, totals, diagnosis-to-procedure support). OCR output is treated as a candidate until a person verifies it.
- **Fail safe.** If a field is unverified or a required pre-authorization is not approved, the backend returns no payment figures and marks the claim `REVIEW_REQUIRED`.
- **Letters.** Drafts are rendered from `backend/src/main/resources/templates/`. Unknown values appear as `[MISSING: field]` instead of guessed text, and the draft status is `DRAFT_NEEDS_INFORMATION` until everything is supplied.

## Repository layout

| Path | Contents |
|---|---|
| `backend/` | Spring Boot 3.5 / Java 21 REST API, services, file repositories, JUnit tests |
| `backend/src/main/resources/data/` | `policies.csv`, `coverage_rules.json` (pre-auth pending), `coverage_rules_preauth_approved.json` (what-if) |
| `backend/src/main/resources/templates/` | `preauth-primary.txt`, `preauth-secondary.txt` |
| `agent/` | LangGraph workflow, Streamlit app, document extraction, API client, Python tests |
| `agent/mock_inputs/` | The four mock inputs: invoice PNG, MRI PDF, surgeon estimate JPG, query TXT |
| `agent/data/` | Seed claim requests (`claim_requests/`), `claim_dates.json` and copies of the policy and rules files used by the offline cross-check |

## API

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/health` | Health check |
| GET | `/api/policies/{patientId}` | Policies for a patient |
| GET | `/api/cob/{patientId}` | Primary and secondary plan decision |
| POST | `/api/claims/analyze` | Validate and calculate a claim |
| GET | `/api/claims/{claimId}/result` | Stored claim result |
| POST | `/api/claims/{claimId}/letters` | Generate pre-authorization drafts |

## Run it

**Requirements:** Java 21, Python 3.10+, and [Tesseract OCR](https://github.com/tesseract-ocr/tesseract) on your PATH (or set `TESSERACT_CMD`).

1. **Start the backend**
   ```bash
   cd backend
   ./mvnw spring-boot:run        # Windows: mvnw.cmd spring-boot:run
   ```
   The first request after start can take several seconds.
   Storage folders are set in `backend/src/main/resources/application.properties`. Point `duco.storage.letters-dir` and `duco.storage.results-dir` at folders that exist on your machine.

2. **Start the app**
   ```bash
   cd agent
   python -m venv .venv && source .venv/bin/activate     # Windows: .venv\Scripts\activate
   pip install -r requirements.txt
   streamlit run app.py
   ```
   Optionally set `DUCO_API_BASE_URL` (default `http://localhost:8080`).

3. **Use it**
   1. Choose a claim. The form is pre-filled from `agent/data/claim_requests/`.
   2. Upload the four files from `agent/mock_inputs/`.
   3. Tick the verification boxes you have checked, including the service date.
   4. Click **Analyze Claim**.

Command-line run without the UI: `python graph.py data/claim_requests/CLM-PRIYA-PT.json`.

## Demo scenarios

| Claim | Primary | Secondary | Result |
|---|---|---|---|
| Priya's PT (₹30,000) | Insurer1 (`POL-A-PRIYA`) pays ₹16,800 | Insurer2 (`POL-B-PRIYA`) pays ₹3,990 | Out of pocket **₹9,210**, `VALIDATED` |
| Aarav's surgery (₹4,50,000), default rules | Insurer2 (`POL-B-AARAV`) | Insurer1 (`POL-A-AARAV`) | `REVIEW_REQUIRED`: surgery codes 29888 and 29881 need pre-authorization that is not yet approved, so no payment figures are shown. Letters are drafted. |
| Aarav's surgery, what-if (pre-auth approved) | Insurer2 pays ₹3,83,400 | Insurer1 pays ₹32,480 | Out of pocket **₹34,120** |

To run the what-if, start the backend with
`--duco.data.coverage-rules=classpath:data/coverage_rules_preauth_approved.json`.

## Tests

```bash
cd backend && ./mvnw test                 # JUnit tests (controllers, services, repositories)
cd agent && python -m pytest tests        # Python tests
```

## Known limitations

- Synthetic data only. There is no integration with a real insurer, and pre-authorization approval is a flag in a JSON file.
- The COB rule is a configured assumption (the plan where the patient is the policyholder is primary), not a legal determination. `coinsuranceRate` is treated as the patient's share.
- OCR can misread values (a date was misread during testing), so extracted fields stay unverified until a person checks them. The procedure-code lookup for the PT invoice is a small keyword table, not a general medical coder.
- Provider contact details are required by the letter service but have no field in the form, so letters stay drafts.
- Files are stored as JSON and text, with no authentication or encryption. A real deployment would need a database, access control and protection of medical data.
- Claim IDs are random UUIDs, so submitting the same claim twice creates two records.
