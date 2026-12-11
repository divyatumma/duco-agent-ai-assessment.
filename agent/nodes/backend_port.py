"""Python port of CobService + ValidationService.validateClaim + CalculationService (read from the Java sources).
A verification aid, NOT the real backend: the Spring service remains the source of truth."""
import csv, json
from datetime import date
from decimal import Decimal as D, ROUND_HALF_UP
Z = D("0.00")
rnd = lambda x: D(x).quantize(D("0.01"), ROUND_HALF_UP)

def load(base, rules_file="coverage_rules.json"):
    pol = list(csv.DictReader(open(f"{base}/data/policies.csv")))
    return pol, json.load(open(f"{base}/data/{rules_file}"))

def cob(pid, pol, rules):                      # SUBSCRIBER_PRIMARY, exactly two active policies
    mine = [p for p in pol if p["patientId"] == pid and p["active"] == "true"]
    sub = [p for p in mine if p["memberRole"].lower() == rules["subscriberRole"].lower()]
    dep = [p for p in mine if p["memberRole"].lower() == rules["dependentRole"].lower()]
    if len(mine) != 2 or len(sub) != 1 or len(dep) != 1: return None, None
    return (sub[0], dep[0]) if rules["primaryPlanRule"] == "SUBSCRIBER_PRIMARY" else (dep[0], sub[0])

def validate(req, prim, sec, rules):           # ValidationService.validateClaim (core checks)
    issues, sd = [], date.fromisoformat(req["serviceDate"])
    if sum(p["amount"] for p in req["procedures"]) != req["claimAmount"]: issues.append("Claim total != itemized sum")
    for i, p in enumerate(req["procedures"], 1):
        if not p["medicalCodeVerified"]: issues.append(f"Medical code unverified for item {i}")
    for kind, pl in (("primary", prim), ("secondary", sec)):
        if pl["eligibilityVerified"] != "true": issues.append(f"{kind} eligibility unverified")
        if not (pl["effectiveFrom"] <= req["serviceDate"] <= pl["effectiveTo"]): issues.append(f"{kind} policy not effective on service date")
        for p in req["procedures"]:
            r = rules["procedureCoverage"].get(pl["policyId"], {}).get(p["procedureCode"])
            if r is None: issues.append(f"No rule for {p['procedureCode']} under {pl['policyId']}")
            elif r["covered"] and r["preAuthorizationRequired"] and not r["preAuthorizationApproved"]:
                issues.append(f"Required pre-authorization not approved for {p['procedureCode']} under {pl['policyId']} ({kind})")
    return issues

def plan(pl, allowed, rules):                  # CalculationService.calculatePlan (PER_CLAIM copay)
    ded, lim, copay_done = rnd(pl["deductibleRemaining"]), rnd(pl["remainingPlanLimit"]), False
    tot = dict(allowed=Z, ded=Z, copay=Z, coins=Z, pay=Z); pays = []
    for a in allowed:
        a = rnd(a); d = min(ded, a); ded -= d; after = a - d
        c = min(rnd(pl["copay"]), after) if (rules["copayApplication"] == "PER_PROCEDURE" or not copay_done) else Z
        if c > 0: copay_done = True
        k = rnd((after - c) * D(pl["coinsuranceRate"]))
        pay = min(max(a - d - c - k, Z), lim); lim -= pay
        for key, v in (("allowed", a), ("ded", d), ("copay", c), ("coins", k), ("pay", pay)): tot[key] += v
        pays.append(pay)
    return tot, pays

def calculate(req, pol, rules):
    prim, sec = cob(req["patientId"], pol, rules)
    if not prim: return {"status": "MANUAL_REVIEW_REQUIRED", "issues": ["COB could not be determined"]}
    issues = validate(req, prim, sec, rules)
    if issues: return {"status": "MANUAL_REVIEW_REQUIRED", "primary": prim["policyId"], "secondary": sec["policyId"], "issues": issues}
    cov = rules["procedureCoverage"]; procs = req["procedures"]; billed = [rnd(p["amount"]) for p in procs]
    al = lambda pl: [min(rnd(cov[pl["policyId"]][p["procedureCode"]]["allowedAmount"]), b) for p, b in zip(procs, billed)]
    pa, sa = al(prim), al(sec)
    pt, ppay = plan(prim, pa, rules)
    elig = [min(b, max(x, y)) for b, x, y in zip(billed, pa, sa)]
    bases = [min(s, max(e - p, Z)) for s, e, p in zip(sa, elig, ppay)]
    st, _ = plan(sec, bases, rules)
    te = sum(elig, Z); ins = min(pt["pay"] + st["pay"], te); b = rnd(req["claimAmount"])
    return {"status": "COMPLETE", "primary": prim["policyId"], "secondary": sec["policyId"], "billed": b, "eligibleExpense": te,
            "primaryPlan": pt, "secondaryPlan": st, "totalInsurerPayment": ins, "outOfPocket": max(b - ins, Z), "issues": []}
