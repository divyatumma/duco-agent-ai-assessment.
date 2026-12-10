import unittest

from app import build_claim_request, format_money, validate_claim_request


def valid_form_values():
    return {
        "patient_id": "TEST-PATIENT",
        "patient_name": "Test Patient",
        "patient_name_verified": False,
        "claim_type": "Test",
        "diagnosis": "Test diagnosis",
        "diagnosis_verified": False,
        "service_date": "2026-01-15",
        "claim_amount": "300",
        "requested_amount": "",
        "procedures": [
            {
                "procedure_code": "TEST-CODE",
                "description": "Test procedure",
                "amount": "300",
                "medical_code_verified": False,
            }
        ],
        "provider_info": {},
        "supporting_documents": [],
        "supporting_documents_verified": False,
    }


class AppHelperTests(unittest.TestCase):
    def test_build_claim_request_uses_backend_field_names(self):
        request = build_claim_request(valid_form_values())

        self.assertEqual(request["patientId"], "TEST-PATIENT")
        self.assertEqual(request["serviceDate"], "2026-01-15")
        self.assertEqual(request["claimAmount"], 300)
        self.assertEqual(
            request["procedures"],
            [
                {
                    "procedureCode": "TEST-CODE",
                    "description": "Test procedure",
                    "medicalCodeVerified": False,
                    "amount": 300,
                }
            ],
        )
        self.assertNotIn("providerInfo", request)

    def test_validate_rejects_missing_service_date_and_mismatched_total(self):
        values = valid_form_values()
        values["service_date"] = ""
        values["procedures"][0]["amount"] = "250"

        errors = validate_claim_request(build_claim_request(values))

        self.assertTrue(any("Service date is required" in error for error in errors))
        self.assertTrue(any("add up exactly" in error for error in errors))

    def test_validate_rejects_noncanonical_iso_date(self):
        values = valid_form_values()
        values["service_date"] = "20260115"

        errors = validate_claim_request(
            build_claim_request(values),
            service_date_verified=True,
        )

        self.assertTrue(any("YYYY-MM-DD" in error for error in errors))

    def test_validate_rejects_unverified_procedure_code(self):
        values = valid_form_values()

        errors = validate_claim_request(
            build_claim_request(values),
            service_date_verified=True,
        )

        self.assertTrue(any("Verify procedure 1 code" in error for error in errors))

    def test_validate_requires_service_date_confirmation(self):
        values = valid_form_values()

        errors = validate_claim_request(
            build_claim_request(values),
            service_date_verified=False,
        )

        self.assertTrue(any("Verify the service date" in error for error in errors))

    def test_pt_submission_requires_verified_source_document(self):
        values = valid_form_values()
        values["procedures"][0]["medical_code_verified"] = True

        errors = validate_claim_request(
            build_claim_request(values),
            service_date_verified=True,
            require_verified_documents=True,
        )

        self.assertTrue(any("Upload the source document" in error for error in errors))
        self.assertTrue(any("Verify the supporting document" in error for error in errors))

    def test_format_money_marks_unknown_values_for_verification(self):
        self.assertEqual(
            format_money(None),
            "Not available — verification required",
        )
        self.assertEqual(format_money(30000), "₹30,000.00")


if __name__ == "__main__":
    unittest.main()
