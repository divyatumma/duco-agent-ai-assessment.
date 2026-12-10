import os
import re
from io import BytesIO
from pathlib import Path
from collections.abc import Mapping
from typing import Any

from PIL import Image, UnidentifiedImageError
from pypdf import PdfReader
from pypdf.errors import PdfReadError
import pytesseract
from pytesseract import Output


class DocumentExtractionError(ValueError):
    """A document could not be read or processed safely."""


_FIELD_PATTERNS = {
    "patient_name": re.compile(
        r"(?im)^\s*(?:patient|member)\s+name\s*[:#-]\s*(.+?)\s*$"
    ),
    "service_date": re.compile(
        r"(?im)^\s*(?:date of service|service date|dos)\s*[:#-]\s*(.+?)\s*$"
    ),
    "planned_service_date": re.compile(
        r"(?im)^\s*(?:planned surgery date|surgery date|scheduled date)"
        r"\s*[:#-]\s*(.+?)\s*$"
    ),
    "document_date": re.compile(
        r"(?im)^\s*(?:report date|date of report|study date|document date)"
        r"\s*[:#-]\s*(.+?)\s*$"
    ),
    "diagnosis": re.compile(
        r"(?im)^\s*(?:diagnosis|impression)\s*[:#-]\s*(.+?)\s*$"
    ),
    "procedure_codes": re.compile(
        r"\b(?:CPT(?:\s+code)?|procedure\s+code)\s*[:#-]?\s*(\d{5})\b",
        re.IGNORECASE,
    ),
    "amounts": re.compile(
        r"(?:₹\s*|INR\s+|Rs\.?\s*)([\d,]+(?:\.\d{1,2})?)",
        re.IGNORECASE,
    ),
    "total_amount": re.compile(
        r"\b(?:grand\s+total|total(?:\s+amount|\s+charges|\s+bill)?|"
        r"invoice\s+total|estimated\s+total)\s*[:=-]?\s*"
        r"(?:(?:₹|INR|Rs\.?)\s*)?[\d,]+(?:\.\d{1,2})?",
        re.IGNORECASE,
    ),
}

_EXPECTED_FIELDS = {
    "aarav_mri_report": ("patient_name", "diagnosis", "document_date"),
    "priya_pt_invoice": (
        "patient_name",
        "service_date",
        "procedure_codes",
        "amounts",
        "total_amount",
    ),
    "surgeon_estimate": (
        "patient_name",
        "planned_service_date",
        "procedure_codes",
        "amounts",
    ),
}

_EXPECTED_DOCUMENTS = {
    "priya_pt_invoice": "priya_pt_invoice.png",
    "aarav_mri_report": "aarav_mri_report.pdf",
    "surgeon_estimate": "surgeon_estimate.jpg",
    "user_query": "user_query.txt",
}


def extract_document(
    document_key: str,
    filename: str,
    content: bytes,
) -> dict[str, Any]:
    """Extract literal text and explicitly labeled candidate fields from an upload."""
    suffix = Path(filename).suffix.lower()

    if document_key == "aarav_mri_report":
        _require_extension(suffix, {".pdf"}, filename)
        text = _extract_pdf_text(content)
        method = "PDF text"
        confidence = None
    elif document_key in {"priya_pt_invoice", "surgeon_estimate"}:
        allowed = {".png"} if document_key == "priya_pt_invoice" else {".jpg", ".jpeg"}
        _require_extension(suffix, allowed, filename)
        text, confidence = _extract_image_text(content)
        method = "OCR"
    elif document_key == "user_query":
        _require_extension(suffix, {".txt"}, filename)
        try:
            text = content.decode("utf-8-sig")
        except UnicodeDecodeError as exc:
            raise DocumentExtractionError(
                f"{filename} is not valid UTF-8 text."
            ) from exc
        method = "Plain text"
        confidence = None
    else:
        raise DocumentExtractionError(
            f"Unsupported document category: {document_key}."
        )

    fields = _extract_labeled_fields(text)
    if document_key == "user_query":
        fields["query_text"] = [text] if text.strip() else []
        missing_fields = [] if text.strip() else ["query_text"]
    else:
        missing_fields = [
            field
            for field in _EXPECTED_FIELDS[document_key]
            if not fields.get(field)
        ]

    confidence_method = (
        "tesseract_mean_word_confidence"
        if method == "OCR"
        else "not_available"
    )
    return {
        "source": {
            "document_key": document_key,
            "filename": filename,
            "format": suffix.lstrip("."),
        },
        "status": "extracted",
        "method": method,
        "text": text,
        "extracted_fields": fields,
        "confidence": {
            "method": confidence_method,
            "value": confidence,
        },
        "missing_fields": missing_fields,
    }


def missing_document_result(document_key: str) -> dict[str, Any]:
    """Return a structured record when an expected upload is absent."""
    filename = _EXPECTED_DOCUMENTS[document_key]
    return {
        "source": {
            "document_key": document_key,
            "filename": filename,
            "format": Path(filename).suffix.lstrip("."),
        },
        "status": "missing",
        "method": None,
        "text": "",
        "extracted_fields": {},
        "confidence": {"method": "not_available", "value": None},
        "missing_fields": ["file"],
    }


def document_error_result(
    document_key: str,
    filename: str,
    message: str,
) -> dict[str, Any]:
    return {
        "source": {
            "document_key": document_key,
            "filename": filename,
            "format": Path(filename).suffix.lstrip("."),
        },
        "status": "error",
        "method": None,
        "text": "",
        "extracted_fields": {},
        "confidence": {"method": "not_available", "value": None},
        "missing_fields": ["extraction"],
        "error": message,
    }


def build_ingestion_report(
    extractions: Mapping[str, Mapping[str, Any]],
) -> dict[str, Any]:
    """Return a JSON-ready status report for all four expected mock documents."""
    documents = []
    missing_files = []
    errors = []
    for document_key in _EXPECTED_DOCUMENTS:
        extraction = extractions.get(document_key)
        if extraction is None:
            record = missing_document_result(document_key)
        else:
            record = {
                key: value
                for key, value in extraction.items()
                if key != "content_hash"
            }
        documents.append(record)
        if record["status"] == "missing":
            missing_files.append(record["source"]["filename"])
        elif record["status"] == "error":
            errors.append(
                {
                    "source": record["source"],
                    "message": record.get("error", "Document extraction failed."),
                }
            )

    return {
        "documents": documents,
        "missing_files": missing_files,
        "errors": errors,
    }


def _require_extension(suffix: str, allowed: set[str], filename: str) -> None:
    if suffix not in allowed:
        expected = ", ".join(sorted(allowed))
        raise DocumentExtractionError(
            f"{filename} has an unsupported extension; expected {expected}."
        )


def _extract_pdf_text(content: bytes) -> str:
    try:
        reader = PdfReader(BytesIO(content))
        if reader.is_encrypted:
            raise DocumentExtractionError("Encrypted PDFs cannot be extracted.")
        return "\n".join(page.extract_text() or "" for page in reader.pages).strip()
    except DocumentExtractionError:
        raise
    except (PdfReadError, OSError, ValueError, EOFError) as exc:
        raise DocumentExtractionError("The PDF could not be read.") from exc


def _extract_image_text(content: bytes) -> tuple[str, float | None]:
    configured_command = os.environ.get("TESSERACT_CMD")
    if configured_command:
        pytesseract.pytesseract.tesseract_cmd = configured_command

    try:
        with Image.open(BytesIO(content)) as image:
            image.load()
            data = pytesseract.image_to_data(image, output_type=Output.DICT)
    except pytesseract.TesseractNotFoundError as exc:
        raise DocumentExtractionError(
            "Tesseract OCR was not found. Install Tesseract and add it to PATH, "
            "or set the TESSERACT_CMD environment variable."
        ) from exc
    except pytesseract.TesseractError as exc:
        raise DocumentExtractionError(f"Tesseract OCR failed: {exc}") from exc
    except (UnidentifiedImageError, OSError) as exc:
        raise DocumentExtractionError("The image could not be opened.") from exc

    line_parts: dict[tuple[str, str, str], list[str]] = {}
    confidences = []
    words = data.get("text", [])
    for index, word in enumerate(words):
        token = str(word).strip()
        if not token:
            continue

        key = tuple(
            str(data.get(field, [index] * len(words))[index])
            for field in ("block_num", "par_num", "line_num")
        )
        line_parts.setdefault(key, []).append(token)

        raw_confidence = data.get("conf", ["-1"] * len(words))[index]
        try:
            token_confidence = float(raw_confidence)
        except (TypeError, ValueError):
            continue
        if token_confidence >= 0:
            confidences.append(token_confidence)

    text = "\n".join(" ".join(parts) for parts in line_parts.values())
    confidence = (
        round(sum(confidences) / len(confidences), 2)
        if confidences
        else None
    )
    return text, confidence


def _extract_labeled_fields(text: str) -> dict[str, list[str]]:
    fields: dict[str, list[str]] = {}
    for field, pattern in _FIELD_PATTERNS.items():
        if field in {"patient_name", "service_date", "planned_service_date",
                     "document_date", "diagnosis"}:
            values = [match.group(1).strip() for match in pattern.finditer(text)]
        elif field == "procedure_codes":
            values = [match.group(1) for match in pattern.finditer(text)]
        else:
            values = [match.group(0).strip() for match in pattern.finditer(text)]
        fields[field] = values
    return fields
