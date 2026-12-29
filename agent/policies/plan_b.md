# Plan B Policy Clauses (Insurer2)

## [PLAN_B-1.1] Coordination of Benefits — Subscriber Primary Rule
Under Plan B, when a member holds dual coverage, the policy on which the patient is the `SUBSCRIBER` pays primary, and any policy on which the patient is a `DEPENDENT` pays secondary.

## [PLAN_B-1.2] Coordination of Benefits — Secondary Eligible Expense
When Plan B is the secondary payer, Plan B applies its cost-sharing rules to the remaining eligible expense not paid by the primary insurer.

## [PLAN_B-2.1] Cost-Sharing Sequence and Per-Claim Copay
Plan B calculates patient responsibility in strict order: deductible remaining, followed by a single per-claim copay, followed by the member's coinsurance rate.

## [PLAN_B-2.2] Subscriber Deductible, Copay, and Coinsurance (POL-B-AARAV)
For the Plan B subscriber policy (`POL-B-AARAV`), the remaining deductible is 8,000, the per-claim copay is 1,000, the patient coinsurance share is 10% (`0.10`), and the remaining plan limit is 600,000.

## [PLAN_B-2.3] Dependent Deductible, Copay, and Coinsurance (POL-B-PRIYA)
For the Plan B dependent policy (`POL-B-PRIYA`), the remaining deductible is 5,000, the per-claim copay is 500, the patient coinsurance share is 30% (`0.30`), and the remaining plan limit is 200,000.

## [PLAN_B-3.1] Orthopedic Surgery Coverage and Pre-Authorization
Plan B covers CPT 29888 (ACL reconstruction, allowed amount 340,000) and CPT 29881 (knee arthroscopy with meniscectomy, allowed amount 95,000); both procedures require prior authorization approval.

## [PLAN_B-3.2] Outpatient Physical Therapy Benefits
Plan B covers CPT 97161 (physical therapy evaluation, allowed amount 4,000) and CPT 97110 (therapeutic exercise, allowed amount 24,000) with no prior authorization required.

## [PLAN_B-4.1] Pre-Authorization Requirement for Elective Surgery
Elective surgical procedures requiring prior authorization must obtain written approval from Plan B before the date of service, or the claim is flagged for manual review.

## [PLAN_B-4.2] Plan Limit and Rounding Standard
Total Plan B payments cannot exceed the member's remaining plan limit, and all monetary calculations are rounded to 2 decimal places using HALF_UP rounding.
