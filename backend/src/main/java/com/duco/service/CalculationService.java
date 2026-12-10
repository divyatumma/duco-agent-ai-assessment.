package com.duco.service;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ValidationResult;
import com.duco.model.CalculationResult;
import com.duco.model.CobDecision;
import com.duco.model.CobRules;
import com.duco.model.CobRules.ProcedureCoverageRule;
import com.duco.model.InsurancePolicy;
import com.duco.model.PlanCalculation;
import com.duco.model.ProcedureItem;
import com.duco.repository.FileDataRepository;
import org.springframework.stereotype.Service;

import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.duco.model.CalculationResult.Status.COMPLETE;
import static com.duco.model.CalculationResult.Status.MANUAL_REVIEW_REQUIRED;

@Service
public class CalculationService {

    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private final FileDataRepository fileDataRepository;
    private final ValidationService validationService;

    public CalculationService(
            FileDataRepository fileDataRepository,
            ValidationService validationService
    ) {
        this.fileDataRepository = fileDataRepository;
        this.validationService = validationService;
    }

    public CalculationResult calculate(AnalyzeClaimRequest claim, CobDecision cobDecision) {
        if (claim == null) {
            return manualReview(null, null, null, "Claim data is missing.");
        }

        BigDecimal billedAmount = claim.claimAmount();
        if (billedAmount != null) {
            billedAmount = billedAmount.setScale(2, RoundingMode.HALF_UP);
        }

        CobRules rules;
        try {
            rules = fileDataRepository.loadCobRules();
        } catch (IllegalStateException | UncheckedIOException exception) {
            return manualReview(billedAmount, unknownPrimary(cobDecision), unknownSecondary(cobDecision),
                    "COB calculation rules could not be loaded: " + exception.getMessage());
        }

        ValidationResult claimValidation = validationService.validateClaim(claim, cobDecision, rules);
        if (claimValidation.reviewRequired()) {
            return manualReview(
                    billedAmount,
                    unknownPrimary(cobDecision),
                    unknownSecondary(cobDecision),
                    claimValidation.issues()
            );
        }

        List<ProcedureItem> procedures = claim.procedures().stream()
                .map(procedure -> new ProcedureItem(
                        procedure.procedureCode(),
                        procedure.description(),
                        procedure.amount()
                ))
                .toList();
        CalculationResult calculation = calculateWithRules(
                cobDecision,
                procedures,
                billedAmount,
                rules
        );
        if (rules.assumptionLabel() != null && !rules.assumptionLabel().isBlank()) {
            List<String> warnings = new ArrayList<>(calculation.warnings());
            warnings.add(rules.assumptionLabel());
            calculation = new CalculationResult(
                    calculation.status(),
                    calculation.reviewRequired(),
                    calculation.billedAmount(),
                    calculation.eligibleExpense(),
                    calculation.primaryPlan(),
                    calculation.secondaryPlan(),
                    calculation.totalInsurerPayment(),
                    calculation.outOfPocket(),
                    warnings
            );
        }
        if (calculation.reviewRequired()) {
            return calculation;
        }

        ValidationResult calculationValidation =
                validationService.validateCalculation(claim, cobDecision, calculation);
        if (calculationValidation.reviewRequired()) {
            List<String> warnings = new ArrayList<>(calculation.warnings());
            warnings.addAll(calculationValidation.issues());
            return new CalculationResult(
                    MANUAL_REVIEW_REQUIRED,
                    true,
                    calculation.billedAmount(),
                    calculation.eligibleExpense(),
                    calculation.primaryPlan(),
                    calculation.secondaryPlan(),
                    calculation.totalInsurerPayment(),
                    calculation.outOfPocket(),
                    warnings
            );
        }
        return calculation;
    }

    private CalculationResult calculateWithRules(
            CobDecision cobDecision,
            List<ProcedureItem> procedures,
            BigDecimal billedAmount,
            CobRules rules
    ) {
        String rulesProblem = validateRules(rules);
        if (rulesProblem != null) {
            return manualReview(billedAmount, unknown(cobDecision.primaryPlan()),
                    unknown(cobDecision.secondaryPlan()), rulesProblem);
        }

        InsurancePolicy primaryPolicy = cobDecision.primaryPlan();
        InsurancePolicy secondaryPolicy = cobDecision.secondaryPlan();
        if (primaryPolicy.patientId() == null) {
            return manualReview(billedAmount, unknown(primaryPolicy), unknown(secondaryPolicy),
                    "Primary policy is missing its patient identifier.");
        }
        if (!Boolean.TRUE.equals(primaryPolicy.eligibilityVerified())) {
            return manualReview(billedAmount, unknown(primaryPolicy), unknown(secondaryPolicy),
                    eligibilityWarning(primaryPolicy, "primary"));
        }

        PlanPreparation primaryPreparation = preparePlan(primaryPolicy, procedures, rules);
        if (primaryPreparation.problem() != null) {
            return manualReview(billedAmount, unknown(primaryPolicy), unknown(secondaryPolicy),
                    primaryPreparation.problem());
        }
        String primaryTermsProblem = validateFinancialTerms(primaryPolicy, primaryPreparation.lines());
        if (primaryTermsProblem != null) {
            return manualReview(billedAmount, unknown(primaryPolicy), unknown(secondaryPolicy),
                    primaryTermsProblem);
        }

        PlanComputation primaryComputation = calculatePlan(
                primaryPolicy,
                primaryPreparation.lines().stream().map(PreparedLine::allowedAmount).toList(),
                rules
        );

        List<String> warnings = new ArrayList<>();
        if (secondaryPolicy == null) {
            warnings.add("No secondary policy was supplied; coordination benefits were not calculated.");
            return completeWithoutSecondary(
                    billedAmount,
                    primaryComputation,
                    warnings,
                    rules
            );
        }
        if (Boolean.FALSE.equals(secondaryPolicy.active())) {
            return manualReview(billedAmount, primaryComputation.result(), unknown(secondaryPolicy),
                    "The COB decision supplied an inactive secondary policy.");
        }
        if (!Boolean.TRUE.equals(secondaryPolicy.active())) {
            return manualReview(billedAmount, primaryComputation.result(), unknown(secondaryPolicy),
                    "The secondary policy's active status is unverified.");
        }
        if (secondaryPolicy.patientId() == null
                || !primaryPolicy.patientId().equals(secondaryPolicy.patientId())) {
            return manualReview(billedAmount, primaryComputation.result(), unknown(secondaryPolicy),
                    "Primary and secondary policies do not belong to the same patient.");
        }
        if (Boolean.FALSE.equals(secondaryPolicy.eligibilityVerified())) {
            warnings.add("Secondary eligibility is confirmed as inactive; no secondary payment was calculated.");
            return completeWithoutSecondary(
                    billedAmount,
                    primaryComputation,
                    warnings,
                    rules
            );
        }
        if (!Boolean.TRUE.equals(secondaryPolicy.eligibilityVerified())) {
            return partialManualReview(billedAmount, primaryComputation.result(), secondaryPolicy,
                    "Secondary eligibility has not been verified.");
        }

        PlanPreparation secondaryPreparation = preparePlan(secondaryPolicy, procedures, rules);
        if (secondaryPreparation.problem() != null) {
            return partialManualReview(
                    billedAmount,
                    primaryComputation.result(),
                    secondaryPolicy,
                    secondaryPreparation.problem()
            );
        }
        String secondaryTermsProblem = validateFinancialTerms(secondaryPolicy, secondaryPreparation.lines());
        if (secondaryTermsProblem != null) {
            return partialManualReview(
                    billedAmount,
                    primaryComputation.result(),
                    secondaryPolicy,
                    secondaryTermsProblem
            );
        }

        List<BigDecimal> eligibleExpenses = new ArrayList<>();
        List<BigDecimal> secondaryBases = new ArrayList<>();
        for (int index = 0; index < procedures.size(); index++) {
            BigDecimal primaryAllowed = primaryComputation.lineAllowedAmounts().get(index);
            BigDecimal secondaryAllowed = secondaryPreparation.lines().get(index).allowedAmount();
            BigDecimal billed = round(procedures.get(index).billedAmount(), rules);
            BigDecimal eligibleExpense = billed.min(primaryAllowed.max(secondaryAllowed));
            BigDecimal remainingAfterPrimary = eligibleExpense
                    .subtract(primaryComputation.linePayments().get(index))
                    .max(ZERO);
            eligibleExpenses.add(eligibleExpense);
            secondaryBases.add(secondaryAllowed.min(remainingAfterPrimary));
        }

        PlanComputation secondaryComputation = calculatePlan(secondaryPolicy, secondaryBases, rules);
        BigDecimal totalEligibleExpense = sum(eligibleExpenses, rules);
        BigDecimal totalInsurerPayment = round(
                primaryComputation.result().insurerPayment()
                        .add(secondaryComputation.result().insurerPayment()),
                rules
        ).min(totalEligibleExpense);
        BigDecimal outOfPocket = round(billedAmount.subtract(totalInsurerPayment), rules).max(ZERO);

        return new CalculationResult(
                COMPLETE,
                false,
                billedAmount,
                totalEligibleExpense,
                primaryComputation.result(),
                secondaryComputation.result(),
                totalInsurerPayment,
                outOfPocket,
                warnings
        );
    }

    private CalculationResult completeWithoutSecondary(
            BigDecimal billedAmount,
            PlanComputation primaryComputation,
            List<String> warnings,
            CobRules rules
    ) {
        BigDecimal eligibleExpense = sum(primaryComputation.lineAllowedAmounts(), rules);
        BigDecimal payment = primaryComputation.result().insurerPayment().min(eligibleExpense);
        return new CalculationResult(
                COMPLETE,
                false,
                billedAmount,
                eligibleExpense,
                primaryComputation.result(),
                null,
                payment,
                round(billedAmount.subtract(payment), rules).max(ZERO),
                warnings
        );
    }

    private PlanPreparation preparePlan(
            InsurancePolicy policy,
            List<ProcedureItem> procedures,
            CobRules rules
    ) {
        Map<String, Map<String, ProcedureCoverageRule>> coverageByPolicy = rules.procedureCoverage();
        Map<String, ProcedureCoverageRule> coverageByCode =
                coverageByPolicy == null ? null : coverageByPolicy.get(policy.policyId());
        if (coverageByCode == null) {
            return new PlanPreparation(List.of(),
                    "Procedure coverage rules are missing for policy '" + policy.policyId() + "'.");
        }

        List<PreparedLine> lines = new ArrayList<>();
        for (ProcedureItem procedure : procedures) {
            ProcedureCoverageRule coverage = coverageByCode.get(procedure.code());
            if (coverage == null || coverage.covered() == null) {
                return new PlanPreparation(List.of(),
                        "Coverage for procedure '" + procedure.code() + "' is unverified under policy '"
                                + policy.policyId() + "'.");
            }
            if (!coverage.covered()) {
                lines.add(new PreparedLine(procedure, ZERO));
                continue;
            }
            if (coverage.preAuthorizationRequired() == null) {
                return new PlanPreparation(List.of(),
                        "The pre-authorization requirement for procedure '" + procedure.code()
                                + "' is unknown under policy '" + policy.policyId() + "'.");
            }
            if (coverage.preAuthorizationRequired()
                    && !Boolean.TRUE.equals(coverage.preAuthorizationApproved())) {
                return new PlanPreparation(List.of(),
                        "Required pre-authorization for procedure '" + procedure.code()
                                + "' is not confirmed under policy '" + policy.policyId() + "'.");
            }
            if (coverage.allowedAmount() == null || coverage.allowedAmount().signum() < 0) {
                return new PlanPreparation(List.of(),
                        "A valid allowed amount for procedure '" + procedure.code()
                                + "' is missing under policy '" + policy.policyId() + "'.");
            }
            lines.add(new PreparedLine(
                    procedure,
                    round(coverage.allowedAmount(), rules).min(round(procedure.billedAmount(), rules))
            ));
        }
        return new PlanPreparation(List.copyOf(lines), null);
    }

    private String validateFinancialTerms(InsurancePolicy policy, List<PreparedLine> lines) {
        boolean hasCoveredExpense = lines.stream().anyMatch(line -> line.allowedAmount().signum() > 0);
        if (!hasCoveredExpense) {
            return null;
        }
        if (policy.deductibleRemaining() == null
                || policy.coinsuranceRate() == null
                || policy.copay() == null
                || policy.remainingPlanLimit() == null) {
            return "Deductible, coinsurance, copay, and remaining plan limit are all required for policy '"
                    + policy.policyId() + "'.";
        }
        if (policy.deductibleRemaining().signum() < 0
                || policy.copay().signum() < 0
                || policy.remainingPlanLimit().signum() < 0) {
            return "Negative benefit terms are invalid for policy '" + policy.policyId() + "'.";
        }
        if (policy.coinsuranceRate().signum() < 0
                || policy.coinsuranceRate().compareTo(BigDecimal.ONE) > 0) {
            return "Coinsurance rate must be between 0 and 1 for policy '" + policy.policyId() + "'.";
        }
        return null;
    }

    private PlanComputation calculatePlan(
            InsurancePolicy policy,
            List<BigDecimal> allowedAmounts,
            CobRules rules
    ) {
        if (allowedAmounts.stream().allMatch(amount -> amount.signum() == 0)) {
            BigDecimal zero = round(ZERO, rules);
            List<BigDecimal> zeroPayments = allowedAmounts.stream().map(amount -> zero).toList();
            return new PlanComputation(
                    new PlanCalculation(policy.policyId(), zero, zero, zero, zero, zero, zero),
                    zeroPayments,
                    List.copyOf(allowedAmounts)
            );
        }

        BigDecimal deductibleRemaining = round(policy.deductibleRemaining(), rules);
        BigDecimal remainingPlanLimit = round(policy.remainingPlanLimit(), rules);
        BigDecimal totalAllowed = ZERO;
        BigDecimal totalDeductible = ZERO;
        BigDecimal totalCopay = ZERO;
        BigDecimal totalCoinsurance = ZERO;
        BigDecimal totalPayment = ZERO;
        List<BigDecimal> linePayments = new ArrayList<>();
        boolean copayAppliedForClaim = false;

        for (BigDecimal lineAllowedAmount : allowedAmounts) {
            BigDecimal allowed = round(lineAllowedAmount, rules);
            BigDecimal deductibleApplied = deductibleRemaining.min(allowed);
            deductibleRemaining = deductibleRemaining.subtract(deductibleApplied);
            BigDecimal afterDeductible = allowed.subtract(deductibleApplied);

            boolean applyCopay = rules.copayApplication() == CobRules.CopayApplication.PER_PROCEDURE
                    || !copayAppliedForClaim;
            BigDecimal copayApplied = applyCopay
                    ? round(policy.copay(), rules).min(afterDeductible)
                    : ZERO;
            if (applyCopay && copayApplied.signum() > 0) {
                copayAppliedForClaim = true;
            }

            BigDecimal coinsuranceBase = afterDeductible.subtract(copayApplied);
            BigDecimal coinsuranceApplied = round(
                    coinsuranceBase.multiply(policy.coinsuranceRate()),
                    rules
            );
            BigDecimal theoreticalPayment = allowed
                    .subtract(deductibleApplied)
                    .subtract(copayApplied)
                    .subtract(coinsuranceApplied)
                    .max(ZERO);
            BigDecimal payment = theoreticalPayment.min(remainingPlanLimit);
            remainingPlanLimit = remainingPlanLimit.subtract(payment);

            totalAllowed = totalAllowed.add(allowed);
            totalDeductible = totalDeductible.add(deductibleApplied);
            totalCopay = totalCopay.add(copayApplied);
            totalCoinsurance = totalCoinsurance.add(coinsuranceApplied);
            totalPayment = totalPayment.add(payment);
            linePayments.add(payment);
        }

        totalAllowed = round(totalAllowed, rules);
        totalPayment = round(totalPayment, rules).min(totalAllowed);
        PlanCalculation result = new PlanCalculation(
                policy.policyId(),
                totalAllowed,
                round(totalDeductible, rules),
                round(totalCopay, rules),
                round(totalCoinsurance, rules),
                totalPayment,
                round(totalAllowed.subtract(totalPayment), rules).max(ZERO)
        );
        return new PlanComputation(result, List.copyOf(linePayments), List.copyOf(allowedAmounts));
    }

    private String validateRules(CobRules rules) {
        if (rules == null
                || rules.secondaryPaymentRule()
                != CobRules.SecondaryPaymentRule.COST_SHARE_ON_REMAINING_ELIGIBLE_EXPENSE
                || rules.costSharingRule() != CobRules.CostSharingRule.DEDUCTIBLE_THEN_COPAY_THEN_COINSURANCE
                || rules.copayApplication() == null
                || !Integer.valueOf(2).equals(rules.roundingScale())
                || rules.roundingMode() != RoundingMode.HALF_UP) {
            return "Required COB calculation, cost-sharing, copay, or rounding rules are missing or unsupported.";
        }
        return null;
    }

    private String eligibilityWarning(InsurancePolicy policy, String planType) {
        return Boolean.FALSE.equals(policy.eligibilityVerified())
                ? "The " + planType + " policy is not confirmed eligible for this claim."
                : "Eligibility for the " + planType + " policy has not been verified.";
    }

    private BigDecimal sum(List<BigDecimal> amounts, CobRules rules) {
        return round(amounts.stream().reduce(ZERO, BigDecimal::add), rules);
    }

    private BigDecimal round(BigDecimal amount, CobRules rules) {
        return amount.setScale(rules.roundingScale(), rules.roundingMode());
    }

    private PlanCalculation unknown(InsurancePolicy policy) {
        return policy == null
                ? null
                : new PlanCalculation(policy.policyId(), null, null, null, null, null, null);
    }

    private PlanCalculation unknownPrimary(CobDecision decision) {
        return decision == null ? null : unknown(decision.primaryPlan());
    }

    private PlanCalculation unknownSecondary(CobDecision decision) {
        return decision == null ? null : unknown(decision.secondaryPlan());
    }

    private CalculationResult partialManualReview(
            BigDecimal billedAmount,
            PlanCalculation primary,
            InsurancePolicy secondaryPolicy,
            String warning
    ) {
        return manualReview(billedAmount, primary, unknown(secondaryPolicy), warning);
    }

    private CalculationResult manualReview(
            BigDecimal billedAmount,
            PlanCalculation primary,
            PlanCalculation secondary,
            String warning
    ) {
        return manualReview(billedAmount, primary, secondary, List.of(warning));
    }

    private CalculationResult manualReview(
            BigDecimal billedAmount,
            PlanCalculation primary,
            PlanCalculation secondary,
            List<String> warnings
    ) {
        return new CalculationResult(
                MANUAL_REVIEW_REQUIRED,
                true,
                billedAmount,
                null,
                primary,
                secondary,
                null,
                null,
                warnings
        );
    }

    private record PreparedLine(ProcedureItem procedure, BigDecimal allowedAmount) {
    }

    private record PlanPreparation(List<PreparedLine> lines, String problem) {
    }

    private record PlanComputation(
            PlanCalculation result,
            List<BigDecimal> linePayments,
            List<BigDecimal> lineAllowedAmounts
    ) {
    }
}
