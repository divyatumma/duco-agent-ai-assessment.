import argparse
import json
from collections.abc import Mapping
from pathlib import Path
from typing import Any, TypedDict

from langgraph.graph import END, START, StateGraph

from api_client import DuCOApiClient
import build_claim_requests
from llm_extract import extract_claim_from_text, validate_document_claim
import multimodal_check
from rag import run_policy_rag


class AgentState(TypedDict, total=False):
    claim_request: dict[str, Any]
    patient_id: str
    from_documents: bool
    documents: dict[str, Any]
    extracted_claims: dict[str, dict[str, Any] | None]
    needs_review: bool
    review_reason: str
    rag_query: str
    rag_result: dict[str, Any] | None
    multimodal_report: dict[str, Any]
    policies: dict[str, Any]
    cob: dict[str, Any]
    claim_analysis: dict[str, Any]
    claim_id: str
    claim_result: dict[str, Any]
    letter_drafts: dict[str, Any] | None
    letter_generation_skipped: bool
    review_required: bool
    manual_review_required: bool
    warnings: list[str]
    errors: dict[str, str]
    error: str
    final_result: dict[str, Any]


client = DuCOApiClient()


def _warning_update(
    state: AgentState,
    message: str,
    requires_review: bool = False,
) -> dict[str, Any]:
    warnings = list(state.get("warnings", []))
    if message not in warnings:
        warnings.append(message)

    review_required = (
        state.get("review_required", False)
        or state.get("manual_review_required", False)
        or requires_review
    )
    return {
        "warnings": warnings,
        "review_required": review_required,
        "manual_review_required": review_required,
    }


def _error_update(state: AgentState, step: str, message: str) -> dict[str, Any]:
    errors = dict(state.get("errors", {}))
    errors[step] = message
    return {
        **_warning_update(state, f"{step}: {message}", requires_review=True),
        "errors": errors,
        "error": message,
    }


def _append_response_messages(
    state: AgentState,
    response: Mapping[str, Any],
    field: str,
) -> dict[str, Any]:
    messages = response.get(field)
    if not isinstance(messages, list):
        return {}

    warnings = list(state.get("warnings", []))
    for message in messages:
        if isinstance(message, str) and message and message not in warnings:
            warnings.append(message)
    return {"warnings": warnings}


def multimodal_extract_node(state: AgentState) -> dict[str, Any]:
    """Run multimodal checks and build a claim request when not pre-supplied."""
    if isinstance(state.get("claim_request"), Mapping) and not state.get("from_documents"):
        return {}

    try:
        report = multimodal_check.run()
    except Exception as exc:
        return _error_update(state, "multimodal_extract", f"Multimodal extraction failed: {exc}")

    checks = report.get("checks", []) if isinstance(report, Mapping) else []
    failed = [c for c in checks if isinstance(c, Mapping) and c.get("status") == "FAIL"]
    if failed:
        details = "; ".join(
            f"{c.get('check', 'unknown')}: {c.get('detail') or 'FAIL'}" for c in failed
        )
        return {
            "multimodal_report": dict(report) if isinstance(report, Mapping) else {},
            **_error_update(state, "multimodal_extract", f"Multimodal checks failed: {details}"),
        }

    try:
        built_claims = build_claim_requests.build()
    except (Exception, SystemExit) as exc:
        return {
            "multimodal_report": dict(report) if isinstance(report, Mapping) else {},
            **_error_update(state, "multimodal_extract", f"Failed to build claim requests: {exc}"),
        }

    target_claim_id = state.get("claim_id")
    target_patient_id = state.get("patient_id")
    matched_request: dict[str, Any] | None = None

    if isinstance(target_claim_id, str) and target_claim_id.strip():
        if target_claim_id in built_claims:
            matched_request = dict(built_claims[target_claim_id])
    if matched_request is None and isinstance(target_patient_id, str) and target_patient_id.strip():
        for req in built_claims.values():
            if isinstance(req, Mapping) and req.get("patientId") == target_patient_id:
                matched_request = dict(req)
                break

    if matched_request is None:
        return {
            "multimodal_report": dict(report) if isinstance(report, Mapping) else {},
            **_error_update(
                state,
                "multimodal_extract",
                "No built claim request matched the requested patient_id or claim_id.",
            ),
        }

    updates: dict[str, Any] = {
        "claim_request": matched_request,
        "multimodal_report": dict(report) if isinstance(report, Mapping) else {},
    }
    if not state.get("documents") and isinstance(report, Mapping):
        report_docs = report.get("documents")
        if isinstance(report_docs, Mapping):
            supporting = set(matched_request.get("supportingDocuments") or [])
            files_map = getattr(multimodal_check, "FILES", {})
            if supporting and isinstance(files_map, Mapping):
                selected_docs = {
                    k: dict(v)
                    for k, v in report_docs.items()
                    if isinstance(v, Mapping) and files_map.get(k) in supporting
                }
            else:
                selected_docs = {
                    k: dict(v)
                    for k, v in report_docs.items()
                    if isinstance(v, Mapping)
                }
            if selected_docs:
                updates["documents"] = selected_docs
    if not target_patient_id and matched_request.get("patientId"):
        updates["patient_id"] = matched_request["patientId"]
    return updates


def llm_extract_node(state: AgentState) -> dict[str, Any]:
    """Run per-document LLM extraction via google-genai and cross-check against regex/record."""
    documents = state.get("documents")
    from_documents = bool(state.get("from_documents"))

    if not isinstance(documents, Mapping) or not documents:
        if from_documents:
            return {
                "extracted_claims": {},
                "needs_review": True,
                "review_reason": "missing document text",
                **_error_update(
                    state,
                    "llm_extract",
                    "Document text is missing for LLM extraction.",
                ),
            }
        return {}

    extracted_claims: dict[str, dict[str, Any] | None] = {}
    review_reasons: list[str] = []
    claim_request = state.get("claim_request")
    req_mapping = claim_request if isinstance(claim_request, Mapping) else None

    for doc_key, doc_payload in documents.items():
        if isinstance(doc_payload, Mapping):
            text = doc_payload.get("text")
            regex_fields = doc_payload.get("extracted_fields")
        else:
            text = doc_payload
            regex_fields = None

        if not isinstance(text, str) or not text.strip():
            extracted_claims[doc_key] = None
            review_reasons.append(f"{doc_key}: missing document text")
            continue

        try:
            claim = extract_claim_from_text(text)
        except Exception as exc:
            extracted_claims[doc_key] = None
            review_reasons.append(f"{doc_key}: extraction failed: {type(exc).__name__}")
            continue

        extracted_claims[doc_key] = claim.model_dump()
        doc_issues = validate_document_claim(
            doc_key,
            claim,
            regex_fields=regex_fields if isinstance(regex_fields, Mapping) else None,
            claim_request=req_mapping,
        )
        for issue in doc_issues:
            review_reasons.append(f"{doc_key}: {issue}")

    if review_reasons:
        reason_str = "; ".join(review_reasons)
        return {
            "extracted_claims": extracted_claims,
            "needs_review": True,
            "review_reason": reason_str,
            **_error_update(state, "llm_extract", reason_str),
        }

    return {
        "extracted_claims": extracted_claims,
        "needs_review": False,
        "review_reason": "",
    }


def input_node(state: AgentState) -> dict[str, Any]:
    claim_request = state.get("claim_request")
    if not isinstance(claim_request, Mapping):
        return _error_update(
            state,
            "input",
            "claim_request must be a JSON object matching the backend claim request.",
        )

    patient_id = claim_request.get("patientId")
    if not isinstance(patient_id, str) or not patient_id.strip():
        return _error_update(
            state,
            "input",
            "claim_request.patientId is required and must not be blank.",
        )
    if state.get("patient_id") is not None and state["patient_id"] != patient_id:
        return _error_update(
            state,
            "input",
            "patient_id must match claim_request.patientId.",
        )

    return {
        "claim_request": dict(claim_request),
        "patient_id": patient_id,
    }


def policy_node(state: AgentState) -> dict[str, Any]:
    """Retrieve policy records for the claim's patient."""
    if state.get("error"):
        return {}

    patient_id = state.get("patient_id")
    if not isinstance(patient_id, str) or not patient_id.strip():
        return _error_update(state, "policy_retrieval", "A valid patient ID is required.")

    try:
        response = client.get_policies(patient_id)
    except RuntimeError as exc:
        return _error_update(state, "policy_retrieval", str(exc))

    if not isinstance(response, Mapping):
        return _error_update(
            state,
            "policy_retrieval",
            "The policy endpoint returned a non-object response.",
        )
    policies = dict(response)
    if policies.get("patientId") != patient_id:
        return {
            "policies": policies,
            **_error_update(
                state,
                "policy_retrieval",
                "The policy response patientId does not match the claim patientId.",
            ),
        }
    if not isinstance(policies.get("policies"), list):
        return {
            "policies": policies,
            **_error_update(
                state,
                "policy_retrieval",
                "The policy response is missing its policies array.",
            ),
        }
    return {"policies": policies}


def rag_node(state: AgentState) -> dict[str, Any]:
    """Retrieve per-plan policy clauses, answer with Gemini, and verify citations."""
    if state.get("error"):
        return {}

    try:
        rag_result = run_policy_rag(
            state.get("policies"),
            claim_request=state.get("claim_request"),
            query=state.get("rag_query"),
        )
    except Exception as exc:
        return {
            "rag_result": None,
            "needs_review": True,
            "review_reason": f"rag failed: {type(exc).__name__}: {exc}",
            **_error_update(state, "rag", str(exc)),
        }

    return {"rag_result": rag_result}


def cob_node(state: AgentState) -> dict[str, Any]:
    """Retrieve the backend COB decision without deriving payer order locally."""
    if state.get("error"):
        return {}

    patient_id = state.get("patient_id")
    if not isinstance(patient_id, str) or not patient_id.strip():
        return _error_update(state, "cob_retrieval", "A valid patient ID is required.")

    try:
        response = client.get_cob(patient_id)
    except RuntimeError as exc:
        return _error_update(state, "cob_retrieval", str(exc))

    if not isinstance(response, Mapping):
        return _error_update(
            state,
            "cob_retrieval",
            "The COB endpoint returned a non-object response.",
        )
    cob = dict(response)
    if cob.get("patientId") != patient_id:
        return {
            "cob": cob,
            **_error_update(
                state,
                "cob_retrieval",
                "The COB response patientId does not match the claim patientId.",
            ),
        }

    review_flag = cob.get("reviewRequired")
    if not isinstance(review_flag, bool):
        return {
            "cob": cob,
            **_error_update(
                state,
                "cob_retrieval",
                "The COB response is missing a boolean reviewRequired value.",
            ),
        }

    updates: dict[str, Any] = {
        "cob": cob,
        **_append_response_messages(state, cob, "warnings"),
    }
    review_required = state.get("review_required", False) or review_flag
    updates.update({
        "review_required": review_required,
        "manual_review_required": review_required,
    })
    if review_flag:
        reason = cob.get("reason")
        message = "The backend requires manual review for COB."
        if isinstance(reason, str) and reason:
            message = f"{message} {reason}"
        updates.update(_warning_update(
            {**state, **updates},
            message,
            requires_review=True,
        ))
    return updates


def claim_analysis_node(state: AgentState) -> dict[str, Any]:
    """Submit the caller's claim request to the backend without local calculation."""
    if state.get("error"):
        return {}

    claim_request = state.get("claim_request")
    if not isinstance(claim_request, Mapping):
        return _error_update(
            state,
            "claim_analysis",
            "The claim request is unavailable.",
        )

    try:
        response = client.analyze_claim(claim_request)
    except RuntimeError as exc:
        return _error_update(state, "claim_analysis", str(exc))

    if not isinstance(response, Mapping):
        return _error_update(
            state,
            "claim_analysis",
            "The claim-analysis endpoint returned a non-object response.",
        )
    analysis = dict(response)
    if analysis.get("patientId") != state.get("patient_id"):
        return {
            "claim_analysis": analysis,
            **_error_update(
                state,
                "claim_analysis",
                "The claim-analysis response patientId does not match the request.",
            ),
        }

    claim_id = analysis.get("claimId")
    if not isinstance(claim_id, str) or not claim_id.strip():
        return {
            "claim_analysis": analysis,
            **_error_update(
                state,
                "claim_id",
                "The claim-analysis response did not contain a valid claimId.",
            ),
        }

    updates: dict[str, Any] = {
        "claim_analysis": analysis,
        "claim_id": claim_id,
        **_append_response_messages(state, analysis, "explanations"),
    }
    review_flag = analysis.get("reviewRequired")
    if not isinstance(review_flag, bool):
        updates.update(_warning_update(
            {**state, **updates},
            "The claim-analysis response omitted a boolean reviewRequired value; manual review is assumed.",
            requires_review=True,
        ))
    else:
        review_required = state.get("review_required", False) or review_flag
        updates.update({
            "review_required": review_required,
            "manual_review_required": review_required,
        })
    if analysis.get("status") == "REVIEW_REQUIRED":
        updates.update(_warning_update(
            {**state, **updates},
            "The backend marked the claim analysis as requiring review.",
            requires_review=True,
        ))
    return updates


def claim_result_node(state: AgentState) -> dict[str, Any]:
    """Fetch the persisted result using the exact claim ID returned by analysis."""
    if state.get("error"):
        return {}

    claim_id = state.get("claim_id")
    if not isinstance(claim_id, str) or not claim_id.strip():
        return _error_update(state, "claim_id", "A valid claim ID is required to fetch the result.")

    try:
        response = client.get_claim_result(claim_id)
    except RuntimeError as exc:
        return _error_update(state, "claim_result", str(exc))

    if not isinstance(response, Mapping):
        return _error_update(
            state,
            "claim_result",
            "The claim-result endpoint returned a non-object response.",
        )
    result = dict(response)
    if result.get("claimId") != claim_id:
        return {
            "claim_result": result,
            **_error_update(
                state,
                "claim_result",
                "The persisted result claimId does not match the claim ID returned by analysis.",
            ),
        }
    if result.get("patientId") != state.get("patient_id"):
        return {
            "claim_result": result,
            **_error_update(
                state,
                "claim_result",
                "The persisted result patientId does not match the claim request.",
            ),
        }

    updates: dict[str, Any] = {
        "claim_result": result,
        **_append_response_messages(state, result, "explanations"),
    }
    review_flag = result.get("reviewRequired")
    if not isinstance(review_flag, bool):
        updates.update(_warning_update(
            {**state, **updates},
            "The persisted result omitted a boolean reviewRequired value; manual review is assumed.",
            requires_review=True,
        ))
    else:
        review_required = state.get("review_required", False) or review_flag
        updates.update({
            "review_required": review_required,
            "manual_review_required": review_required,
        })
    if result.get("status") == "REVIEW_REQUIRED":
        updates.update(_warning_update(
            {**state, **updates},
            "The persisted claim result requires manual review.",
            requires_review=True,
        ))
    return updates


def letter_node(state: AgentState) -> dict[str, Any]:
    """Request backend drafts only when the COB response identifies both payers."""
    cob = state.get("cob")
    if not isinstance(cob, Mapping) or cob.get("reviewRequired") is not False:
        updates = _warning_update(
            state,
            "Letter generation was skipped because COB does not confirm payer order.",
            requires_review=True,
        )
        return {
            **updates,
            "letter_drafts": None,
            "letter_generation_skipped": True,
        }

    primary = cob.get("primaryPlan")
    secondary = cob.get("secondaryPlan")
    if not _has_insurer(primary) or not _has_insurer(secondary):
        updates = _warning_update(
            state,
            "Letter generation was skipped because the COB response does not identify both insurers.",
            requires_review=True,
        )
        return {
            **updates,
            "letter_drafts": None,
            "letter_generation_skipped": True,
        }

    claim_id = state.get("claim_id")
    if not isinstance(claim_id, str) or not claim_id.strip():
        return _error_update(state, "claim_id", "A valid claim ID is required to generate letters.")

    try:
        response = client.generate_letters(claim_id)
    except RuntimeError as exc:
        return _error_update(state, "letter_generation", str(exc))

    if not isinstance(response, Mapping):
        return _error_update(
            state,
            "letter_generation",
            "The letter endpoint returned a non-object response.",
        )
    drafts = dict(response)
    if drafts.get("claimId") != claim_id:
        return {
            "letter_drafts": drafts,
            **_error_update(
                state,
                "letter_generation",
                "The letter response claimId does not match the analyzed claim ID.",
            ),
        }

    updates: dict[str, Any] = {"letter_drafts": drafts}
    ready = drafts.get("readyForSubmission")
    missing_fields = drafts.get("missingRequiredFields")
    if not isinstance(ready, bool):
        updates.update(_warning_update(
            {**state, **updates},
            "The letter response omitted a boolean readyForSubmission value.",
            requires_review=True,
        ))
    elif not ready or (isinstance(missing_fields, list) and missing_fields):
        message = "The backend returned letter drafts that are not ready for submission."
        if isinstance(missing_fields, list) and missing_fields:
            message = f"{message} Missing fields: {', '.join(map(str, missing_fields))}."
        updates.update(_warning_update(
            {**state, **updates},
            message,
            requires_review=True,
        ))
    return updates


def _has_insurer(policy: Any) -> bool:
    return (
        isinstance(policy, Mapping)
        and isinstance(policy.get("insurer"), str)
        and bool(policy["insurer"].strip())
    )


def _after_multimodal_extract(state: AgentState) -> str:
    if "multimodal_extract" in state.get("errors", {}) or state.get("error"):
        return "finalize"
    if state.get("from_documents") or state.get("documents"):
        return "llm_extract"
    return "validate_input"


def _after_llm_extract(state: AgentState) -> str:
    if (
        state.get("needs_review")
        or state.get("manual_review_required")
        or "llm_extract" in state.get("errors", {})
        or state.get("error")
    ):
        return "finalize"
    return "validate_input"


def _after_input(state: AgentState) -> str:
    return "policy" if state.get("patient_id") and not state.get("errors") else "finalize"


def _after_policy(state: AgentState) -> str:
    return (
        "rag"
        if "policies" in state and "policy_retrieval" not in state.get("errors", {})
        else "finalize"
    )


def _after_rag(state: AgentState) -> str:
    return (
        "cob"
        if state.get("rag_result") is not None
        and "rag" not in state.get("errors", {})
        and not state.get("needs_review")
        else "finalize"
    )


def _after_cob(state: AgentState) -> str:
    return (
        "claim_analysis"
        if "cob" in state and "cob_retrieval" not in state.get("errors", {})
        else "finalize"
    )


def _after_claim_analysis(state: AgentState) -> str:
    return (
        "claim_result"
        if "claim_id" in state
        and "claim_analysis" not in state.get("errors", {})
        and "claim_id" not in state.get("errors", {})
        else "finalize"
    )


def _after_claim_result(state: AgentState) -> str:
    return (
        "letters"
        if "claim_result" in state and "claim_result" not in state.get("errors", {})
        else "finalize"
    )


def _financial_calculations(state: AgentState) -> dict[str, Any] | None:
    source = state.get("claim_result")
    source_name = "claim_result"
    if not isinstance(source, Mapping):
        source = state.get("claim_analysis")
        source_name = "claim_analysis"
    if not isinstance(source, Mapping):
        return None

    return {
        "source": source_name,
        "billedAmount": source.get("billedAmount"),
        "primaryPayment": source.get("primaryPayment"),
        "secondaryPayment": source.get("secondaryPayment"),
        "patientResponsibility": source.get("patientResponsibility"),
    }


def finalize_node(state: AgentState) -> dict[str, Any]:
    errors = dict(state.get("errors", {}))
    warnings = list(state.get("warnings", []))
    manual_review_required = (
        state.get("manual_review_required", False)
        or state.get("review_required", False)
        or bool(errors)
    )
    rag_result = state.get("rag_result")
    final_result = {
        "patient_id": state.get("patient_id"),
        "extracted_claims": state.get("extracted_claims"),
        "review_reason": state.get("review_reason"),
        "rag_answer": rag_result.get("answer") if isinstance(rag_result, Mapping) else None,
        "cited_clause_ids": (
            rag_result.get("cited_clause_ids") if isinstance(rag_result, Mapping) else None
        ),
        "cited_clauses": (
            rag_result.get("cited_clauses") if isinstance(rag_result, Mapping) else None
        ),
        "policy_information": state.get("policies"),
        "cob_findings": state.get("cob"),
        "claim_analysis": state.get("claim_analysis"),
        "claim_id": state.get("claim_id"),
        "claim_result": state.get("claim_result"),
        "financial_calculations": _financial_calculations(state),
        "letter_drafts": state.get("letter_drafts"),
        "letter_generation_skipped": state.get("letter_generation_skipped", False),
        "warnings": warnings,
        "errors": errors,
        "manual_review_required": manual_review_required,
    }
    return {
        "manual_review_required": manual_review_required,
        "final_result": final_result,
    }


def build_graph():
    graph = StateGraph(AgentState)

    graph.add_node("multimodal_extract", multimodal_extract_node)
    graph.add_node("llm_extract", llm_extract_node)
    graph.add_node("validate_input", input_node)
    graph.add_node("policy", policy_node)
    graph.add_node("rag", rag_node)
    graph.add_node("cob", cob_node)
    graph.add_node("claim_analysis", claim_analysis_node)
    graph.add_node("claim_result", claim_result_node)
    graph.add_node("letters", letter_node)
    graph.add_node("finalize", finalize_node)

    graph.add_edge(START, "multimodal_extract")
    graph.add_conditional_edges(
        "multimodal_extract",
        _after_multimodal_extract,
        {
            "llm_extract": "llm_extract",
            "validate_input": "validate_input",
            "finalize": "finalize",
        },
    )
    graph.add_conditional_edges(
        "llm_extract",
        _after_llm_extract,
        {"validate_input": "validate_input", "finalize": "finalize"},
    )
    graph.add_conditional_edges(
        "validate_input",
        _after_input,
        {"policy": "policy", "finalize": "finalize"},
    )
    graph.add_conditional_edges(
        "policy",
        _after_policy,
        {"rag": "rag", "finalize": "finalize"},
    )
    graph.add_conditional_edges(
        "rag",
        _after_rag,
        {"cob": "cob", "finalize": "finalize"},
    )
    graph.add_conditional_edges(
        "cob",
        _after_cob,
        {"claim_analysis": "claim_analysis", "finalize": "finalize"},
    )
    graph.add_conditional_edges(
        "claim_analysis",
        _after_claim_analysis,
        {"claim_result": "claim_result", "finalize": "finalize"},
    )
    graph.add_conditional_edges(
        "claim_result",
        _after_claim_result,
        {"letters": "letters", "finalize": "finalize"},
    )
    graph.add_edge("letters", "finalize")
    graph.add_edge("finalize", END)
    return graph.compile()


def run_workflow(
    claim_request: Any = None,
    *,
    patient_id: str | None = None,
    claim_id: str | None = None,
    from_documents: bool = False,
    documents: dict[str, Any] | None = None,
) -> dict[str, Any]:
    initial_state: AgentState = {}
    if claim_request is not None:
        initial_state["claim_request"] = claim_request
    if patient_id is not None:
        initial_state["patient_id"] = patient_id
    if claim_id is not None:
        initial_state["claim_id"] = claim_id
    if from_documents:
        initial_state["from_documents"] = True
    if documents is not None:
        initial_state["documents"] = documents
    state = build_graph().invoke(initial_state)
    return state["final_result"]


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Run the DuCO workflow using a JSON claim request or multimodal documents."
    )
    parser.add_argument(
        "claim_request",
        nargs="?",
        type=Path,
        help="Path to a JSON object matching the backend AnalyzeClaimRequest.",
    )
    parser.add_argument(
        "--patient-id",
        help="Select claim request built from multimodal documents by patient ID.",
    )
    parser.add_argument(
        "--claim-id",
        help="Select claim request built from multimodal documents by claim ID.",
    )
    args = parser.parse_args()

    if args.claim_request is not None:
        try:
            with args.claim_request.open(encoding="utf-8") as request_file:
                claim_request = json.load(request_file)
        except (OSError, json.JSONDecodeError) as exc:
            parser.error(f"Could not read claim request JSON: {exc}")
        result = run_workflow(claim_request)
    elif args.patient_id or args.claim_id:
        result = run_workflow(
            patient_id=args.patient_id,
            claim_id=args.claim_id,
            from_documents=True,
        )
    else:
        parser.error("Provide a claim_request JSON path or --patient-id / --claim-id.")

    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 1 if result["errors"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
