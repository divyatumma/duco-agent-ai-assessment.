import json
import logging
from types import SimpleNamespace
from unittest.mock import MagicMock

import claim_assistant


def _backend_response(
    claim_id="CLM-SYNTH-100",
    *,
    billed=410000.0,
    primary=300000.0,
    secondary=80000.0,
    patient=30000.0,
    review_required=False,
):
    return {
        "claimId": claim_id,
        "patientId": "SECRET-PATIENT-ID",
        "patientName": "Jane Doe",
        "status": "REVIEW_REQUIRED" if review_required else "PROCESSED",
        "reviewRequired": review_required,
        "primaryInsurer": "Insurer1",
        "secondaryInsurer": "Insurer2",
        "billedAmount": billed,
        "primaryPayment": primary,
        "secondaryPayment": secondary,
        "patientResponsibility": patient,
        "explanations": ["Internal explanation with SSN/notes."],
    }


def _function_call_step(name="get_estimate", claim_id="CLM-SYNTH-100", call_id="call-1"):
    return SimpleNamespace(
        type="function_call",
        name=name,
        id=call_id,
        arguments={"claim_id": claim_id},
    )


def test_valid_get_estimate_sends_allowlist_and_returns_unchanged_amounts(
    mock_gemini_everywhere, caplog
):
    first = SimpleNamespace(id="int-1", steps=[_function_call_step()])
    second = SimpleNamespace(
        id="int-2",
        steps=[],
        output_text=(
            "For CLM-SYNTH-100: billed ₹410,000.00, primary ₹300,000.00, "
            "secondary ₹80,000.00, patient responsibility ₹30,000.00."
        ),
    )
    mock_gemini_everywhere.interactions.create.side_effect = [first, second]

    api_client = MagicMock()
    api_client.get_claim_result.return_value = _backend_response()

    with caplog.at_level(logging.INFO, logger="claim_assistant"):
        result = claim_assistant.run_claim_assistant(
            "CLM-SYNTH-100",
            "How much do we pay out of pocket?",
            api_client=api_client,
        )

    assert result["manual_review_required"] is False
    assert result["estimate"] == {
        "claimId": "CLM-SYNTH-100",
        "billedAmount": 410000.0,
        "primaryPayment": 300000.0,
        "secondaryPayment": 80000.0,
        "patientResponsibility": 30000.0,
        "reviewRequired": False,
    }
    api_client.get_claim_result.assert_called_once_with("CLM-SYNTH-100")

    # Verify only allowlisted fields were sent back to Gemini
    second_call_kwargs = mock_gemini_everywhere.interactions.create.call_args_list[1].kwargs
    assert second_call_kwargs["previous_interaction_id"] == "int-1"
    sent_payload = json.loads(second_call_kwargs["input"][0]["result"][0]["text"])
    assert set(sent_payload.keys()) == {
        "claimId",
        "billedAmount",
        "primaryPayment",
        "secondaryPayment",
        "patientResponsibility",
        "reviewRequired",
    }
    assert "SECRET-PATIENT-ID" not in second_call_kwargs["input"][0]["result"][0]["text"]
    assert "Jane Doe" not in second_call_kwargs["input"][0]["result"][0]["text"]

    # Verify audit log contains claim_id, tool, outcome, latency and no patient data
    log_text = caplog.text
    assert "CLM-SYNTH-100" in log_text
    assert "get_estimate" in log_text
    assert "outcome=ok" in log_text
    assert "latency_ms=" in log_text
    assert "Jane Doe" not in log_text
    assert "SECRET-PATIENT-ID" not in log_text


def test_wrong_claim_id_blocked_without_calling_backend(mock_gemini_everywhere):
    first = SimpleNamespace(
        id="int-1",
        steps=[_function_call_step(claim_id="CLM-OTHER-999")],
    )
    mock_gemini_everywhere.interactions.create.side_effect = [first]
    api_client = MagicMock()

    result = claim_assistant.run_claim_assistant(
        "CLM-SYNTH-100",
        "Show my estimate.",
        api_client=api_client,
    )

    assert result["manual_review_required"] is True
    assert result["estimate"] is None
    api_client.get_claim_result.assert_not_called()


def test_misquoted_amount_routes_to_manual_review(mock_gemini_everywhere):
    first = SimpleNamespace(id="int-1", steps=[_function_call_step()])
    second = SimpleNamespace(
        id="int-2",
        steps=[],
        output_text="Your out-of-pocket patient responsibility is ₹25,000.00.",
    )
    mock_gemini_everywhere.interactions.create.side_effect = [first, second]
    api_client = MagicMock()
    api_client.get_claim_result.return_value = _backend_response(patient=30000.0)

    result = claim_assistant.run_claim_assistant(
        "CLM-SYNTH-100",
        "What is my share?",
        api_client=api_client,
    )

    assert result["manual_review_required"] is True
    assert "25,000.00" in result["review_reason"]


def test_multiple_function_calls_route_to_manual_review(mock_gemini_everywhere):
    first = SimpleNamespace(
        id="int-1",
        steps=[
            _function_call_step(call_id="call-1"),
            _function_call_step(call_id="call-2"),
        ],
    )
    mock_gemini_everywhere.interactions.create.side_effect = [first]
    api_client = MagicMock()

    result = claim_assistant.run_claim_assistant(
        "CLM-SYNTH-100",
        "Show my estimate.",
        api_client=api_client,
    )

    assert result["manual_review_required"] is True
    assert "exactly one function call" in result["review_reason"].lower()
    api_client.get_claim_result.assert_not_called()


def test_zero_function_calls_route_to_manual_review(mock_gemini_everywhere):
    first = SimpleNamespace(id="int-1", steps=[])
    mock_gemini_everywhere.interactions.create.side_effect = [first]
    api_client = MagicMock()

    result = claim_assistant.run_claim_assistant(
        "CLM-SYNTH-100",
        "Show my estimate.",
        api_client=api_client,
    )

    assert result["manual_review_required"] is True
    api_client.get_claim_result.assert_not_called()


def test_second_response_asking_for_another_tool_routes_to_manual_review(
    mock_gemini_everywhere,
):
    first = SimpleNamespace(id="int-1", steps=[_function_call_step(call_id="call-1")])
    second = SimpleNamespace(
        id="int-2",
        steps=[_function_call_step(call_id="call-2")],
        output_text="Calling again.",
    )
    mock_gemini_everywhere.interactions.create.side_effect = [first, second]
    api_client = MagicMock()
    api_client.get_claim_result.return_value = _backend_response()

    result = claim_assistant.run_claim_assistant(
        "CLM-SYNTH-100",
        "Show my estimate.",
        api_client=api_client,
    )

    assert result["manual_review_required"] is True
    assert "additional tool call" in result["review_reason"].lower()


def test_second_response_empty_text_routes_to_manual_review(mock_gemini_everywhere):
    first = SimpleNamespace(id="int-1", steps=[_function_call_step()])
    second = SimpleNamespace(id="int-2", steps=[], output_text="   ")
    mock_gemini_everywhere.interactions.create.side_effect = [first, second]
    api_client = MagicMock()
    api_client.get_claim_result.return_value = _backend_response()

    result = claim_assistant.run_claim_assistant(
        "CLM-SYNTH-100",
        "Show my estimate.",
        api_client=api_client,
    )

    assert result["manual_review_required"] is True
    assert "empty final answer" in result["review_reason"].lower()


def test_backend_error_routes_to_manual_review_without_crashing(mock_gemini_everywhere):
    first = SimpleNamespace(id="int-1", steps=[_function_call_step()])
    mock_gemini_everywhere.interactions.create.side_effect = [first]
    api_client = MagicMock()
    api_client.get_claim_result.side_effect = RuntimeError("HTTP 500")

    result = claim_assistant.run_claim_assistant(
        "CLM-SYNTH-100",
        "Show my estimate.",
        api_client=api_client,
    )

    assert result["manual_review_required"] is True
    assert "RuntimeError" in result["review_reason"]


def test_gemini_api_error_routes_to_manual_review_without_crashing(mock_gemini_everywhere):
    mock_gemini_everywhere.interactions.create.side_effect = RuntimeError("API error")
    api_client = MagicMock()

    result = claim_assistant.run_claim_assistant(
        "CLM-SYNTH-100",
        "Show my estimate.",
        api_client=api_client,
    )

    assert result["manual_review_required"] is True
    assert "RuntimeError" in result["review_reason"]
    api_client.get_claim_result.assert_not_called()


def test_backend_review_required_preserved(mock_gemini_everywhere):
    first = SimpleNamespace(id="int-1", steps=[_function_call_step()])
    second = SimpleNamespace(
        id="int-2",
        steps=[],
        output_text="Billed amount is ₹410000; manual review is required.",
    )
    mock_gemini_everywhere.interactions.create.side_effect = [first, second]
    api_client = MagicMock()
    api_client.get_claim_result.return_value = _backend_response(
        primary=None, secondary=None, patient=None, review_required=True
    )

    result = claim_assistant.run_claim_assistant(
        "CLM-SYNTH-100",
        "Show my estimate.",
        api_client=api_client,
    )

    assert result["manual_review_required"] is True
    assert result["estimate"]["reviewRequired"] is True
    assert result["estimate"]["primaryPayment"] is None
