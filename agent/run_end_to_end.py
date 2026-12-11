"""documents -> multimodal check -> claim requests -> COB + calculation (repository data) -> output."""
import sys
import build_claim_requests as bcr, backend_port as bp, multimodal_check as mc
inr = lambda x: f"₹{x:,.2f}"
reqs = bcr.build()
for label, rules_file in (("PRE-AUTH PENDING (repository default)", "coverage_rules.json"),
                          ("WHAT-IF: PRE-AUTH APPROVED", "coverage_rules_preauth_approved.json")):
    pol, rules = bp.load(mc.BASE, rules_file); print(f"\n######## {label}"); grand, done = 0, 0
    for cid, req in reqs.items():
        r = bp.calculate(req, pol, rules)
        print(f"\n== {cid}  ({req['claimType']}, billed {inr(req['claimAmount'])})  primary={r.get('primary')} secondary={r.get('secondary')}")
        if r["status"] != "COMPLETE":
            print("   MANUAL REVIEW REQUIRED:"); [print("   -", i) for i in r["issues"]]; continue
        for n in ("primaryPlan", "secondaryPlan"):
            p = r[n]; print(f"   {n[:-4]:<9} allowed {inr(p['allowed'])} | ded {inr(p['ded'])} copay {inr(p['copay'])} coins {inr(p['coins'])} -> insurer pays {inr(p['pay'])}")
        print(f"   eligible {inr(r['eligibleExpense'])} | insurers pay {inr(r['totalInsurerPayment'])} | OUT OF POCKET {inr(r['outOfPocket'])}")
        grand += r["outOfPocket"]; done += 1
    if done == len(reqs): print(f"\n   COMBINED OUT OF POCKET: {inr(grand)}")
