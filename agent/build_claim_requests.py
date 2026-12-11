"""Documents -> backend AnalyzeClaimRequest JSON (same camelCase shape app.py sends).
'*Verified' flags are set True only where the multimodal check passed against repository data;
provider details stay unverified because the mock documents don't confirm them."""
import json, os, re
import document_extraction as de, multimodal_check as mc

DATES = json.load(open(f"{mc.BASE}/data/claim_dates.json"))["serviceDates"]   # user-controlled, never from OCR

def build():
    rep = mc.run()
    if any(c["status"] == "FAIL" for c in rep["checks"]): raise SystemExit("multimodal check failed")
    ex = {k: mc.de.extract_document(k, f, open(f"{mc.BASE}/mock_inputs/{f}", "rb").read()) for k, f in mc.FILES.items()}
    inv, est, mri = ex["priya_pt_invoice"], ex["surgeon_estimate"], ex["aarav_mri_report"]
    names = {"PRIYA-SEN": "Priya Sen", "AARAV-SEN": "Aarav Sen"}
    desc = {"29888": "Arthroscopically aided ACL reconstruction", "29881": "Arthroscopy, knee, surgical; with meniscectomy",
            "97161": "Physical therapy evaluation", "97110": "Therapeutic exercise"}
    surgeon = re.search(r"Dr\.?\s+[A-Z]\.?\s*\w+", est["text"])
    clinic = re.search(r"^(.*Clinic.*)$", inv["text"], re.M)
    out = {}
    for c in rep["claims_built_from_documents"]:
        surg = c["claimId"].endswith("ACL")
        procs = [{"procedureCode": p["code"], "description": desc[p["code"]], "medicalCodeVerified": True,
                  "amount": int(float(p["billedAmount"]))} for p in c["procedures"]]
        total = sum(p["amount"] for p in procs)
        req = {"patientId": c["patientId"], "patientName": names[c["patientId"]], "patientNameVerified": True,
               "claimType": "SURGERY" if surg else "PHYSICAL_THERAPY",
               "diagnosis": mri["extracted_fields"]["diagnosis"][0].rstrip(". ") if surg else "Chronic back pain",
               "diagnosisVerified": surg,   # PT invoice carries no diagnosis -> left unverified
               "serviceDate": DATES[c["claimId"]],
               "claimAmount": total, "requestedAmount": total, "procedures": procs,
               "supportingDocuments": ["aarav_mri_report.pdf", "surgeon_estimate.jpg"] if surg else ["priya_pt_invoice.png"],
               "supportingDocumentsVerified": True,
               "providerInfo": {"providerName": (surgeon.group(0) if surgeon and surg else (clinic.group(1).strip() if clinic else None)),
                                "facilityName": None, "address": None, "providerId": None, "verified": False}}
        out[c["claimId"]] = req
    return out

if __name__ == "__main__":
    os.makedirs(f"{mc.BASE}/data/claim_requests", exist_ok=True)
    for k, v in build().items():
        json.dump(v, open(f"{mc.BASE}/data/claim_requests/{k}.json", "w"), indent=2); print("wrote", k)