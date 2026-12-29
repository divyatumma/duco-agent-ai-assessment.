import json
from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest


@pytest.fixture(autouse=True)
def mock_gemini_everywhere(monkeypatch):
    """Ensure no test in the suite ever makes a real Gemini API call."""
    monkeypatch.setenv("GEMINI_MODEL", "gemini-mock-model")

    mock_client_instance = MagicMock()
    mock_client_instance.interactions.create.return_value = SimpleNamespace(
        output_text=json.dumps(
            {
                "patient_name": "Jane Doe",
                "procedure_codes": ["99213"],
                "diagnosis": "Knee sprain",
                "total_amount": 1500.0,
            }
        )
    )
    mock_client_cls = MagicMock(return_value=mock_client_instance)
    monkeypatch.setattr("llm_extract.genai.Client", mock_client_cls)
    monkeypatch.setattr("google.genai.Client", mock_client_cls)
    return mock_client_instance
