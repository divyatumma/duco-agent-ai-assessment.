import json
import re
from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest

_CLAUSE_LINE_RE = re.compile(r"Plan:\s*(\S+)\s*\|\s*Clause ID:\s*(\S+)")


def _default_embed_content(*, model, contents, config=None):
    embeddings = []
    for idx, _ in enumerate(contents):
        vec = [0.0] * 4
        vec[idx % 4] = 1.0
        vec[(idx + 1) % 4] = 0.5
        embeddings.append(SimpleNamespace(values=vec))
    return SimpleNamespace(embeddings=embeddings)


def _default_interactions_create(*, model, input, response_format=None):
    if isinstance(input, str) and "Policy Clauses:" in input:
        cited_by_plan = {}
        for plan_name, clause_id in _CLAUSE_LINE_RE.findall(input):
            cited_by_plan.setdefault(plan_name, clause_id)
        return SimpleNamespace(
            output_text=json.dumps(
                {
                    "answer": "Coverage verified against cited policy clauses.",
                    "clause_ids": list(cited_by_plan.values()),
                }
            )
        )
    return SimpleNamespace(
        output_text=json.dumps(
            {
                "patient_name": "Jane Doe",
                "procedure_codes": ["99213"],
                "diagnosis": "Knee sprain",
                "total_amount": 1500.0,
            }
        )
    )


@pytest.fixture(autouse=True)
def mock_gemini_everywhere(monkeypatch):
    """Ensure no test in the suite ever makes a real Gemini API call."""
    monkeypatch.setenv("GEMINI_MODEL", "gemini-mock-model")

    mock_client_instance = MagicMock()
    mock_client_instance.interactions.create.side_effect = _default_interactions_create
    mock_client_instance.models.embed_content.side_effect = _default_embed_content

    mock_client_cls = MagicMock(return_value=mock_client_instance)
    monkeypatch.setattr("llm_extract.genai.Client", mock_client_cls)
    monkeypatch.setattr("rag.genai.Client", mock_client_cls)
    monkeypatch.setattr("claim_assistant.genai.Client", mock_client_cls)
    monkeypatch.setattr("google.genai.Client", mock_client_cls)
    return mock_client_instance
