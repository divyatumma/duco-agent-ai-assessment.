import json
from copy import deepcopy
from types import SimpleNamespace
from unittest.mock import patch

import graph


def _synthetic_claim_request(
    *,
    patient_id="SYNTH-JANE-001",
    patient_name="Jane Doe",
    diagnosis="Acute knee sprain",
    total_amount=1500,
    procedure_codes=("99213",),
):
    per_proc = total_amount / len(procedure_codes) if procedure_codes else total_amount
    return {
        "patientId": patient_id,
        "patientName": patient_name,
        "patientNameVerified": True,
        "claimType": "OUTPATIENT",
        "diagnosis": diagnosis,
        "diagnosisVerified": True,
        "serviceDate": "2026-03-10",
        "claimAmount": total_amount,
        "requestedAmount": total_amount,
        "procedures": [
            {
                "procedureCode": code,
                "description": f"Synthetic procedure {code}",
                "medicalCodeVerified": True,
                "amount": per_proc,
            }
            for code in procedure_codes
        ],
        "supportingDocuments": ["synthetic_doc.png"],
        "supportingDocumentsVerified": True,
    }


def _mock_backend(mock_client, patient_id="SYNTH-JANE-001", claim_id="CLM-SYNTH-001"):
    mock_client.get_policies.return_value = {
        "patientId": patient_id,
        "policies": [
            {"policyId": "PLAN_A", "insurer": "Insurer1", "memberRole": "SUBSCRIBER"},
            {"policyId": "PLAN_B", "insurer": "Insurer2", "memberRole": "DEPENDENT"},
        ],
    }
    mock_client.get_cob.return_value = {
        "patientId": patient_id,
        "primaryPlan": {"insurer": "SynthPrimary"},
        "secondaryPlan": {"insurer": "SynthSecondary"},
        "reason": "Synthetic COB",
        "warnings": [],
        "reviewRequired": False,
    }
    mock_client.analyze_claim.return_value = {
        "claimId": claim_id,
        "patientId": patient_id,
        "status": "PROCESSED",
        "reviewRequired": False,
        "billedAmount": 1500.0,
        "primaryPayment": 1200.0,
        "secondaryPayment": 200.0,
        "patientResponsibility": 100.0,
        "explanations": [],
    }
    mock_client.get_claim_result.return_value = {
        "claimId": claim_id,
        "patientId": patient_id,
        "status": "PROCESSED",
        "reviewRequired": False,
        "billedAmount": 1500.0,
        "primaryPayment": 1200.0,
        "secondaryPayment": 200.0,
        "patientResponsibility": 100.0,
        "explanations": [],
    }
    mock_client.generate_letters.return_value = {
        "claimId": claim_id,
        "readyForSubmission": True,
        "missingRequiredFields": [],
        "documents": [],
    }


def test_complete_claim_continues_to_backend(mock_gemini_everywhere):
    default_fn = mock_gemini_everywhere.interactions.create.side_effect

    def _side_effect(*, model, input, response_format=None):
        if "Policy Clauses:" in input:
            return default_fn(model=model, input=input, response_format=response_format)
        return SimpleNamespace(
            output_text=json.dumps(
                {
                    "patient_name": "Jane Doe",
                    "procedure_codes": ["99213"],
                    "diagnosis": "Acute knee sprain",
                    "total_amount": 1500.0,
                }
            )
        )

    mock_gemini_everywhere.interactions.create.side_effect = _side_effect
    req = _synthetic_claim_request()
    original_req = deepcopy(req)

    with patch("graph.client") as mock_backend:
        _mock_backend(mock_backend)
        final = graph.run_workflow(
            claim_request=req,
            patient_id="SYNTH-JANE-001",
            documents={
                "claim_document": {
                    "text": "Patient Name: Jane Doe\nCPT 99213\nDiagnosis: Acute knee sprain\nTotal: Rs. 1500",
                    "extracted_fields": {
                        "patient_name": ["Jane Doe"],
                        "procedure_codes": ["99213"],
                        "diagnosis": ["Acute knee sprain"],
                        "total_amount": ["Total: Rs. 1500"],
                    },
                }
            },
        )

    assert final["errors"] == {}
    assert final["manual_review_required"] is False
    assert final["extracted_claims"]["claim_document"]["total_amount"] == 1500.0
    assert req == original_req
    mock_backend.analyze_claim.assert_called_once_with(req)


def test_missing_total_routes_to_manual_review(mock_gemini_everywhere):
    mock_gemini_everywhere.interactions.create.side_effect = None
    mock_gemini_everywhere.interactions.create.return_value = SimpleNamespace(
        output_text=json.dumps(
            {
                "patient_name": "Jane Doe",
                "procedure_codes": ["99213"],
                "diagnosis": "Acute knee sprain",
                "total_amount": None,
            }
        )
    )
    req = _synthetic_claim_request()

    with patch("graph.client") as mock_backend:
        final = graph.run_workflow(
            claim_request=req,
            patient_id="SYNTH-JANE-001",
            documents={
                "priya_pt_invoice": {
                    "text": "Patient Name: Jane Doe\nTherapy invoice without total",
                    "extracted_fields": {"patient_name": ["Jane Doe"]},
                }
            },
        )

    assert final["manual_review_required"] is True
    assert "llm_extract" in final["errors"]
    assert "total_amount" in final["review_reason"]
    mock_backend.get_policies.assert_not_called()
    mock_backend.analyze_claim.assert_not_called()


def test_missing_mri_total_does_not_trigger_review(mock_gemini_everywhere):
    default_fn = mock_gemini_everywhere.interactions.create.side_effect

    def _side_effect(*, model, input, response_format=None):
        if "Policy Clauses:" in input:
            return default_fn(model=model, input=input, response_format=response_format)
        return SimpleNamespace(
            output_text=json.dumps(
                {
                    "patient_name": "Jane Doe",
                    "procedure_codes": [],
                    "diagnosis": "Acute knee sprain",
                    "total_amount": None,
                }
            )
        )

    mock_gemini_everywhere.interactions.create.side_effect = _side_effect
    req = _synthetic_claim_request()

    with patch("graph.client") as mock_backend:
        _mock_backend(mock_backend)
        final = graph.run_workflow(
            claim_request=req,
            patient_id="SYNTH-JANE-001",
            documents={
                "aarav_mri_report": {
                    "text": "Patient Name: Jane Doe\nImpression: Acute knee sprain",
                    "extracted_fields": {
                        "patient_name": ["Jane Doe"],
                        "diagnosis": ["Acute knee sprain"],
                    },
                }
            },
        )

    assert final["errors"] == {}
    assert final["manual_review_required"] is False
    mock_backend.analyze_claim.assert_called_once()


def test_wrong_total_caught_by_record_check(mock_gemini_everywhere):
    mock_gemini_everywhere.interactions.create.side_effect = None
    mock_gemini_everywhere.interactions.create.return_value = SimpleNamespace(
        output_text=json.dumps(
            {
                "patient_name": "Jane Doe",
                "procedure_codes": ["99213"],
                "diagnosis": "Acute knee sprain",
                "total_amount": 9999.99,
            }
        )
    )
    req = _synthetic_claim_request(total_amount=1500)
    original_req = deepcopy(req)

    with patch("graph.client") as mock_backend:
        final = graph.run_workflow(
            claim_request=req,
            patient_id="SYNTH-JANE-001",
            documents={
                "surgeon_estimate": {
                    "text": "Patient Name: Jane Doe\nCPT 99213\nEstimated Total: Rs. 9999.99",
                    "extracted_fields": {
                        "patient_name": ["Jane Doe"],
                        "procedure_codes": ["99213"],
                        "total_amount": ["Estimated Total: Rs. 9999.99"],
                    },
                }
            },
        )

    assert final["manual_review_required"] is True
    assert "llm_extract" in final["errors"]
    assert "claim record" in final["review_reason"]
    assert req == original_req
    mock_backend.analyze_claim.assert_not_called()


def test_invalid_api_key_routes_to_manual_review_without_crashing(mock_gemini_everywhere):
    mock_gemini_everywhere.interactions.create.side_effect = RuntimeError(
        "401 API key not valid"
    )
    req = _synthetic_claim_request()

    with patch("graph.client") as mock_backend:
        final = graph.run_workflow(
            claim_request=req,
            patient_id="SYNTH-JANE-001",
            documents={
                "surgeon_estimate": {
                    "text": "Patient Name: Jane Doe\nCPT 99213\nEstimated Total: Rs. 1500",
                    "extracted_fields": {},
                }
            },
        )

    assert final["manual_review_required"] is True
    assert "llm_extract" in final["errors"]
    assert "RuntimeError" in final["review_reason"]
    assert final["extracted_claims"]["surgeon_estimate"] is None
    mock_backend.analyze_claim.assert_not_called()


def test_several_documents_extracted_separately(mock_gemini_everywhere):
    default_fn = mock_gemini_everywhere.interactions.create.side_effect
    mri_response = SimpleNamespace(
        output_text=json.dumps(
            {
                "patient_name": "Jane Doe",
                "procedure_codes": [],
                "diagnosis": "Acute knee sprain",
                "total_amount": None,
            }
        )
    )
    estimate_response = SimpleNamespace(
        output_text=json.dumps(
            {
                "patient_name": "Jane Doe",
                "procedure_codes": ["99213"],
                "diagnosis": None,
                "total_amount": 1500.0,
            }
        )
    )
    extract_responses = iter([mri_response, estimate_response])

    def _side_effect(*, model, input, response_format=None):
        if "Policy Clauses:" in input:
            return default_fn(model=model, input=input, response_format=response_format)
        return next(extract_responses)

    mock_gemini_everywhere.interactions.create.side_effect = _side_effect
    req = _synthetic_claim_request()

    with patch("graph.client") as mock_backend:
        _mock_backend(mock_backend)
        final = graph.run_workflow(
            claim_request=req,
            patient_id="SYNTH-JANE-001",
            documents={
                "aarav_mri_report": {
                    "text": "Patient Name: Jane Doe\nImpression: Acute knee sprain",
                    "extracted_fields": {
                        "patient_name": ["Jane Doe"],
                        "diagnosis": ["Acute knee sprain"],
                    },
                },
                "surgeon_estimate": {
                    "text": "Patient Name: Jane Doe\nCPT 99213\nTotal: Rs. 1500",
                    "extracted_fields": {
                        "patient_name": ["Jane Doe"],
                        "procedure_codes": ["99213"],
                        "total_amount": ["Total: Rs. 1500"],
                    },
                },
            },
        )

    extraction_calls = [
        c
        for c in mock_gemini_everywhere.interactions.create.call_args_list
        if "Policy Clauses:" not in c.kwargs["input"]
    ]
    assert len(extraction_calls) == 2
    assert final["errors"] == {}
    assert final["manual_review_required"] is False
    assert final["extracted_claims"]["aarav_mri_report"]["total_amount"] is None
    assert final["extracted_claims"]["surgeon_estimate"]["total_amount"] == 1500.0
    mock_backend.analyze_claim.assert_called_once()


def test_llm_regex_disagreement_routes_to_manual_review(mock_gemini_everywhere):
    mock_gemini_everywhere.interactions.create.return_value = SimpleNamespace(
        output_text=json.dumps(
            {
                "patient_name": "Jane Doe",
                "procedure_codes": ["99213"],
                "diagnosis": "Acute knee sprain",
                "total_amount": 1500.0,
            }
        )
    )
    req = _synthetic_claim_request(total_amount=1500)
    original_req = deepcopy(req)

    with patch("graph.client") as mock_backend:
        final = graph.run_workflow(
            claim_request=req,
            patient_id="SYNTH-JANE-001",
            documents={
                "surgeon_estimate": {
                    "text": "Patient Name: Jane Doe\nCPT 99213\nTotal: Rs. 1800",
                    "extracted_fields": {
                        "patient_name": ["Jane Doe"],
                        "procedure_codes": ["99213"],
                        "total_amount": ["Total: Rs. 1800"],
                    },
                }
            },
        )

    assert final["manual_review_required"] is True
    assert "llm_extract" in final["errors"]
    assert "disagrees with regex extraction" in final["review_reason"]
    assert req == original_req
    mock_backend.analyze_claim.assert_not_called()


def test_from_documents_missing_text_routes_to_manual_review(mock_gemini_everywhere):
    req = _synthetic_claim_request()

    with (
        patch("graph.multimodal_check.run") as mock_mc_run,
        patch("graph.build_claim_requests.build") as mock_bcr_build,
        patch("graph.client") as mock_backend,
    ):
        mock_mc_run.return_value = {
            "checks": [{"check": "ok", "status": "PASS", "detail": ""}],
            "documents": {},
        }
        mock_bcr_build.return_value = {"CLM-SYNTH-001": req}

        final = graph.run_workflow(
            claim_id="CLM-SYNTH-001",
            from_documents=True,
        )

    assert final["manual_review_required"] is True
    assert "llm_extract" in final["errors"]
    mock_gemini_everywhere.interactions.create.assert_not_called()
    mock_backend.analyze_claim.assert_not_called()
