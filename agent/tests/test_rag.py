import json
from types import SimpleNamespace
from unittest.mock import patch

import graph
import rag


def _synthetic_claim_request(patient_id="SYNTH-PAT-001", patient_name="Jane Doe"):
    return {
        "patientId": patient_id,
        "patientName": patient_name,
        "patientNameVerified": True,
        "claimType": "SURGERY",
        "diagnosis": "ACL tear",
        "diagnosisVerified": True,
        "serviceDate": "2026-04-15",
        "claimAmount": 410000,
        "requestedAmount": 410000,
        "procedures": [
            {
                "procedureCode": "29888",
                "description": "ACL reconstruction",
                "medicalCodeVerified": True,
                "amount": 320000,
            }
        ],
        "supportingDocuments": [],
        "supportingDocumentsVerified": True,
    }


def _mock_backend_for_rag(mock_backend, policies, patient_id="SYNTH-PAT-001", claim_id="CLM-RAG-001"):
    mock_backend.get_policies.return_value = {"patientId": patient_id, "policies": policies}
    mock_backend.get_cob.return_value = {
        "patientId": patient_id,
        "primaryPlan": {"insurer": "Insurer1"},
        "secondaryPlan": {"insurer": "Insurer2"},
        "reason": "Subscriber primary",
        "warnings": [],
        "reviewRequired": False,
    }
    mock_backend.analyze_claim.return_value = {
        "claimId": claim_id,
        "patientId": patient_id,
        "status": "PROCESSED",
        "reviewRequired": False,
        "billedAmount": 410000.0,
        "primaryPayment": 300000.0,
        "secondaryPayment": 80000.0,
        "patientResponsibility": 30000.0,
        "explanations": [],
    }
    mock_backend.get_claim_result.return_value = {
        "claimId": claim_id,
        "patientId": patient_id,
        "status": "PROCESSED",
        "reviewRequired": False,
        "billedAmount": 410000.0,
        "primaryPayment": 300000.0,
        "secondaryPayment": 80000.0,
        "patientResponsibility": 30000.0,
        "explanations": [],
    }
    mock_backend.generate_letters.return_value = {
        "claimId": claim_id,
        "readyForSubmission": True,
        "missingRequiredFields": [],
        "documents": [],
    }


def test_load_clauses_one_chunk_per_clause_with_plan_and_id():
    clauses_by_plan = rag.load_clauses_for_plans(
        [("PLAN_A", "plan_a.md"), ("PLAN_B", "plan_b.md")]
    )
    assert len(clauses_by_plan["PLAN_A"]) == 9
    assert len(clauses_by_plan["PLAN_B"]) == 9
    assert clauses_by_plan["PLAN_A"][0].clause_id == "PLAN_A-1.1"
    assert clauses_by_plan["PLAN_A"][0].plan_name == "PLAN_A"
    assert clauses_by_plan["PLAN_B"][0].clause_id == "PLAN_B-1.1"
    assert clauses_by_plan["PLAN_B"][0].plan_name == "PLAN_B"


def test_two_plan_claim_retrieves_top_3_per_plan_and_audits_citations(mock_gemini_everywhere):
    def _embed_side_effect(*, model, contents, config=None):
        task = getattr(config, "task_type", None)
        if task == "RETRIEVAL_QUERY":
            return SimpleNamespace(embeddings=[SimpleNamespace(values=[1.0, 0.0, 0.0])])
        vecs = []
        for idx, text in enumerate(contents):
            if "3.1" in text or "1.1" in text or "2.1" in text:
                vecs.append(SimpleNamespace(values=[0.95, 0.05, 0.0]))
            else:
                vecs.append(SimpleNamespace(values=[0.1, 0.9, float(idx) * 0.01]))
        return SimpleNamespace(embeddings=vecs)

    mock_gemini_everywhere.models.embed_content.side_effect = _embed_side_effect
    mock_gemini_everywhere.interactions.create.side_effect = None
    mock_gemini_everywhere.interactions.create.return_value = SimpleNamespace(
        output_text=json.dumps(
            {
                "answer": "Both plans cover CPT 29888 with prior authorization.",
                "clause_ids": ["PLAN_A-3.1", "PLAN_B-3.1"],
            }
        )
    )

    req = _synthetic_claim_request(patient_id="SYNTH-PAT-001", patient_name="Jane Doe")
    policies = [
        {"policyId": "POL-A-PRIYA", "insurer": "Insurer1"},
        {"policyId": "POL-B-PRIYA", "insurer": "Insurer2"},
    ]

    with patch("graph.client") as mock_backend:
        _mock_backend_for_rag(mock_backend, policies)
        final = graph.run_workflow(claim_request=req)

    assert final["errors"] == {}
    assert final["manual_review_required"] is False
    assert final["rag_answer"] == "Both plans cover CPT 29888 with prior authorization."
    assert final["cited_clause_ids"] == ["PLAN_A-3.1", "PLAN_B-3.1"]
    assert len(final["cited_clauses"]) == 2
    assert {c["plan_name"] for c in final["cited_clauses"]} == {"PLAN_A", "PLAN_B"}

    # Ensure patient name and ID are never sent in retrieval query or generation prompt
    embed_calls = mock_gemini_everywhere.models.embed_content.call_args_list
    query_call = [
        c for c in embed_calls if c.kwargs["config"].task_type == "RETRIEVAL_QUERY"
    ][0]
    query_text = query_call.kwargs["contents"][0]
    assert "Jane Doe" not in query_text
    assert "SYNTH-PAT-001" not in query_text

    gen_prompt = mock_gemini_everywhere.interactions.create.call_args.kwargs["input"]
    assert "Jane Doe" not in gen_prompt
    assert "SYNTH-PAT-001" not in gen_prompt


def test_missing_citation_routes_to_manual_review(mock_gemini_everywhere):
    mock_gemini_everywhere.interactions.create.side_effect = None
    mock_gemini_everywhere.interactions.create.return_value = SimpleNamespace(
        output_text=json.dumps({"answer": "Covered.", "clause_ids": []})
    )
    req = _synthetic_claim_request()
    policies = [{"policyId": "PLAN_A", "insurer": "Insurer1"}]

    with patch("graph.client") as mock_backend:
        _mock_backend_for_rag(mock_backend, policies)
        final = graph.run_workflow(claim_request=req)

    assert final["manual_review_required"] is True
    assert "rag" in final["errors"]
    mock_backend.get_cob.assert_not_called()


def test_unretrieved_citation_routes_to_manual_review(mock_gemini_everywhere):
    mock_gemini_everywhere.interactions.create.side_effect = None
    mock_gemini_everywhere.interactions.create.return_value = SimpleNamespace(
        output_text=json.dumps(
            {"answer": "Covered.", "clause_ids": ["PLAN_A-99.9"]}
        )
    )
    req = _synthetic_claim_request()
    policies = [{"policyId": "PLAN_A", "insurer": "Insurer1"}]

    with patch("graph.client") as mock_backend:
        _mock_backend_for_rag(mock_backend, policies)
        final = graph.run_workflow(claim_request=req)

    assert final["manual_review_required"] is True
    assert "rag" in final["errors"]
    assert "PLAN_A-99.9" in final["errors"]["rag"]
    mock_backend.get_cob.assert_not_called()


def test_two_plan_claim_missing_second_plan_citation_routes_to_review(mock_gemini_everywhere):
    mock_gemini_everywhere.interactions.create.side_effect = None
    mock_gemini_everywhere.interactions.create.return_value = SimpleNamespace(
        output_text=json.dumps(
            {"answer": "Only Plan A cited.", "clause_ids": ["PLAN_A-1.1"]}
        )
    )
    req = _synthetic_claim_request()
    policies = [{"policyId": "PLAN_A"}, {"policyId": "PLAN_B"}]

    with patch("graph.client") as mock_backend:
        _mock_backend_for_rag(mock_backend, policies)
        final = graph.run_workflow(claim_request=req)

    assert final["manual_review_required"] is True
    assert "rag" in final["errors"]
    assert "PLAN_B" in final["errors"]["rag"]
    mock_backend.get_cob.assert_not_called()


def test_unknown_plan_routes_to_manual_review_without_searching_all(mock_gemini_everywhere):
    req = _synthetic_claim_request()
    policies = [{"policyId": "POL-UNKNOWN-999", "insurer": "MysteryInsurer"}]

    with patch("graph.client") as mock_backend:
        _mock_backend_for_rag(mock_backend, policies)
        final = graph.run_workflow(claim_request=req)

    assert final["manual_review_required"] is True
    assert "rag" in final["errors"]
    mock_gemini_everywhere.models.embed_content.assert_not_called()
    mock_gemini_everywhere.interactions.create.assert_not_called()
    mock_backend.get_cob.assert_not_called()


def test_empty_policies_routes_to_manual_review(mock_gemini_everywhere):
    req = _synthetic_claim_request()

    with patch("graph.client") as mock_backend:
        _mock_backend_for_rag(mock_backend, [])
        final = graph.run_workflow(claim_request=req)

    assert final["manual_review_required"] is True
    assert "rag" in final["errors"]
    mock_gemini_everywhere.models.embed_content.assert_not_called()
    mock_backend.get_cob.assert_not_called()


def test_rag_api_failure_routes_to_manual_review_without_crashing(mock_gemini_everywhere):
    mock_gemini_everywhere.models.embed_content.side_effect = RuntimeError(
        "Embedding API unavailable"
    )
    req = _synthetic_claim_request()
    policies = [{"policyId": "PLAN_A"}]

    with patch("graph.client") as mock_backend:
        _mock_backend_for_rag(mock_backend, policies)
        final = graph.run_workflow(claim_request=req)

    assert final["manual_review_required"] is True
    assert "rag" in final["errors"]
    assert "Embedding API unavailable" in final["errors"]["rag"]
    mock_backend.get_cob.assert_not_called()
