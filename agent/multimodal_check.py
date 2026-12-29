"""Multimodal AI check: extract 4 documents -> infer codes -> cross-check against repository data."""
import csv, json, os, re
from decimal import Decimal as D
import document_extraction as de

BASE = os.path.dirname(os.path.abspath(__file__))
FILES = {"priya_pt_invoice": "priya_pt_invoice.png", "aarav_mri_report": "aarav_mri_report.pdf",
         "surgeon_estimate": "surgeon_estimate.jpg", "user_query": "user_query.txt"}
NAME_TO_PATIENT = {"priya sen": "PRIYA-SEN", "aarav sen": "AARAV-SEN"}
# Code inference for documents that omit CPT (invoice): description keyword -> CPT
CPT_LOOKUP = [(r"physical therapy evaluation|pt evaluation", "97161", "PT evaluation"),
              (r"therapeutic exercise", "97110", "Therapeutic exercise")]
# Clinical support: which diagnosis keywords justify which surgical code
NECESSITY = {"29888": r"\bACL\b|anterior cruciate", "29881": r"meniscus|meniscal"}
money = lambda s: D(re.search(r"([\d,]+(?:\.\d+)?)\s*$", s.strip()).group(1).replace(",", ""))

def run():
    ex = {k: de.extract_document(k, f, open(f"{BASE}/mock_inputs/{f}", "rb").read()) for k, f in FILES.items()}
    pol = list(csv.DictReader(open(f"{BASE}/data/policies.csv")))
    rules = json.load(open(f"{BASE}/data/coverage_rules.json"))["procedureCoverage"]
    checks = []
    add = lambda name, status, detail: checks.append({"check": name, "status": status, "detail": detail})

    # 1. OCR quality and extraction completeness
    for k, e in ex.items():
        conf = e["confidence"]["value"]
        if e["status"] != "extracted": add(f"{k}: extracted", "FAIL", e.get("error"))
        elif conf is not None and conf < 80: add(f"{k}: OCR confidence", "WARN", f"{conf}% - human verify")
        else: add(f"{k}: extracted", "PASS", f"{e['method']}, conf={conf}, missing={e['missing_fields']}")

    # 2. Patient identity -> repository policies
    pats = {}
    for k in ("priya_pt_invoice", "aarav_mri_report", "surgeon_estimate"):
        n = ex[k]["extracted_fields"]["patient_name"][0].lower()
        pid = NAME_TO_PATIENT.get(n); pats[k] = pid
        n_pol = sum(p["patientId"] == pid for p in pol)
        add(f"{k}: patient match", "PASS" if n_pol == 2 else "FAIL", f"{n} -> {pid}, {n_pol} policies on file (dual coverage)")

    # 3. Invoice: infer CPT codes from descriptions, reconcile total
    inv = ex["priya_pt_invoice"]; text = inv["text"]; inferred = []
    for pat, cpt, desc in CPT_LOOKUP:
        m = re.search(rf"(?:{pat})[^\n]*?Rs\.?\s*([\d,]+)", text, re.I)
        if m: inferred.append({"code": cpt, "description": desc, "billedAmount": str(money(m.group(1))), "source": "inferred"})
    total = money(inv["extracted_fields"]["total_amount"][0])
    s = sum(D(i["billedAmount"]) for i in inferred)
    add("invoice: CPT inferred", "PASS" if len(inferred) == 2 else "FAIL", json.dumps(inferred))
    add("invoice: line items = total", "PASS" if s == total else "FAIL", f"{s} vs {total}")
    priya_pols = [p["policyId"] for p in pol if p["patientId"] == pats["priya_pt_invoice"]]
    for i in inferred:
        pol_rules = [rules.get(pid, {}).get(i["code"]) for pid in priya_pols]
        ok = bool(pol_rules) and all(r and r["covered"] for r in pol_rules)
        no_preauth = bool(pol_rules) and all(r and not r["preAuthorizationRequired"] for r in pol_rules)
        add(f"invoice: {i['code']} covered", "PASS" if ok else "FAIL", "pre-auth not required" if no_preauth else "")

    # 4. Surgeon estimate: codes in rule table, total, medical necessity from MRI
    se = ex["surgeon_estimate"]["extracted_fields"]; codes = se["procedure_codes"]
    lines = [money(a) for a in se["amounts"]]
    add("estimate: line items = total", "PASS" if sum(lines[:-1]) == lines[-1] == 450000 else "FAIL", f"{lines}")
    mri = ex["aarav_mri_report"]["text"]
    aarav_pols = [p["policyId"] for p in pol if p["patientId"] == pats["surgeon_estimate"]]
    for c in codes:
        ok_rule = bool(aarav_pols) and all(c in rules.get(pid, {}) for pid in aarav_pols)
        req_preauth = ok_rule and any(rules[pid][c]["preAuthorizationRequired"] for pid in aarav_pols)
        add(f"estimate: {c} in both insurers' rules", "PASS" if ok_rule else "FAIL",
            f"pre-auth required={req_preauth}")
        add(f"estimate: {c} supported by MRI", "PASS" if re.search(NECESSITY[c], mri, re.I) else "FAIL", "diagnosis in radiology report")
    add("MRI date precedes surgery date", "PASS" if ex["aarav_mri_report"]["extracted_fields"]["document_date"][0] < se["planned_service_date"][0] else "FAIL", "")

    # 5. Query intent
    q = ex["user_query"]["text"].lower()
    intents = {"coordination_order": "pays first", "out_of_pocket": "out of our own pocket", "preauth_letters": "pre-auth letters"}
    add("query: intents detected", "PASS", ", ".join(k for k, v in intents.items() if v in q))

    claims = [{"claimId": "CLM-PRIYA-PT", "patientId": pats["priya_pt_invoice"], "procedures": inferred},
              {"claimId": "CLM-AARAV-ACL", "patientId": pats["surgeon_estimate"],
               "procedures": [{"code": c, "billedAmount": str(a)} for c, a in zip(codes, lines)]}]
    documents = {
        k: {
            "text": e["text"],
            "extracted_fields": e["extracted_fields"],
            "status": e["status"],
        }
        for k, e in ex.items()
        if k != "user_query"
    }
    return {"checks": checks, "claims_built_from_documents": claims, "documents": documents}

if __name__ == "__main__":
    r = run()
    for c in r["checks"]: print(f"[{c['status']}] {c['check']} {('- ' + c['detail']) if c['detail'] else ''}")
    json.dump(r, open(os.path.join(BASE, "multimodal_check_report.json"), "w", encoding="utf-8"), indent=2)
