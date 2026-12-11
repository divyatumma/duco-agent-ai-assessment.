"""Prefill the Streamlit claim form from the repository seed (data/claim_requests/*.json).
Values only: the service-date 'verified' tick is left for the user, because dates come from data/claim_dates.json."""
import json
from pathlib import Path
import streamlit as st

SEED_DIR = Path(__file__).resolve().parent / "data" / "claim_requests"
SCENARIO_TO_FILE = {"aarav_surgery": "CLM-AARAV-ACL.json", "priya_pt": "CLM-PRIYA-PT.json"}


def load_seed(scenario_key):
    path = SEED_DIR / SCENARIO_TO_FILE[scenario_key]
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else None


def _set(key, value):
    st.session_state[key] = "" if value is None else value


def apply_seed(scenario_key, scenario, force=False):
    """Set widget state BEFORE the form renders. Runs once per scenario unless force=True."""
    flag = f"seed_applied_{scenario_key}"
    if st.session_state.get(flag) and not force:
        return bool(st.session_state.get(flag + "_ok"))
    seed = load_seed(scenario_key)
    p = scenario_key
    if seed is None:                       # no seed file: fall back to the built-in scenario defaults
        _set(f"{p}_patient_name", scenario["patient_name"]); _set(f"{p}_claim_type", scenario["claim_type"])
        _set(f"{p}_diagnosis", scenario["diagnosis"]); _set(f"{p}_claim_amount", scenario["claim_amount"])
        for i, proc in enumerate(scenario["procedures"], 1):
            _set(f"{p}_procedure_{i}_code", proc["code"]); _set(f"{p}_procedure_{i}_description", proc["description"])
            _set(f"{p}_procedure_{i}_amount", proc["amount"])
        st.session_state[flag], st.session_state[flag + "_ok"] = True, False
        return False
    _set(f"{p}_patient_id", seed["patientId"]); _set(f"{p}_patient_name", seed["patientName"])
    _set(f"{p}_patient_name_verified", bool(seed["patientNameVerified"]))
    _set(f"{p}_claim_type", seed["claimType"]); _set(f"{p}_diagnosis", seed["diagnosis"])
    _set(f"{p}_diagnosis_verified", bool(seed["diagnosisVerified"]))
    _set(f"{p}_service_date", seed["serviceDate"])
    _set(f"{p}_claim_amount", str(seed["claimAmount"])); _set(f"{p}_requested_amount", str(seed["requestedAmount"]))
    for i, proc in enumerate(seed["procedures"], 1):
        _set(f"{p}_procedure_{i}_code", proc["procedureCode"]); _set(f"{p}_procedure_{i}_description", proc["description"])
        _set(f"{p}_procedure_{i}_amount", str(proc["amount"])); _set(f"{p}_procedure_{i}_verified", bool(proc["medicalCodeVerified"]))
    prov = seed.get("providerInfo") or {}
    _set(f"{p}_provider_name", prov.get("providerName")); _set(f"{p}_facility_name", prov.get("facilityName"))
    _set(f"{p}_provider_address", prov.get("address")); _set(f"{p}_provider_id", prov.get("providerId"))
    _set(f"{p}_provider_verified", bool(prov.get("verified")))
    _set(f"{p}_documents_verified", bool(seed["supportingDocumentsVerified"]))
    st.session_state[flag], st.session_state[flag + "_ok"] = True, True
    return True
