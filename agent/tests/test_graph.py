import unittest
from unittest.mock import patch

from graph import (
    build_graph,
    cob_node,
    letter_node,
    policy_node,
)


PATIENT_ID = "test-patient"
CLAIM_ID = "CLM-test-id-from-backend"


def claim_request():
    return {
        "patientId": PATIENT_ID,
        "patientName": "Test Patient",
        "patientNameVerified": False,
        "claimType": "TEST",
        "diagnosis": "Test diagnosis",
        "diagnosisVerified": False,
        "serviceDate": "2026-01-01",
        "claimAmount": 1.0,
        "procedures": [
            {
                "procedureCode": "TEST-CODE",
                "description": "Test procedure",
                "medicalCodeVerified": False,
                "amount": 1.0,
            }
        ],
        "supportingDocuments": [],
        "supportingDocumentsVerified": False,
    }


def policies_response():
    return {
        "patientId": PATIENT_ID,
        "policies": [
            {"policyId": "POL-A-PRIYA", "insurer": "Insurer1", "memberRole": "SUBSCRIBER"},
            {"policyId": "POL-B-PRIYA", "insurer": "Insurer2", "memberRole": "DEPENDENT"},
        ],
    }


def cob_response(review_required=True):
    return {
        "patientId": PATIENT_ID,
        "primaryPlan": None,
        "secondaryPlan": None,
        "reason": "Backend test response",
        "warnings": [],
        "reviewRequired": review_required,
    }


def claim_response(claim_id=CLAIM_ID):
    return {
        "claimId": claim_id,
        "patientId": PATIENT_ID,
        "status": "REVIEW_REQUIRED",
        "reviewRequired": True,
        "primaryInsurer": None,
        "secondaryInsurer": None,
        "billedAmount": 1.0,
        "primaryPayment": None,
        "secondaryPayment": None,
        "patientResponsibility": None,
        "explanations": ["Backend requires manual review."],
    }


class GraphNodeTests(unittest.TestCase):
    @patch("graph.client")
    def test_policy_node_returns_backend_response(self, mock_client):
        response = policies_response()
        mock_client.get_policies.return_value = response
        state = {"patient_id": PATIENT_ID}

        updates = policy_node(state)

        self.assertEqual(updates["policies"], response)
        mock_client.get_policies.assert_called_once_with(PATIENT_ID)

    @patch("graph.client")
    def test_policy_node_reports_backend_failure(self, mock_client):
        mock_client.get_policies.side_effect = RuntimeError("API unavailable")

        updates = policy_node({"patient_id": PATIENT_ID})

        self.assertIn("policy_retrieval", updates["errors"])
        self.assertIn("API unavailable", updates["errors"]["policy_retrieval"])

    @patch("graph.client")
    def test_cob_node_preserves_backend_review_required(self, mock_client):
        response = cob_response(review_required=True)
        mock_client.get_cob.return_value = response

        updates = cob_node({"patient_id": PATIENT_ID})

        self.assertEqual(updates["cob"], response)
        self.assertTrue(updates["review_required"])
        self.assertTrue(updates["manual_review_required"])
        mock_client.get_cob.assert_called_once_with(PATIENT_ID)

    @patch("graph.client")
    def test_cob_node_preserves_backend_no_review_value(self, mock_client):
        response = cob_response(review_required=False)
        mock_client.get_cob.return_value = response

        updates = cob_node({"patient_id": PATIENT_ID})

        self.assertFalse(updates["review_required"])
        self.assertFalse(updates["manual_review_required"])

    @patch("graph.client")
    def test_cob_node_reports_backend_failure(self, mock_client):
        mock_client.get_cob.side_effect = RuntimeError("COB API unavailable")

        updates = cob_node({"patient_id": PATIENT_ID})

        self.assertIn("cob_retrieval", updates["errors"])
        self.assertIn("COB API unavailable", updates["errors"]["cob_retrieval"])


class WorkflowTests(unittest.TestCase):
    @patch("graph.client")
    def test_end_to_end_requests_letters_when_backend_confirms_payer_order(
        self, mock_client
    ):
        cob = {
            "patientId": PATIENT_ID,
            "primaryPlan": {"insurer": "test-primary"},
            "secondaryPlan": {"insurer": "test-secondary"},
            "reason": "Mocked backend response for workflow test",
            "warnings": [],
            "reviewRequired": False,
        }
        analysis = claim_response()
        result = claim_response()
        letters = {
            "claimId": CLAIM_ID,
            "draftStatus": "DRAFT_NEEDS_INFORMATION",
            "readyForSubmission": False,
            "missingRequiredFields": ["providerName"],
            "documents": [],
        }
        mock_client.get_policies.return_value = policies_response()
        mock_client.get_cob.return_value = cob
        mock_client.analyze_claim.return_value = analysis
        mock_client.get_claim_result.return_value = result
        mock_client.generate_letters.return_value = letters

        final = build_graph().invoke({"claim_request": claim_request()})["final_result"]

        self.assertEqual(final["cob_findings"], cob)
        self.assertEqual(final["claim_id"], CLAIM_ID)
        self.assertEqual(final["claim_result"], result)
        self.assertEqual(final["letter_drafts"], letters)
        self.assertFalse(final["letter_generation_skipped"])
        self.assertIn("providerName", " ".join(final["warnings"]))
        mock_client.generate_letters.assert_called_once_with(CLAIM_ID)

    @patch("graph.client")
    def test_end_to_end_preserves_responses_and_backend_claim_id(self, mock_client):
        policies = policies_response()
        cob = cob_response(review_required=True)
        analysis = claim_response()
        result = claim_response()
        mock_client.get_policies.return_value = policies
        mock_client.get_cob.return_value = cob
        mock_client.analyze_claim.return_value = analysis
        mock_client.get_claim_result.return_value = result

        final = build_graph().invoke({"claim_request": claim_request()})["final_result"]

        self.assertEqual(final["policy_information"], policies)
        self.assertEqual(final["cob_findings"], cob)
        self.assertEqual(final["claim_analysis"], analysis)
        self.assertEqual(final["claim_id"], CLAIM_ID)
        self.assertEqual(final["claim_result"], result)
        self.assertEqual(
            final["financial_calculations"],
            {
                "source": "claim_result",
                "billedAmount": 1.0,
                "primaryPayment": None,
                "secondaryPayment": None,
                "patientResponsibility": None,
            },
        )
        self.assertTrue(final["manual_review_required"])
        self.assertTrue(final["letter_generation_skipped"])
        self.assertIsNone(final["letter_drafts"])
        self.assertTrue(any("manual review" in item.lower() for item in final["warnings"]))
        mock_client.get_policies.assert_called_once_with(PATIENT_ID)
        mock_client.get_cob.assert_called_once_with(PATIENT_ID)
        mock_client.analyze_claim.assert_called_once_with(claim_request())
        mock_client.get_claim_result.assert_called_once_with(CLAIM_ID)
        mock_client.generate_letters.assert_not_called()

    @patch("graph.client")
    def test_policy_failure_stops_all_dependent_calls(self, mock_client):
        mock_client.get_policies.side_effect = RuntimeError("Policy API unavailable")

        final = build_graph().invoke({"claim_request": claim_request()})["final_result"]

        self.assertIn("policy_retrieval", final["errors"])
        self.assertIsNone(final["cob_findings"])
        self.assertIsNone(final["claim_analysis"])
        self.assertIsNone(final["claim_result"])
        mock_client.get_cob.assert_not_called()
        mock_client.analyze_claim.assert_not_called()
        mock_client.get_claim_result.assert_not_called()
        mock_client.generate_letters.assert_not_called()

    @patch("graph.client")
    def test_cob_failure_stops_claim_analysis(self, mock_client):
        mock_client.get_policies.return_value = policies_response()
        mock_client.get_cob.side_effect = RuntimeError("COB API unavailable")

        final = build_graph().invoke({"claim_request": claim_request()})["final_result"]

        self.assertIn("cob_retrieval", final["errors"])
        mock_client.analyze_claim.assert_not_called()
        mock_client.get_claim_result.assert_not_called()

    @patch("graph.client")
    def test_claim_analysis_failure_does_not_fetch_result(self, mock_client):
        mock_client.get_policies.return_value = policies_response()
        mock_client.get_cob.return_value = cob_response(review_required=True)
        mock_client.analyze_claim.side_effect = RuntimeError("Claim API unavailable")

        final = build_graph().invoke({"claim_request": claim_request()})["final_result"]

        self.assertIn("claim_analysis", final["errors"])
        self.assertIsNone(final["claim_result"])
        mock_client.get_claim_result.assert_not_called()
        mock_client.generate_letters.assert_not_called()

    @patch("graph.client")
    def test_claim_result_failure_is_reported(self, mock_client):
        mock_client.get_policies.return_value = policies_response()
        mock_client.get_cob.return_value = cob_response(review_required=True)
        mock_client.analyze_claim.return_value = claim_response()
        mock_client.get_claim_result.side_effect = RuntimeError("Result API unavailable")

        final = build_graph().invoke({"claim_request": claim_request()})["final_result"]

        self.assertEqual(final["claim_id"], CLAIM_ID)
        self.assertIn("claim_result", final["errors"])
        self.assertIsNone(final["claim_result"])
        mock_client.get_claim_result.assert_called_once_with(CLAIM_ID)
        mock_client.generate_letters.assert_not_called()

    @patch("graph.client")
    def test_invalid_claim_id_stops_result_and_letter_requests(self, mock_client):
        mock_client.get_policies.return_value = policies_response()
        mock_client.get_cob.return_value = cob_response(review_required=True)

        for invalid_id in (None, "", 42):
            with self.subTest(claim_id=invalid_id):
                mock_client.reset_mock()
                mock_client.get_policies.return_value = policies_response()
                mock_client.get_cob.return_value = cob_response(review_required=True)
                mock_client.analyze_claim.return_value = claim_response(
                    claim_id=invalid_id
                )

                final = build_graph().invoke(
                    {"claim_request": claim_request()}
                )["final_result"]

                self.assertIn("claim_id", final["errors"])
                self.assertIsNone(final["claim_result"])
                mock_client.get_claim_result.assert_not_called()
                mock_client.generate_letters.assert_not_called()

    @patch("graph.client")
    def test_letter_failure_keeps_persisted_claim_result(self, mock_client):
        persisted = claim_response()
        mock_client.generate_letters.side_effect = RuntimeError(
            "Letter service unavailable"
        )
        state = {
            "patient_id": PATIENT_ID,
            "claim_id": CLAIM_ID,
            "claim_result": persisted,
            "cob": {
                "reviewRequired": False,
                "primaryPlan": {"insurer": "mock-primary"},
                "secondaryPlan": {"insurer": "mock-secondary"},
            },
        }

        updates = letter_node(state)

        self.assertEqual(state["claim_result"], persisted)
        self.assertIn("letter_generation", updates["errors"])
        self.assertIn("Letter service unavailable", updates["errors"]["letter_generation"])
        mock_client.generate_letters.assert_called_once_with(CLAIM_ID)

    @patch("graph.client")
    def test_letter_success_preserves_backend_draft_response(self, mock_client):
        response = {
            "claimId": CLAIM_ID,
            "draftStatus": "DRAFT_NEEDS_INFORMATION",
            "readyForSubmission": False,
            "missingRequiredFields": ["providerName"],
            "documents": [],
        }
        mock_client.generate_letters.return_value = response
        state = {
            "patient_id": PATIENT_ID,
            "claim_id": CLAIM_ID,
            "cob": {
                "reviewRequired": False,
                "primaryPlan": {"insurer": "mock-primary"},
                "secondaryPlan": {"insurer": "mock-secondary"},
            },
        }

        updates = letter_node(state)

        self.assertEqual(updates["letter_drafts"], response)
        self.assertTrue(updates["manual_review_required"])
        self.assertTrue(any("providerName" in item for item in updates["warnings"]))
        mock_client.generate_letters.assert_called_once_with(CLAIM_ID)

    @patch("graph.client")
    def test_letter_node_preserves_manual_review_payer_drafts(self, mock_client):
        response = {
            "claimId": CLAIM_ID,
            "draftStatus": "DRAFT_NEEDS_INFORMATION",
            "readyForSubmission": False,
            "missingRequiredFields": ["claimReview", "clinicalJustification"],
            "documents": [
                {
                    "filename": "synthetic_primary_draft.txt",
                    "insurer": "mock-primary",
                    "payerRole": "Primary",
                    "status": "DRAFT_NEEDS_INFORMATION",
                    "missingRequiredFields": ["claimReview"],
                    "content": (
                        "PRE-AUTHORIZATION REQUEST - DRAFT\n"
                        "Authorization status: pending; not approved.\n"
                        "Claim review status: MANUAL REVIEW REQUIRED."
                    ),
                },
                {
                    "filename": "synthetic_secondary_draft.txt",
                    "insurer": "mock-secondary",
                    "payerRole": "Secondary",
                    "status": "DRAFT_NEEDS_INFORMATION",
                    "missingRequiredFields": ["primaryInsurerAdjudication"],
                    "content": (
                        "Primary insurer: mock-primary\n"
                        "Primary insurer adjudication: PENDING."
                    ),
                },
            ],
        }
        mock_client.generate_letters.return_value = response
        state = {
            "patient_id": PATIENT_ID,
            "claim_id": CLAIM_ID,
            "claim_result": claim_response(),
            "cob": {
                "reviewRequired": False,
                "primaryPlan": {"insurer": "mock-primary"},
                "secondaryPlan": {"insurer": "mock-secondary"},
            },
        }

        updates = letter_node(state)

        self.assertEqual(updates["letter_drafts"], response)
        self.assertEqual(updates["letter_drafts"]["documents"][0]["payerRole"], "Primary")
        self.assertEqual(updates["letter_drafts"]["documents"][1]["payerRole"], "Secondary")
        self.assertIn("MANUAL REVIEW REQUIRED", updates["letter_drafts"]["documents"][0]["content"])
        self.assertIn("PENDING", updates["letter_drafts"]["documents"][1]["content"])
        self.assertTrue(updates["manual_review_required"])
        self.assertFalse(updates["letter_drafts"]["readyForSubmission"])
        mock_client.generate_letters.assert_called_once_with(CLAIM_ID)

    def test_missing_patient_id_is_rejected_without_backend_calls(self):
        with patch("graph.client") as mock_client:
            final = build_graph().invoke(
                {"claim_request": {"patientId": " "}}
            )["final_result"]

        self.assertIn("input", final["errors"])
        mock_client.get_policies.assert_not_called()
        mock_client.get_cob.assert_not_called()

    @patch("graph.build_claim_requests.build")
    @patch("graph.multimodal_check.run")
    @patch("graph.client")
    def test_multimodal_extract_fail_routes_to_finalize_with_error(
        self, mock_client, mock_mc_run, mock_bcr_build
    ):
        mock_mc_run.return_value = {
            "checks": [
                {"check": "invoice: line items = total", "status": "FAIL", "detail": "mismatch"}
            ]
        }

        final = build_graph().invoke({"patient_id": "PRIYA-SEN"})["final_result"]

        self.assertIn("multimodal_extract", final["errors"])
        self.assertTrue(final["manual_review_required"])
        mock_bcr_build.assert_not_called()
        mock_client.get_policies.assert_not_called()

    @patch("graph.build_claim_requests.build")
    @patch("graph.multimodal_check.run")
    @patch("graph.client")
    def test_multimodal_extract_selects_matching_claim_request(
        self, mock_client, mock_mc_run, mock_bcr_build
    ):
        mock_mc_run.return_value = {
            "checks": [{"check": "ok", "status": "PASS", "detail": ""}]
        }
        priya_req = {**claim_request(), "patientId": "PRIYA-SEN"}
        aarav_req = {**claim_request(), "patientId": "AARAV-SEN"}
        mock_bcr_build.return_value = {
            "CLM-PRIYA-PT": priya_req,
            "CLM-AARAV-ACL": aarav_req,
        }
        mock_client.get_policies.return_value = {
            "patientId": "PRIYA-SEN",
            "policies": [
                {"policyId": "POL-A-PRIYA", "insurer": "Insurer1", "memberRole": "SUBSCRIBER"},
                {"policyId": "POL-B-PRIYA", "insurer": "Insurer2", "memberRole": "DEPENDENT"},
            ],
        }
        mock_client.get_cob.return_value = {
            "patientId": "PRIYA-SEN",
            "primaryPlan": None,
            "secondaryPlan": None,
            "reason": "test",
            "warnings": [],
            "reviewRequired": True,
        }
        mock_client.analyze_claim.return_value = {
            **claim_response(),
            "patientId": "PRIYA-SEN",
        }
        mock_client.get_claim_result.return_value = {
            **claim_response(),
            "patientId": "PRIYA-SEN",
        }

        final = build_graph().invoke({"claim_id": "CLM-PRIYA-PT"})["final_result"]

        self.assertEqual(final["patient_id"], "PRIYA-SEN")
        self.assertEqual(final["errors"], {})
        mock_client.analyze_claim.assert_called_once_with(priya_req)


if __name__ == "__main__":
    unittest.main()
