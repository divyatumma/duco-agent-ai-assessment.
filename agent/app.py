import hashlib
from datetime import date
from decimal import Decimal, InvalidOperation
from pathlib import Path
from typing import Any

import streamlit as st

from document_extraction import (
    DocumentExtractionError,
    build_ingestion_report,
    document_error_result,
    extract_document,
)
from graph import run_workflow
from seed_prefill import apply_seed


UNKNOWN_VALUE = "Not available — verification required"

SCENARIOS = {
    "aarav_surgery": {
        "label": "Aarav — upcoming ACL surgery",
        "patient_name": "Aarav",
        "claim_type": "Surgery",
        "diagnosis": "Complete ACL tear and medial meniscus tear",
        "claim_amount": "450000",
        "charge_label": "Estimated surgery charges",
        "procedures": [
            {
                "code": "29888",
                "description": "ACL reconstruction surgery",
                "amount": "350000",
                "note": "Assessment-provided procedure and amount.",
            },
            {
                "code": "29881",
                "description": "",
                "amount": "100000",
                "note": "Assessment-provided code and amount; enter the exact estimate description.",
            },
        ],
    },
    "priya_pt": {
        "label": "Priya — completed physical therapy",
        "patient_name": "Priya",
        "claim_type": "Physical Therapy",
        "diagnosis": "Chronic back pain",
        "claim_amount": "30000",
        "charge_label": "Unpaid invoice total",
        "procedures": [
            {
                "code": "97161",
                "description": "Physical therapy evaluation (suggested; verify)",
                "amount": "",
                "note": "Possible code only; verify the code, description, and line amount against the invoice.",
            },
            {
                "code": "97110",
                "description": "Therapeutic exercise (suggested; verify)",
                "amount": "",
                "note": "Possible code only; verify the code, description, and line amount against the invoice.",
            },
        ],
    },
}

UPLOADS = (
    ("aarav_mri_report", "Aarav's MRI report (PDF)", ["pdf"]),
    ("surgeon_estimate", "Surgeon's estimate (JPG/JPEG)", ["jpg", "jpeg"]),
    ("priya_pt_invoice", "Priya's PT invoice (PNG)", ["png"]),
    ("user_query", "User query (TXT)", ["txt"]),
)


def _decimal_value(value: Any) -> Decimal | None:
    if value is None or isinstance(value, bool):
        return None
    try:
        amount = Decimal(str(value).strip().replace(",", ""))
    except (InvalidOperation, ValueError):
        return None
    return amount if amount.is_finite() else None


def _json_number(value: Any) -> int | float | None:
    amount = _decimal_value(value)
    if amount is None:
        return None
    if amount == amount.to_integral_value():
        return int(amount)
    return float(amount)


def build_claim_request(form_values: dict[str, Any]) -> dict[str, Any]:
    """Build the exact camelCase request shape accepted by the backend."""
    procedures = []
    for procedure in form_values.get("procedures", []):
        procedures.append(
            {
                "procedureCode": str(procedure.get("procedure_code", "")).strip(),
                "description": str(procedure.get("description", "")).strip(),
                "medicalCodeVerified": bool(procedure.get("medical_code_verified")),
                "amount": _json_number(procedure.get("amount")),
            }
        )

    request: dict[str, Any] = {
        "patientId": str(form_values.get("patient_id", "")).strip(),
        "patientName": str(form_values.get("patient_name", "")).strip(),
        "patientNameVerified": bool(form_values.get("patient_name_verified")),
        "claimType": str(form_values.get("claim_type", "")).strip(),
        "diagnosis": str(form_values.get("diagnosis", "")).strip(),
        "diagnosisVerified": bool(form_values.get("diagnosis_verified")),
        "serviceDate": str(form_values.get("service_date", "")).strip() or None,
        "claimAmount": _json_number(form_values.get("claim_amount")),
        "requestedAmount": _json_number(form_values.get("requested_amount")),
        "procedures": procedures,
        "supportingDocuments": list(form_values.get("supporting_documents", [])),
        "supportingDocumentsVerified": bool(
            form_values.get("supporting_documents_verified")
        ),
    }

    provider = form_values.get("provider_info", {})
    provider_fields = {
        "providerName": "provider_name",
        "facilityName": "facility_name",
        "address": "address",
        "contactDetails": "contact_details",
        "providerId": "provider_id",
    }
    if any(str(provider.get(key, "")).strip() for key in provider_fields.values()):
        request["providerInfo"] = {
            **{
                api_name: str(provider.get(form_name, "")).strip() or None
                for api_name, form_name in provider_fields.items()
            },
            "verified": bool(provider.get("verified")),
        }

    return request


def validate_claim_request(
    request: dict[str, Any],
    service_date_verified: bool = False,
    require_verified_documents: bool = False,
) -> list[str]:
    """Check user-editable fields against required backend validation."""
    errors = []
    for field, label in (
        ("patientId", "Patient ID"),
        ("patientName", "Patient name"),
        ("claimType", "Claim type"),
        ("diagnosis", "Diagnosis"),
    ):
        if not isinstance(request.get(field), str) or not request[field].strip():
            errors.append(f"{label} is required.")

    service_date = request.get("serviceDate")
    if not isinstance(service_date, str) or not service_date:
        errors.append("Service date is required (YYYY-MM-DD).")
    else:
        try:
            parsed_date = date.fromisoformat(service_date)
            if parsed_date.isoformat() != service_date:
                errors.append("Service date must be a valid date in YYYY-MM-DD format.")
        except ValueError:
            errors.append("Service date must be a valid date in YYYY-MM-DD format.")
    if not service_date_verified:
        errors.append("Verify the service date against a source document.")

    claim_amount = _decimal_value(request.get("claimAmount"))
    if claim_amount is None or claim_amount <= 0:
        errors.append("Claim amount must be a positive number.")

    requested_amount = request.get("requestedAmount")
    if requested_amount is not None:
        parsed_requested = _decimal_value(requested_amount)
        if parsed_requested is None or parsed_requested <= 0:
            errors.append("Requested amount must be positive when provided.")

    procedures = request.get("procedures")
    if not isinstance(procedures, list) or not procedures:
        errors.append("At least one procedure is required.")
        procedures = []

    if require_verified_documents:
        if not request.get("supportingDocuments"):
            errors.append("Upload the source document before submitting this claim.")
        if request.get("supportingDocumentsVerified") is not True:
            errors.append(
                "Verify the supporting document and procedure line amounts before submitting."
            )

    procedure_total = Decimal("0")
    amounts_are_valid = True
    for index, procedure in enumerate(procedures, start=1):
        if not isinstance(procedure, dict):
            errors.append(f"Procedure {index} is invalid.")
            amounts_are_valid = False
            continue
        if not str(procedure.get("procedureCode", "")).strip():
            errors.append(f"Procedure {index} code is required.")
        if not str(procedure.get("description", "")).strip():
            errors.append(f"Procedure {index} description is required.")
        if procedure.get("medicalCodeVerified") is not True:
            errors.append(
                f"Verify procedure {index} code and description against the source document."
            )
        amount = _decimal_value(procedure.get("amount"))
        if amount is None or amount <= 0:
            errors.append(f"Procedure {index} amount must be positive.")
            amounts_are_valid = False
        else:
            procedure_total += amount

    if (
        amounts_are_valid
        and claim_amount is not None
        and procedure_total != claim_amount
    ):
        errors.append("Procedure amounts must add up exactly to the claim amount.")

    return errors


def format_money(value: Any) -> str:
    amount = _decimal_value(value)
    if amount is None:
        return UNKNOWN_VALUE
    return f"₹{amount:,.2f}"


def _save_uploaded_file(document_key: str, uploaded_file: Any) -> None:
    stored_documents = st.session_state.setdefault("uploaded_document_content", {})
    extractions = st.session_state.setdefault("document_extractions", {})
    if uploaded_file is None:
        stored_documents.pop(document_key, None)
        extractions.pop(document_key, None)
        return

    suffix = Path(uploaded_file.name).suffix.lower().lstrip(".")
    allowed_types = dict((key, file_types) for key, _, file_types in UPLOADS)
    if suffix not in allowed_types[document_key]:
        st.error(f"{uploaded_file.name} has an unsupported file type.")
        stored_documents.pop(document_key, None)
        extractions.pop(document_key, None)
        return

    content = uploaded_file.getvalue()
    content_hash = hashlib.sha256(content).hexdigest()
    stored_documents[document_key] = {
        "filename": uploaded_file.name,
        "content_type": uploaded_file.type,
        "content": content,
        "content_hash": content_hash,
    }
    cached = extractions.get(document_key)
    if cached and cached.get("content_hash") == content_hash:
        return

    try:
        extraction = extract_document(document_key, uploaded_file.name, content)
    except DocumentExtractionError as exc:
        extraction = document_error_result(
            document_key,
            uploaded_file.name,
            str(exc),
        )
    extraction.update(
        {
            "content_hash": content_hash,
        }
    )
    extractions[document_key] = extraction


SCENARIO_DOCS = {
    "aarav_surgery": {"aarav_mri_report", "surgeon_estimate"},
    "priya_pt": {"priya_pt_invoice"},
}


def _collect_documents(scenario_key: str | None = None) -> list[str]:
    """Supporting documents for ONE claim only, so another patient's file is never attached."""
    stored_documents = st.session_state.get("uploaded_document_content", {})
    return [
        document["filename"]
        for document_key, document in stored_documents.items()
        if document_key != "user_query"
        and document.get("filename")
        and (scenario_key is None or document_key in SCENARIO_DOCS.get(scenario_key, set()))
    ]


def _render_uploaders() -> None:
    st.subheader("Input documents")
    st.info(
        "PDF text, image OCR, and plain-text extraction are shown for manual review. "
        "Image OCR requires the Tesseract executable. Extracted text and fields are "
        "unverified candidates; they are not sent to the backend or used to infer "
        "clinical details, codes, dates, or amounts."
    )

    columns = st.columns(2)
    for index, (document_key, label, file_types) in enumerate(UPLOADS):
        with columns[index % 2]:
            uploaded_file = st.file_uploader(
                label,
                type=file_types,
                key=f"upload_{document_key}",
                help=f"Expected file type: {', '.join(file_types)}.",
            )
            _save_uploaded_file(document_key, uploaded_file)
            if uploaded_file is not None:
                st.caption(
                    f"Collected: {uploaded_file.name} "
                    f"({len(uploaded_file.getvalue()):,} bytes)"
                )


def _render_document_extraction_reviews() -> list[str]:
    stored_documents = st.session_state.get("uploaded_document_content", {})
    extractions = st.session_state.get("document_extractions", {})
    report = build_ingestion_report(extractions)
    errors = []

    st.subheader("Document extraction results")
    with st.expander("Structured ingestion report (JSON)"):
        st.json(report)

    for record in report["documents"]:
        document_key = record["source"]["document_key"]
        if record["status"] == "missing":
            st.caption(
                f"Not uploaded: {record['source']['filename']} "
                "(missing_fields: file)."
            )
            continue

        stored = stored_documents.get(document_key)
        if not stored:
            continue

        filename = record["source"]["filename"]
        with st.expander(f"Extraction review — {filename}"):
            if record["status"] == "error":
                st.error(record.get("error", "Document extraction failed."))
                errors.append(f"{filename} could not be extracted.")
                continue

            confidence = record.get("confidence", {})
            confidence_value = confidence.get("value")
            if confidence_value is None:
                st.caption(
                    f"Method: {record.get('method', 'unknown')}; "
                    "OCR confidence: not applicable."
                )
            else:
                st.caption(
                    f"Method: OCR; average recognized-word confidence: "
                    f"{confidence_value:.2f}% (not a correctness guarantee)."
                )

            st.markdown("**Explicitly labeled field candidates**")
            st.json(record.get("extracted_fields", {}))
            missing_fields = record.get("missing_fields", [])
            if missing_fields:
                st.warning(
                    "Not detected by explicit label matching: "
                    + ", ".join(missing_fields)
                    + ". This does not prove the source omits those details."
                )

            extracted_text = record.get("text", "")
            if extracted_text:
                st.text_area(
                    "Extracted text",
                    value=extracted_text,
                    height=180,
                    disabled=True,
                    key=(
                        f"extracted_text_{document_key}_"
                        f"{stored['content_hash'][:16]}"
                    ),
                )
            else:
                st.warning(
                    "No text was extracted. Inspect the original document and enter "
                    "only details you can verify."
                )

            reviewed = st.checkbox(
                "I reviewed this extraction against the original document.",
                value=False,
                key=(
                    f"document_review_{document_key}_"
                    f"{stored['content_hash'][:16]}"
                ),
            )
            if not reviewed:
                errors.append(f"Review and confirm the extraction for {filename}.")

    return errors


def _render_extracted_candidates(field_names: tuple[str, ...]) -> None:
    extractions = st.session_state.get("document_extractions", {})
    candidates = []
    for extraction in extractions.values():
        if extraction.get("status") != "extracted":
            continue
        fields = extraction.get("extracted_fields", {})
        for field_name in field_names:
            for value in fields.get(field_name, []):
                candidates.append(
                    {
                        "source": extraction["source"]["filename"],
                        "field": field_name,
                        "value": value,
                    }
                )
    if candidates:
        st.caption("Extracted candidates — review and enter manually; not verified.")
        st.json(candidates)


def _render_procedure_inputs(scenario_key: str, scenario: dict[str, Any]) -> list[dict[str, Any]]:
    st.markdown("#### Procedure lines")
    _render_extracted_candidates(
        ("procedure_codes", "amounts", "total_amount")
    )
    procedure_values = []
    for index, procedure in enumerate(scenario["procedures"], start=1):
        st.markdown(f"**Procedure {index}**")
        code = st.text_input(
            "Procedure code",
            key=f"{scenario_key}_procedure_{index}_code",
        )
        description = st.text_input(
            "Procedure description",
            key=f"{scenario_key}_procedure_{index}_description",
            help=procedure["note"],
        )
        amount = st.text_input(
            "Procedure line amount (INR)",
            key=f"{scenario_key}_procedure_{index}_amount",
        )
        code_verified = st.checkbox(
            "I verified this procedure code and description against the source",
            value=False,
            key=f"{scenario_key}_procedure_{index}_verified",
        )
        st.caption(procedure["note"])
        procedure_values.append(
            {
                "procedure_code": code,
                "description": description,
                "amount": amount,
                "medical_code_verified": code_verified,
            }
        )
    return procedure_values


def _render_claim_form(
    scenario_key: str,
    scenario: dict[str, Any],
    uploaded_documents: list[str],
) -> tuple[dict[str, Any], list[str]]:
    st.subheader("Claim details")
    st.caption(
        "Values are pre-filled from the repository seed data (data/claim_requests). "
        "Review them; the service date still needs your verification tick."
    )

    patient_id = st.text_input(
        "Backend patient ID",
        key=f"{scenario_key}_patient_id",
        help="Use the actual patient ID present in the backend data. Names are not used as IDs.",
    )
    _render_extracted_candidates(("patient_name",))
    patient_name = st.text_input(
        "Patient name",
        key=f"{scenario_key}_patient_name",
    )
    patient_name_verified = st.checkbox(
        "I verified the patient name against a reliable source",
        value=False,
        key=f"{scenario_key}_patient_name_verified",
    )
    claim_type = st.text_input(
        "Claim type",
        key=f"{scenario_key}_claim_type",
    )
    _render_extracted_candidates(("diagnosis",))
    diagnosis = st.text_input(
        "Diagnosis",
        key=f"{scenario_key}_diagnosis",
        help="Prefilled scenario text is not treated as clinically verified.",
    )
    diagnosis_verified = st.checkbox(
        "I verified this diagnosis against clinical documentation",
        value=False,
        key=f"{scenario_key}_diagnosis_verified",
    )
    _render_extracted_candidates(("service_date", "planned_service_date"))
    service_date = st.text_input(
        "Service date (YYYY-MM-DD)",
        key=f"{scenario_key}_service_date",
        placeholder="YYYY-MM-DD",
    )
    service_date_verified = st.checkbox(
        "I verified the service date against a source document",
        value=False,
        key=f"{scenario_key}_service_date_verified",
    )

    st.markdown(f"#### {scenario['charge_label']}")
    st.caption(
        "This is the assessment-provided charge value, not an approved or payable amount."
    )
    claim_amount = st.text_input(
        "Claim amount (INR)",
        key=f"{scenario_key}_claim_amount",
    )
    requested_amount = st.text_input(
        "Requested amount (optional, INR)",
        key=f"{scenario_key}_requested_amount",
        help="Leave blank unless a verified requested amount is available.",
    )

    procedure_values = _render_procedure_inputs(scenario_key, scenario)

    with st.expander("Provider details (optional)"):
        provider_values = {
            "provider_name": st.text_input(
                "Provider name", key=f"{scenario_key}_provider_name"
            ),
            "facility_name": st.text_input(
                "Facility name", key=f"{scenario_key}_facility_name"
            ),
            "address": st.text_input(
                "Provider address", key=f"{scenario_key}_provider_address"
            ),
            "provider_id": st.text_input(
                "Provider ID", key=f"{scenario_key}_provider_id"
            ),
            "verified": st.checkbox(
                "I verified these provider details",
                value=False,
                key=f"{scenario_key}_provider_verified",
            ),
        }

    supporting_documents_verified = st.checkbox(
        "I verified the uploaded documents and procedure line amounts against the source",
        value=False,
        key=f"{scenario_key}_documents_verified",
    )

    form_values = {
        "patient_id": patient_id,
        "patient_name": patient_name,
        "patient_name_verified": patient_name_verified,
        "claim_type": claim_type,
        "diagnosis": diagnosis,
        "diagnosis_verified": diagnosis_verified,
        "service_date": service_date,
        "claim_amount": claim_amount,
        "requested_amount": requested_amount,
        "procedures": procedure_values,
        "provider_info": provider_values,
        "supporting_documents": uploaded_documents,
        "supporting_documents_verified": supporting_documents_verified,
    }
    request = build_claim_request(form_values)
    require_verified_documents = scenario_key == "priya_pt"
    errors = validate_claim_request(
        request,
        service_date_verified=service_date_verified,
        require_verified_documents=require_verified_documents,
    )
    if (
        require_verified_documents
        and not st.session_state.get("uploaded_document_content", {}).get(
            "priya_pt_invoice"
        )
    ):
        errors.append("Upload Priya's PT invoice before submitting this claim.")
    return request, errors


def _display_value(value: Any) -> str:
    return format_money(value)


def _render_results(bundle: dict[str, Any]) -> None:
    result = bundle["result"]
    request = bundle["claim_request"]
    scenario = SCENARIOS[bundle["scenario_key"]]

    st.header("Latest workflow results")
    st.caption(f"Last submitted claim: {scenario['label']}")
    if result.get("manual_review_required"):
        st.error("Manual review is required. Do not treat this result as an insurer approval.")
    else:
        st.success("The workflow did not report a manual-review requirement.")

    tabs = st.tabs(
        ["Policies", "COB", "Claim analysis", "Result & finances", "Letters", "Warnings"]
    )

    with tabs[0]:
        st.subheader("Retrieved policies")
        if result.get("policy_information") is None:
            st.info("Policy information was not returned.")
        else:
            st.json(result["policy_information"])

    with tabs[1]:
        st.subheader("Coordination of Benefits")
        cob = result.get("cob_findings")
        if cob is None:
            st.info("No COB determination was returned.")
        else:
            review_required = cob.get("reviewRequired")
            if review_required is True:
                st.error("Payer order is unresolved — manual review required.")
            elif review_required is False:
                st.success("The backend did not flag the COB determination for review.")
            else:
                st.warning("Payer-order status is unavailable — verification required.")

            primary = cob.get("primaryPlan")
            secondary = cob.get("secondaryPlan")
            st.write(
                "**Primary payer returned by backend:**",
                (primary or {}).get("insurer", UNKNOWN_VALUE)
                if isinstance(primary, dict)
                else UNKNOWN_VALUE,
            )
            st.write(
                "**Secondary payer returned by backend:**",
                (secondary or {}).get("insurer", UNKNOWN_VALUE)
                if isinstance(secondary, dict)
                else UNKNOWN_VALUE,
            )
            st.write("**Backend reason:**", cob.get("reason") or UNKNOWN_VALUE)
            st.json(cob)

    with tabs[2]:
        st.subheader("Claim analysis")
        if result.get("claim_analysis") is None:
            st.info("Claim analysis was not returned.")
        else:
            st.json(result["claim_analysis"])

        st.subheader("Persisted claim result")
        if result.get("claim_result") is None:
            st.info("A persisted claim result was not retrieved.")
        else:
            st.json(result["claim_result"])

    with tabs[3]:
        st.subheader("Charge and backend-returned financial values")
        submitted_amount = request.get("claimAmount")
        st.metric(
            "Assessment charge submitted",
            _display_value(submitted_amount),
            help="Input charge only; not an approved amount, coverage determination, or insurer payment.",
        )

        calculations = result.get("financial_calculations") or {}
        columns = st.columns(4)
        labels = (
            ("Backend billed amount", "billedAmount"),
            ("Primary payment", "primaryPayment"),
            ("Secondary payment", "secondaryPayment"),
            ("Patient responsibility", "patientResponsibility"),
        )
        for column, (label, key) in zip(columns, labels):
            with column:
                st.metric(label, _display_value(calculations.get(key)))

        st.caption(
            "Payment and responsibility values above are displayed only when returned "
            "by the backend. No amounts are calculated in the frontend."
        )
        payment_components = []
        for label, key in (
            ("Primary insurer", "primaryPayment"),
            ("Secondary insurer", "secondaryPayment"),
            ("Patient responsibility", "patientResponsibility"),
        ):
            amount = _decimal_value(calculations.get(key))
            if amount is not None:
                payment_components.append(
                    {"component": label, "amount_inr": float(amount)}
                )
        if payment_components:
            st.subheader("Backend-reported payment breakdown")
            st.bar_chart(
                payment_components,
                x="component",
                y="amount_inr",
                horizontal=True,
            )
            st.caption(
                "Only numeric components returned by the backend are shown. "
                "This chart does not imply approval or adjudication."
            )
        else:
            st.info("No backend payment components are available to chart.")

    with tabs[4]:
        st.subheader("Authorization or claim-letter drafts")
        if result.get("letter_generation_skipped"):
            st.warning(
                "Letter generation was skipped because the backend did not confirm "
                "a usable primary and secondary payer order."
            )
        drafts = result.get("letter_drafts")
        if drafts is None:
            st.info("No letter draft response is available.")
        else:
            ready = drafts.get("readyForSubmission")
            if ready is True:
                st.success(
                    "The backend reports this draft is ready for submission. "
                    "This does not mean an insurer has approved it."
                )
            elif ready is False:
                st.warning("The backend reports this draft is not ready for submission.")
            else:
                st.warning("Submission readiness was not returned by the backend.")

            st.write("**Draft status:**", drafts.get("draftStatus") or UNKNOWN_VALUE)
            missing = drafts.get("missingRequiredFields") or []
            if missing:
                st.write("**Missing required fields:**", ", ".join(map(str, missing)))

            for index, document in enumerate(drafts.get("documents") or []):
                title = " — ".join(
                    str(value)
                    for value in (
                        document.get("payerRole"),
                        document.get("insurer"),
                        document.get("filename"),
                    )
                    if value
                ) or f"Letter draft {index + 1}"
                with st.expander(title):
                    st.write("**Actual draft status:**", document.get("status") or UNKNOWN_VALUE)
                    document_missing = document.get("missingRequiredFields") or []
                    if document_missing:
                        st.write(
                            "**Missing fields:**",
                            ", ".join(map(str, document_missing)),
                        )
                    st.text(document.get("content") or "No draft content returned.")

    with tabs[5]:
        st.subheader("Warnings and endpoint errors")
        errors = result.get("errors") or {}
        warnings = result.get("warnings") or []
        if errors:
            for step, message in errors.items():
                st.error(f"{step}: {message}")
        else:
            st.success("No endpoint errors were returned.")
        if warnings:
            for warning in warnings:
                st.warning(warning)
        else:
            st.info("No warnings were returned.")


def main() -> None:
    st.set_page_config(
        page_title="DuCO-Agent — Dual Coverage Intelligence",
        layout="wide",
    )
    st.title("DuCO-Agent — Dual Coverage Intelligence")
    st.write(
        "Coordinate mock insurance policies, backend claim analysis, and "
        "authorization-letter drafts for dual-coverage scenarios. Insurance decisions "
        "and financial calculations come only from the backend."
    )

    st.markdown("### Assessment scenarios")
    aarav_column, priya_column = st.columns(2)
    with aarav_column:
        st.info(
            "**Aarav — upcoming ACL surgery**  \n"
            "Assessment estimate: ₹4,50,000. The estimate lists CPT 29888 and CPT 29881. "
            "The MRI scenario describes complete ACL and medial meniscus tears."
        )
    with priya_column:
        st.info(
            "**Priya — completed physical therapy**  \n"
            "Unpaid invoice total: ₹30,000. CPT 97161 and 97110 are possible suggestions "
            "only and must be verified against source documentation."
        )

    _render_uploaders()
    document_review_errors = _render_document_extraction_reviews()
    st.divider()

    selected_label = st.selectbox(
        "Choose a claim",
        options=[scenario["label"] for scenario in SCENARIOS.values()],
        key="selected_claim_label",
    )
    scenario_key = next(
        key for key, scenario in SCENARIOS.items() if scenario["label"] == selected_label
    )
    scenario = SCENARIOS[scenario_key]
    seeded = apply_seed(scenario_key, scenario)
    if st.button("Reload seeded repository data"):
        seeded = apply_seed(scenario_key, scenario, force=True)
    st.caption("Form pre-filled from repository seed data." if seeded else "No seed file found; using built-in scenario defaults.")
    request, validation_errors = _render_claim_form(
        scenario_key,
        scenario,
        _collect_documents(scenario_key),
    )
    validation_errors.extend(document_review_errors)

    with st.expander("Backend request preview", expanded=True):
        st.caption(
            "Review this request before analysis. Uploaded files are represented by "
            "their filenames only; their contents are not sent to the backend."
        )
        st.json(request)
        if validation_errors:
            st.warning("This request is not ready to submit:")
            for error in validation_errors:
                st.write(f"- {error}")
        else:
            st.success("Required fields and procedure totals are ready for submission.")

    if st.button("Analyze Claim", type="primary"):
        if validation_errors:
            st.error("Correct the request validation issues before submitting.")
        else:
            try:
                with st.spinner("Running the DuCO-Agent workflow..."):
                    result = run_workflow(request)
                st.session_state["last_workflow"] = {
                    "scenario_key": scenario_key,
                    "claim_request": request,
                    "result": result,
                }
                st.session_state.pop("workflow_run_error", None)
            except Exception:
                st.session_state["workflow_run_error"] = (
                    "The workflow could not complete. Check that the backend is "
                    "running at the configured API URL, then try again."
                )

    if st.session_state.get("workflow_run_error"):
        st.error(st.session_state["workflow_run_error"])

    last_workflow = st.session_state.get("last_workflow")
    if last_workflow:
        _render_results(last_workflow)


if __name__ == "__main__":
    main()