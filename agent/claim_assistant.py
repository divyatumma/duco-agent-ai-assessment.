import argparse
import json
import logging
import os
import re
import time
from collections.abc import Mapping
from decimal import Decimal, InvalidOperation
from typing import Any

from dotenv import load_dotenv
from google import genai

from api_client import DuCOApiClient

load_dotenv()

logger = logging.getLogger(__name__)

GET_ESTIMATE_TOOL: dict[str, Any] = {
    "type": "function",
    "name": "get_estimate",
    "description": "Get the insurer and patient amounts for a claim",
    "parameters": {
        "type": "object",
        "properties": {"claim_id": {"type": "string"}},
        "required": ["claim_id"],
    },
}

_ALLOWLISTED_FIELDS = (
    "claimId",
    "billedAmount",
    "primaryPayment",
    "secondaryPayment",
    "patientResponsibility",
    "reviewRequired",
)

_MONEY_FIELDS = (
    "billedAmount",
    "primaryPayment",
    "secondaryPayment",
    "patientResponsibility",
)

_AMOUNT_PATTERN = re.compile(
    r"(?<![A-Za-z0-9_-])(?:(?:₹|INR|Rs\.?|\$)\s*)?"
    r"(\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)"
    r"(?![A-Za-z0-9_-])"
)


def _to_decimal(value: Any) -> Decimal | None:
    if value is None or isinstance(value, bool):
        return None
    try:
        dec = Decimal(str(value).strip().replace(",", ""))
    except (InvalidOperation, ValueError):
        return None
    return dec if dec.is_finite() else None


def _allowlisted_estimate(raw: Mapping[str, Any], claim_id: str) -> dict[str, Any]:
    if raw.get("claimId") != claim_id:
        raise RuntimeError("Backend claim result claimId does not match requested claim_id.")
    return {field: raw.get(field) for field in _ALLOWLISTED_FIELDS}


def fetch_estimate(
    claim_id: str,
    api_client: DuCOApiClient | None = None,
) -> dict[str, Any]:
    """Read-only lookup via DuCOApiClient.get_claim_result returning allowlisted fields only."""
    client = api_client if api_client is not None else DuCOApiClient()
    response = client.get_claim_result(claim_id)
    if not isinstance(response, Mapping):
        raise RuntimeError("Backend claim result endpoint returned a non-object response.")
    return _allowlisted_estimate(response, claim_id)


def _verify_answer_amounts(
    answer_text: str,
    estimate: Mapping[str, Any],
    claim_id: str,
) -> list[str]:
    """Ensure every money amount quoted in the answer matches a returned Decimal value."""
    allowed: set[Decimal] = set()
    for field in _MONEY_FIELDS:
        dec = _to_decimal(estimate.get(field))
        if dec is not None:
            allowed.add(dec)

    sanitized = answer_text.replace(claim_id, "")
    mismatched: list[str] = []
    for raw_match in _AMOUNT_PATTERN.findall(sanitized):
        dec = _to_decimal(raw_match)
        if dec is None or dec not in allowed:
            mismatched.append(raw_match)
    return mismatched


def _log_audit(
    claim_id: str,
    tool_name: str | None,
    outcome: str,
    start_time: float,
) -> None:
    latency_ms = round((time.perf_counter() - start_time) * 1000, 2)
    logger.info(
        "claim_assistant claim_id=%s tool=%s outcome=%s latency_ms=%.2f",
        claim_id,
        tool_name or "none",
        outcome,
        latency_ms,
    )


def _manual_review_result(
    claim_id: str,
    reason: str,
    estimate: dict[str, Any] | None = None,
) -> dict[str, Any]:
    return {
        "claim_id": claim_id,
        "answer": None,
        "estimate": estimate,
        "manual_review_required": True,
        "review_reason": reason,
    }


def run_claim_assistant(
    claim_id: str,
    question: str,
    *,
    api_client: DuCOApiClient | None = None,
) -> dict[str, Any]:
    """Answer a claim estimate question using Gemini function calling over DuCOApiClient."""
    start = time.perf_counter()

    if not isinstance(claim_id, str) or not claim_id.strip():
        _log_audit("", None, "manual_review:invalid_claim_id", start)
        return _manual_review_result("", "A non-blank claim_id is required.")
    if not isinstance(question, str) or not question.strip():
        _log_audit(claim_id, None, "manual_review:invalid_question", start)
        return _manual_review_result(claim_id, "A non-blank question is required.")

    claim_id = claim_id.strip()
    tool_name: str | None = None

    try:
        model = os.environ["GEMINI_MODEL"]
        client = genai.Client()

        prompt = (
            f"For claim {claim_id}, call the get_estimate tool to retrieve the official "
            "insurer and patient amounts. Do NOT calculate, add, subtract, or invent any "
            "money amounts. Only quote the exact amounts returned by the tool.\n\n"
            f"Question: {question.strip()}"
        )
        first = client.interactions.create(
            model=model,
            input=prompt,
            tools=[GET_ESTIMATE_TOOL],
        )

        steps = getattr(first, "steps", None) or []
        calls = [s for s in steps if getattr(s, "type", None) == "function_call"]
        if len(calls) != 1:
            outcome = f"manual_review:expected_1_call_got_{len(calls)}"
            _log_audit(claim_id, None, outcome, start)
            return _manual_review_result(
                claim_id,
                f"Expected exactly one function call, got {len(calls)}.",
            )

        call = calls[0]
        tool_name = getattr(call, "name", None)
        arguments = getattr(call, "arguments", None)
        if tool_name != "get_estimate":
            _log_audit(claim_id, tool_name, "manual_review:unexpected_tool", start)
            return _manual_review_result(
                claim_id,
                f"Unexpected tool requested: {tool_name!r}.",
            )
        if not isinstance(arguments, Mapping) or arguments.get("claim_id") != claim_id:
            _log_audit(claim_id, tool_name, "manual_review:claim_id_mismatch", start)
            return _manual_review_result(
                claim_id,
                "Requested tool claim_id does not match the current claim.",
            )

        estimate = fetch_estimate(claim_id, api_client=api_client)

        final = client.interactions.create(
            model=model,
            previous_interaction_id=first.id,
            tools=[GET_ESTIMATE_TOOL],
            input=[
                {
                    "type": "function_result",
                    "name": call.name,
                    "call_id": call.id,
                    "result": [{"type": "text", "text": json.dumps(estimate)}],
                }
            ],
        )

        second_steps = getattr(final, "steps", None) or []
        if any(getattr(s, "type", None) == "function_call" for s in second_steps):
            _log_audit(claim_id, tool_name, "manual_review:unexpected_second_tool_call", start)
            return _manual_review_result(
                claim_id,
                "Model requested an additional tool call on the final response.",
                estimate=estimate,
            )

        answer_text = getattr(final, "output_text", None)
        if not isinstance(answer_text, str) or not answer_text.strip():
            _log_audit(claim_id, tool_name, "manual_review:empty_final_answer", start)
            return _manual_review_result(
                claim_id,
                "Model returned an empty final answer.",
                estimate=estimate,
            )

        mismatched = _verify_answer_amounts(answer_text, estimate, claim_id)
        if mismatched:
            _log_audit(claim_id, tool_name, "manual_review:unverified_amount", start)
            return _manual_review_result(
                claim_id,
                f"Answer contained amount(s) not matching backend values: {mismatched}.",
                estimate=estimate,
            )

        review_required = bool(estimate.get("reviewRequired"))
        _log_audit(
            claim_id,
            tool_name,
            "manual_review:backend_flag" if review_required else "ok",
            start,
        )
        return {
            "claim_id": claim_id,
            "answer": answer_text,
            "estimate": estimate,
            "manual_review_required": review_required,
            "review_reason": (
                "Backend flagged this claim for manual review."
                if review_required
                else ""
            ),
        }
    except Exception as exc:
        _log_audit(claim_id, tool_name, f"manual_review:{type(exc).__name__}", start)
        return _manual_review_result(
            claim_id,
            f"Claim assistant failed: {type(exc).__name__}",
        )


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Ask the DuCO claim assistant about official claim estimate amounts."
    )
    parser.add_argument("claim_id", help="Exact claim ID returned by the backend.")
    parser.add_argument("question", help="Question about the claim's estimate amounts.")
    args = parser.parse_args()

    result = run_claim_assistant(args.claim_id, args.question)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 1 if result["manual_review_required"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
