import io
import json
import re
import unittest
from contextlib import nullcontext
from decimal import Decimal
from pathlib import Path
from unittest.mock import patch

from PIL import Image

import app
import graph
from document_extraction import build_ingestion_report, extract_document


FIXTURE_DIRECTORY = Path(__file__).parent / "fixtures" / "synthetic"
PATIENT_IDS = {
    "aarav": "APP-GENERATED-PATIENT-AARAV",
    "priya": "APP-GENERATED-PATIENT-PRIYA",
}


def synthetic_pdf(lines):
    def escape_pdf_text(text):
        return text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")

    commands = ["BT", "/F1 12 Tf", "20 270 Td"]
    for index, line in enumerate(lines):
        if index:
            commands.append("0 -18 Td")
        commands.append(f"({escape_pdf_text(line)}) Tj")
    commands.append("ET")
    stream = "\n".join(commands).encode("ascii")
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        (
            b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 300] "
            b"/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>"
        ),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        (
            f"<< /Length {len(stream)} >>\nstream\n".encode("ascii")
            + stream
            + b"\nendstream"
        ),
    ]
    document = bytearray(b"%PDF-1.4\n")
    offsets = [0]
    for index, body in enumerate(objects, start=1):
        offsets.append(len(document))
        document.extend(f"{index} 0 obj\n".encode("ascii"))
        document.extend(body)
        document.extend(b"\nendobj\n")
    xref_offset = len(document)
    document.extend(f"xref\n0 {len(offsets)}\n".encode("ascii"))
    document.extend(b"0000000000 65535 f \n")
    for offset in offsets[1:]:
        document.extend(f"{offset:010d} 00000 n \n".encode("ascii"))
    document.extend(
        (
            f"trailer\n<< /Size {len(offsets)} /Root 1 0 R >>\n"
            f"startxref\n{xref_offset}\n%%EOF\n"
        ).encode("ascii")
    )
    return bytes(document)


def synthetic_image(image_format):
    output = io.BytesIO()
    Image.new("RGB", (8, 8), "white").save(output, format=image_format)
    return output.getvalue()


def synthetic_ocr_data(text):
    words = []
    line_numbers = []
    for line_number, line in enumerate(text.splitlines(), start=1):
        for word in line.split():
            words.append(word)
            line_numbers.append(str(line_number))
    return {
        "text": words,
        "conf": ["92"] * len(words),
        "block_num": ["1"] * len(words),
        "par_num": ["1"] * len(words),
        "line_num": line_numbers,
    }


def parse_amount(value):
    match = re.search(r"[\d,]+(?:\.\d{1,2})?", value)
    if not match:
        raise AssertionError(f"No amount in synthetic fixture field: {value}")
    return Decimal(match.group(0).replace(",", ""))


class _StreamlitBlock:
    def __init__(self, recorder):
        self.recorder = recorder

    def __enter__(self):
        return self

    def __exit__(self, exception_type, exception, traceback):
        return False

    def metric(self, *args, **kwargs):
        self.recorder.record("metric", *args, **kwargs)


class _StreamlitRecorder:
    def __init__(self, checkbox_answers=()):
        self.calls = []
        self.session_state = {}
        self.checkbox_answers = iter(checkbox_answers)

    def record(self, name, *args, **kwargs):
        self.calls.append((name, args, kwargs))

    def __getattr__(self, name):
        def record_call(*args, **kwargs):
            self.record(name, *args, **kwargs)

        return record_call

    def checkbox(self, *args, **kwargs):
        self.record("checkbox", *args, **kwargs)
        return next(self.checkbox_answers, False)

    def tabs(self, labels):
        return [_StreamlitBlock(self) for _ in labels]

    def columns(self, count):
        return [_StreamlitBlock(self) for _ in range(count)]

    def expander(self, *args, **kwargs):
        self.record("expander", *args, **kwargs)
        return nullcontext()


class AcceptanceWorkflowTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fixture_text = {
            path.stem: path.read_text(encoding="utf-8")
            for path in FIXTURE_DIRECTORY.glob("SYNTHETIC_*.txt")
        }

    def ingest_fixtures(self):
        mri_text = self.fixture_text["SYNTHETIC_aarav_mri_report"]
        estimate_text = self.fixture_text["SYNTHETIC_aarav_surgeon_estimate"]
        invoice_text = self.fixture_text["SYNTHETIC_priya_pt_invoice"]
        query_text = self.fixture_text["SYNTHETIC_user_query"]
        with patch(
            "document_extraction.pytesseract.image_to_data",
            side_effect=[
                synthetic_ocr_data(estimate_text),
                synthetic_ocr_data(invoice_text),
            ],
        ):
            extractions = {
                "aarav_mri_report": extract_document(
                    "aarav_mri_report",
                    "SYNTHETIC_aarav_mri_report.pdf",
                    synthetic_pdf(mri_text.splitlines()),
                ),
                "surgeon_estimate": extract_document(
                    "surgeon_estimate",
                    "SYNTHETIC_aarav_surgeon_estimate.jpg",
                    synthetic_image("JPEG"),
                ),
                "priya_pt_invoice": extract_document(
                    "priya_pt_invoice",
                    "SYNTHETIC_priya_pt_invoice.png",
                    synthetic_image("PNG"),
                ),
                "user_query": extract_document(
                    "user_query",
                    "SYNTHETIC_user_query.txt",
                    query_text.encode("utf-8"),
                ),
            }
        return extractions

    def test_synthetic_documents_extract_candidates_and_gate_on_review(self):
        extractions = self.ingest_fixtures()
        report = build_ingestion_report(extractions)
        self.assertEqual(report["missing_files"], [])
        self.assertEqual(report["errors"], [])
        self.assertTrue(all(
            document["source"]["filename"].startswith("SYNTHETIC_")
            for document in report["documents"]
        ))

        mri = extractions["aarav_mri_report"]
        self.assertIn("complete tear", mri["extracted_fields"]["diagnosis"][0].lower())
        self.assertIn("medial meniscus tear", mri["extracted_fields"]["diagnosis"][0].lower())
        self.assertEqual(mri["missing_fields"], ["document_date"])

        estimate = extractions["surgeon_estimate"]
        self.assertEqual(estimate["extracted_fields"]["procedure_codes"], ["29888", "29881"])
        item_amounts = [
            parse_amount(value)
            for value in estimate["extracted_fields"]["amounts"][:2]
        ]
        self.assertEqual(sum(item_amounts), Decimal("450000"))

        invoice = extractions["priya_pt_invoice"]
        self.assertEqual(invoice["extracted_fields"]["procedure_codes"], [])
        self.assertIn("procedure_codes", invoice["missing_fields"])
        self.assertEqual(
            parse_amount(invoice["extracted_fields"]["total_amount"][0]),
            Decimal("30000"),
        )
        self.assertEqual(
            extractions["user_query"]["extracted_fields"]["query_text"],
            [self.fixture_text["SYNTHETIC_user_query"]],
        )
        json.dumps(report)

        stored_documents = {
            key: {
                "filename": extraction["source"]["filename"],
                "content_type": "application/octet-stream",
                "content": b"synthetic-only",
                "content_hash": f"synthetic-{key}",
            }
            for key, extraction in extractions.items()
        }
        recorder = _StreamlitRecorder([False] * 4)
        recorder.session_state = {
            "uploaded_document_content": stored_documents,
            "document_extractions": extractions,
        }
        with patch.object(app, "st", recorder):
            review_errors = app._render_document_extraction_reviews()
        self.assertEqual(len(review_errors), 4)
        self.assertTrue(all("Review and confirm" in error for error in review_errors))

        reviewed_recorder = _StreamlitRecorder([True] * 4)
        reviewed_recorder.session_state = recorder.session_state
        with patch.object(app, "st", reviewed_recorder):
            self.assertEqual(app._render_document_extraction_reviews(), [])

    def test_form_accepts_verified_surgery_lines_and_blocks_unverified_pt_codes(self):
        extractions = self.ingest_fixtures()
        estimate = extractions["surgeon_estimate"]["extracted_fields"]
        codes = estimate["procedure_codes"]
        line_amounts = estimate["amounts"][:2]
        amounts = [parse_amount(value) for value in line_amounts]
        assert sum(amounts) == Decimal("450000")
        aarav_form = {
            "patient_id": PATIENT_IDS["aarav"],
            "patient_name": "Aarav Sen",
            "patient_name_verified": True,
            "claim_type": "SURGERY_PREAUTHORIZATION",
            "diagnosis": extractions["aarav_mri_report"]["extracted_fields"]["diagnosis"][0],
            "diagnosis_verified": True,
            "service_date": estimate["planned_service_date"][0],
            "claim_amount": "450000",
            "requested_amount": "450000",
            "procedures": [
                {
                    "procedure_code": code,
                    "description": f"Synthetic fixture line for CPT {code}",
                    "amount": str(amount),
                    "medical_code_verified": True,
                }
                for code, amount in zip(codes, amounts)
            ],
            "provider_info": {},
            "supporting_documents": [
                "SYNTHETIC_aarav_mri_report.pdf",
                "SYNTHETIC_aarav_surgeon_estimate.jpg",
            ],
            "supporting_documents_verified": True,
        }
        aarav_request = app.build_claim_request(aarav_form)
        self.assertEqual(
            app.validate_claim_request(
                aarav_request,
                service_date_verified=True,
            ),
            [],
        )
        self.assertEqual(
            sum(Decimal(str(item["amount"])) for item in aarav_request["procedures"]),
            Decimal("450000"),
        )

        invoice = extractions["priya_pt_invoice"]["extracted_fields"]
        priya_form = {
            "patient_id": PATIENT_IDS["priya"],
            "patient_name": "Priya Sen",
            "patient_name_verified": True,
            "claim_type": "PHYSICAL_THERAPY",
            "diagnosis": "Chronic back pain",
            "diagnosis_verified": False,
            "service_date": invoice["service_date"][0],
            "claim_amount": "30000",
            "requested_amount": "",
            "procedures": [
                {
                    "procedure_code": "UNVERIFIED-PT-CODE",
                    "description": "Unallocated synthetic invoice total",
                    "amount": "30000",
                    "medical_code_verified": False,
                }
            ],
            "provider_info": {},
            "supporting_documents": ["SYNTHETIC_priya_pt_invoice.png"],
            "supporting_documents_verified": False,
        }
        priya_request = app.build_claim_request(priya_form)
        priya_errors = app.validate_claim_request(
            priya_request,
            service_date_verified=True,
            require_verified_documents=True,
        )
        self.assertTrue(any("Verify procedure 1 code" in error for error in priya_errors))
        self.assertTrue(any("Verify the supporting document" in error for error in priya_errors))
        self.assertEqual(Decimal(str(priya_request["claimAmount"])), Decimal("30000"))

    def test_langgraph_preserves_claim_ids_and_mock_payer_order_for_both_scenarios(self):
        scenarios = (
            (
                "aarav",
                self._minimal_request("aarav", "SURGERY_PREAUTHORIZATION", 450000),
                "Insurer2",
                "Insurer1",
                "CLM-SYNTHETIC-AARAV",
            ),
            (
                "priya",
                self._minimal_request("priya", "PHYSICAL_THERAPY", 30000),
                "Insurer1",
                "Insurer2",
                "CLM-SYNTHETIC-PRIYA",
            ),
        )
        with patch.object(graph, "client") as client:
            for key, request, primary, secondary, claim_id in scenarios:
                policy_response = {
                    "patientId": request["patientId"],
                    "policies": [
                        {"policyId": f"POL-A-{key.upper()}", "insurer": "Insurer1"},
                        {"policyId": f"POL-B-{key.upper()}", "insurer": "Insurer2"},
                    ],
                }
                cob_response = {
                    "patientId": request["patientId"],
                    "primaryPlan": {"insurer": primary},
                    "secondaryPlan": {"insurer": secondary},
                    "reason": "Synthetic configured COB response.",
                    "warnings": [],
                    "reviewRequired": False,
                }
                claim_response = {
                    "claimId": claim_id,
                    "patientId": request["patientId"],
                    "status": "REVIEW_REQUIRED",
                    "reviewRequired": True,
                    "primaryInsurer": primary,
                    "secondaryInsurer": secondary,
                    "billedAmount": request["claimAmount"],
                    "primaryPayment": None,
                    "secondaryPayment": None,
                    "patientResponsibility": None,
                    "explanations": ["Synthetic manual-review fixture."],
                }
                draft_response = {
                    "claimId": claim_id,
                    "draftStatus": "DRAFT_NEEDS_INFORMATION",
                    "readyForSubmission": False,
                    "missingRequiredFields": ["clinicalJustification"],
                    "documents": [
                        {
                            "filename": f"{claim_id}_{primary}_draft.txt",
                            "insurer": primary,
                            "payerRole": "Primary",
                            "status": "DRAFT_NEEDS_INFORMATION",
                            "missingRequiredFields": ["clinicalJustification"],
                            "content": "SYNTHETIC DRAFT - MANUAL REVIEW REQUIRED.",
                        },
                        {
                            "filename": f"{claim_id}_{secondary}_draft.txt",
                            "insurer": secondary,
                            "payerRole": "Secondary",
                            "status": "DRAFT_NEEDS_INFORMATION",
                            "missingRequiredFields": ["primaryInsurerAdjudication"],
                            "content": "SYNTHETIC SECONDARY DRAFT - PRIMARY DECISION PENDING.",
                        },
                    ],
                }
                client.get_policies.return_value = policy_response
                client.get_cob.return_value = cob_response
                client.analyze_claim.return_value = claim_response
                client.get_claim_result.return_value = claim_response
                client.generate_letters.return_value = draft_response

                final = graph.build_graph().invoke(
                    {"claim_request": request}
                )["final_result"]

                self.assertEqual(final["claim_id"], claim_id)
                self.assertEqual(final["cob_findings"]["primaryPlan"]["insurer"], primary)
                self.assertEqual(final["cob_findings"]["secondaryPlan"]["insurer"], secondary)
                self.assertEqual(final["claim_result"], claim_response)
                self.assertEqual(final["letter_drafts"], draft_response)
                self.assertTrue(final["manual_review_required"])
                self.assertFalse(final["letter_generation_skipped"])
                self.assertTrue(client.generate_letters.called)
                self.assertEqual(client.generate_letters.call_args.args[0], claim_id)

                client.reset_mock()

    def test_streamlit_result_view_shows_review_unknown_amounts_and_drafts(self):
        request = self._minimal_request("aarav", "SURGERY_PREAUTHORIZATION", 450000)
        draft = {
            "claimId": "CLM-SYNTHETIC-AARAV",
            "draftStatus": "DRAFT_NEEDS_INFORMATION",
            "readyForSubmission": False,
            "missingRequiredFields": ["procedureCodes", "clinicalJustification"],
            "documents": [
                {
                    "filename": "SYNTHETIC_primary.txt",
                    "insurer": "Insurer2",
                    "payerRole": "Primary",
                    "status": "DRAFT_NEEDS_INFORMATION",
                    "missingRequiredFields": ["procedureCodes"],
                    "content": "SYNTHETIC DRAFT: PRE-AUTHORIZATION PENDING.",
                },
                {
                    "filename": "SYNTHETIC_secondary.txt",
                    "insurer": "Insurer1",
                    "payerRole": "Secondary",
                    "status": "DRAFT_NEEDS_INFORMATION",
                    "missingRequiredFields": ["primaryInsurerAdjudication"],
                    "content": "SYNTHETIC DRAFT: PRIMARY DECISION PENDING.",
                },
            ],
        }
        bundle = {
            "scenario_key": "aarav_surgery",
            "claim_request": request,
            "result": {
                "manual_review_required": True,
                "policy_information": {"policies": []},
                "cob_findings": {
                    "reviewRequired": False,
                    "primaryPlan": {"insurer": "Insurer2"},
                    "secondaryPlan": {"insurer": "Insurer1"},
                    "reason": "Synthetic mock order.",
                },
                "claim_analysis": {"claimId": "CLM-SYNTHETIC-AARAV"},
                "claim_id": "CLM-SYNTHETIC-AARAV",
                "claim_result": {
                    "claimId": "CLM-SYNTHETIC-AARAV",
                    "status": "REVIEW_REQUIRED",
                },
                "financial_calculations": {
                    "billedAmount": 450000,
                    "primaryPayment": None,
                    "secondaryPayment": None,
                    "patientResponsibility": None,
                },
                "letter_drafts": draft,
                "letter_generation_skipped": False,
                "warnings": ["SYNTHETIC manual review fixture."],
                "errors": {},
            },
        }
        recorder = _StreamlitRecorder()

        with patch.object(app, "st", recorder):
            app._render_results(bundle)

        calls_by_name = {}
        for name, args, kwargs in recorder.calls:
            calls_by_name.setdefault(name, []).append((args, kwargs))
        self.assertTrue(any(
            "Manual review is required" in args[0]
            for args, _ in calls_by_name["error"]
        ))
        self.assertTrue(any(
            args[0] == "Patient responsibility"
            and args[1] == app.UNKNOWN_VALUE
            for args, _ in calls_by_name["metric"]
        ))
        self.assertTrue(any(
            "not ready for submission" in args[0].lower()
            for args, _ in calls_by_name["warning"]
        ))
        self.assertTrue(any(
            "SYNTHETIC DRAFT: PRE-AUTHORIZATION PENDING." in args[0]
            for args, _ in calls_by_name["text"]
        ))
        self.assertTrue(any(
            "No backend payment components" in args[0]
            for args, _ in calls_by_name["info"]
        ))

    @staticmethod
    def _minimal_request(patient_key, claim_type, amount):
        return {
            "patientId": PATIENT_IDS[patient_key],
            "patientName": "Synthetic patient",
            "patientNameVerified": False,
            "claimType": claim_type,
            "diagnosis": "Synthetic diagnosis not verified",
            "diagnosisVerified": False,
            "serviceDate": "2026-06-01",
            "claimAmount": amount,
            "procedures": [
                {
                    "procedureCode": "UNVERIFIED-SYNTHETIC-CODE",
                    "description": "Synthetic unverified placeholder",
                    "medicalCodeVerified": False,
                    "amount": amount,
                }
            ],
            "supportingDocuments": [],
            "supportingDocumentsVerified": False,
        }


if __name__ == "__main__":
    unittest.main()
