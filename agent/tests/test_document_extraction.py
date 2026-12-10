import io
import json
import unittest
from unittest.mock import patch

from PIL import Image
import pytesseract

from document_extraction import (
    DocumentExtractionError,
    build_ingestion_report,
    extract_document,
)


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


def synthetic_png():
    output = io.BytesIO()
    Image.new("RGB", (4, 4), "white").save(output, format="PNG")
    return output.getvalue()


def synthetic_ocr_data():
    lines = (
        ("Patient", "Name:", "Synthetic", "Patient"),
        ("Service", "Date:", "2026-03-04"),
        ("CPT", "97161"),
        ("INR", "10,000"),
        ("Total:", "INR", "30,000"),
    )
    words = []
    block_numbers = []
    paragraph_numbers = []
    line_numbers = []
    for line_number, line in enumerate(lines, start=1):
        for word in line:
            words.append(word)
            block_numbers.append("1")
            paragraph_numbers.append("1")
            line_numbers.append(str(line_number))
    return {
        "text": words,
        "conf": ["90"] * len(words),
        "block_num": block_numbers,
        "par_num": paragraph_numbers,
        "line_num": line_numbers,
    }


class DocumentExtractionTests(unittest.TestCase):
    def test_extracts_labeled_fields_from_synthetic_pdf(self):
        content = synthetic_pdf(
            [
                "Patient Name: Synthetic Patient",
                "Diagnosis: Synthetic test finding",
                "Report Date: 2026-01-02",
            ]
        )

        result = extract_document(
            "aarav_mri_report",
            "synthetic_mri_report.pdf",
            content,
        )

        self.assertEqual(result["method"], "PDF text")
        self.assertEqual(result["status"], "extracted")
        self.assertEqual(
            result["source"],
            {
                "document_key": "aarav_mri_report",
                "filename": "synthetic_mri_report.pdf",
                "format": "pdf",
            },
        )
        self.assertIn(
            "Synthetic test finding",
            result["extracted_fields"]["diagnosis"][0],
        )
        self.assertEqual(
            result["extracted_fields"]["patient_name"],
            ["Synthetic Patient"],
        )
        self.assertEqual(result["missing_fields"], [])
        self.assertIsNone(result["confidence"]["value"])
        json.dumps(result)

    def test_ocr_returns_literal_candidates_and_average_confidence(self):
        with patch(
            "document_extraction.pytesseract.image_to_data",
            return_value=synthetic_ocr_data(),
        ):
            result = extract_document(
                "priya_pt_invoice",
                "synthetic_invoice.png",
                synthetic_png(),
            )

        self.assertEqual(result["method"], "OCR")
        self.assertEqual(
            result["extracted_fields"]["patient_name"],
            ["Synthetic Patient"],
        )
        self.assertEqual(
            result["extracted_fields"]["service_date"],
            ["2026-03-04"],
        )
        self.assertEqual(
            result["extracted_fields"]["procedure_codes"],
            ["97161"],
        )
        self.assertEqual(
            result["extracted_fields"]["total_amount"],
            ["Total: INR 30,000"],
        )
        self.assertEqual(result["confidence"]["value"], 90.0)
        self.assertEqual(result["missing_fields"], [])
        self.assertIn("Synthetic Patient", result["text"])

    def test_ingestion_report_identifies_all_missing_files(self):
        report = build_ingestion_report({})

        self.assertEqual(
            report["missing_files"],
            [
                "priya_pt_invoice.png",
                "aarav_mri_report.pdf",
                "surgeon_estimate.jpg",
                "user_query.txt",
            ],
        )
        self.assertEqual(
            [document["status"] for document in report["documents"]],
            ["missing"] * 4,
        )
        self.assertTrue(
            all(document["missing_fields"] == ["file"] for document in report["documents"])
        )
        json.dumps(report)

    def test_reports_missing_tesseract_without_silent_fallback(self):
        with patch(
            "document_extraction.pytesseract.image_to_data",
            side_effect=pytesseract.TesseractNotFoundError(),
        ):
            with self.assertRaisesRegex(DocumentExtractionError, "Install Tesseract"):
                extract_document(
                    "surgeon_estimate",
                    "synthetic_estimate.jpg",
                    synthetic_png(),
                )

    def test_reads_synthetic_plain_text_without_interpreting_it(self):
        content = "Synthetic request text — no extracted claim values.".encode("utf-8")

        result = extract_document("user_query", "synthetic_query.txt", content)

        self.assertEqual(result["method"], "Plain text")
        self.assertEqual(result["text"], content.decode("utf-8"))
        self.assertEqual(
            result["extracted_fields"]["query_text"],
            [result["text"]],
        )
        self.assertEqual(result["missing_fields"], [])

    def test_rejects_invalid_utf8_and_unexpected_file_types(self):
        with self.assertRaisesRegex(DocumentExtractionError, "valid UTF-8"):
            extract_document("user_query", "synthetic_query.txt", b"\xff")
        with self.assertRaisesRegex(DocumentExtractionError, "unsupported extension"):
            extract_document("aarav_mri_report", "synthetic_mri.png", synthetic_png())


if __name__ == "__main__":
    unittest.main()
