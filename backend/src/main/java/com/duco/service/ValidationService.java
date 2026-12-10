package com.duco.service;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ValidationResult;
import com.duco.model.CalculationResult;
import com.duco.model.CobDecision;
import com.duco.model.CobRules;
import com.duco.model.InsurancePolicy;
import com.duco.model.PlanCalculation;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class ValidationService {

    private static final int CURRENCY_SCALE = 2;
    private static final RoundingMode CURRENCY_ROUNDING = RoundingMode.HALF_UP;

    public ValidationResult validateClaim(
            AnalyzeClaimRequest claim,
            CobDecision cobDecision,
            CobRules rules
    ) {
        List<String> issues = new ArrayList<>();
        if (claim == null) {
            return result(List.of("Claim data is missing."));
        }
        if (isBlank(claim.patientId())) {
            issues.add("Patient ID is missing.");
        }
        if (claim.serviceDate() == null) {
            issues.add("Claim service date is missing.");
        }
        if (claim.claimAmount() == null || claim.claimAmount().signum() <= 0) {
            issues.add("Claim amount must be present and greater than zero.");
        }

        BigDecimal itemizedTotal = validateProcedureItems(claim, issues);
        if (itemizedTotal != null && claim.claimAmount() != null
                && itemizedTotal.compareTo(claim.claimAmount()) != 0) {
            issues.add("Claim total does not equal the sum of itemized procedure charges.");
        }

        if (cobDecision == null || cobDecision.manualReviewRequired()) {
            issues.add("COB decision is missing or requires manual review.");
        } else if (claim.patientId() != null) {
            if (cobDecision.primaryPlan() == null) {
                issues.add("Primary policy is missing from the COB decision.");
            } else {
                validatePolicy(cobDecision.primaryPlan(), "primary", claim, rules, issues);
            }
            if (cobDecision.secondaryPlan() != null) {
                validatePolicy(cobDecision.secondaryPlan(), "secondary", claim, rules, issues);
            }
        }

        return result(issues);
    }

    public ValidationResult validateCalculation(
            AnalyzeClaimRequest claim,
            CobDecision cobDecision,
            CalculationResult calculation
    ) {
        List<String> issues = new ArrayList<>();
        if (claim == null || cobDecision == null || calculation == null) {
            return result(List.of("Claim, COB decision, and calculation are required for reconciliation."));
        }
        if (calculation.reviewRequired()
                || calculation.status() != CalculationResult.Status.COMPLETE) {
            issues.add("Calculation is incomplete or already requires manual review.");
        }
        if (claim.claimAmount() == null || calculation.billedAmount() == null
                || claim.claimAmount().compareTo(calculation.billedAmount()) != 0) {
            issues.add("Calculation billed amount does not match the submitted claim total.");
        }
        if (calculation.primaryPlan() == null) {
            issues.add("Primary plan calculation is missing.");
        } else {
            validatePlanCalculation(
                    calculation.primaryPlan(),
                    cobDecision.primaryPlan(),
                    "primary",
                    issues
            );
        }

        PlanCalculation secondaryCalculation = calculation.secondaryPlan();
        boolean secondaryEligibilityDenied = cobDecision.secondaryPlan() != null
                && Boolean.FALSE.equals(cobDecision.secondaryPlan().eligibilityVerified());
        if (cobDecision.secondaryPlan() == null) {
            if (secondaryCalculation != null) {
                issues.add("A secondary calculation exists without a secondary policy.");
            }
        } else if (secondaryCalculation == null) {
            if (!secondaryEligibilityDenied) {
                issues.add("Secondary plan calculation is missing.");
            }
        } else {
            validatePlanCalculation(
                    secondaryCalculation,
                    cobDecision.secondaryPlan(),
                    "secondary",
                    issues
            );
        }

        if (calculation.eligibleExpense() == null
                || calculation.totalInsurerPayment() == null
                || calculation.outOfPocket() == null) {
            issues.add("Calculation totals are incomplete and cannot be reconciled.");
            return result(issues);
        }
        if (calculation.eligibleExpense().signum() < 0
                || calculation.billedAmount() == null
                || calculation.eligibleExpense().compareTo(calculation.billedAmount()) > 0) {
            issues.add("Eligible expense must be between zero and the billed amount.");
        }
        if (calculation.totalInsurerPayment().signum() < 0
                || calculation.totalInsurerPayment().compareTo(calculation.eligibleExpense()) > 0) {
            issues.add("Combined insurer payments exceed eligible expenses.");
        }

        BigDecimal expectedPayment = calculation.primaryPlan() == null
                || calculation.primaryPlan().insurerPayment() == null
                ? null
                : calculation.primaryPlan().insurerPayment();
        if (expectedPayment != null && secondaryCalculation != null
                && secondaryCalculation.insurerPayment() != null) {
            expectedPayment = expectedPayment.add(secondaryCalculation.insurerPayment());
        } else if (expectedPayment != null
                && cobDecision.secondaryPlan() != null
                && !secondaryEligibilityDenied) {
            expectedPayment = null;
        }
        if (expectedPayment == null
                || !sameCurrencyValue(expectedPayment, calculation.totalInsurerPayment())) {
            issues.add("Total insurer payment does not reconcile with the primary and secondary payments.");
        }

        BigDecimal reconciledTotal = calculation.totalInsurerPayment().add(calculation.outOfPocket());
        if (calculation.billedAmount() == null
                || !sameCurrencyValue(reconciledTotal, calculation.billedAmount())) {
            issues.add("Insurer payments and out-of-pocket amount do not reconcile to the billed total.");
        }
        return result(issues);
    }

    private BigDecimal validateProcedureItems(AnalyzeClaimRequest claim, List<String> issues) {
        if (claim.procedures() == null || claim.procedures().isEmpty()) {
            issues.add("Itemized procedure details are missing.");
            return null;
        }

        BigDecimal total = BigDecimal.ZERO;
        boolean completeTotal = true;
        for (int index = 0; index < claim.procedures().size(); index++) {
            AnalyzeClaimRequest.ProcedureRequest procedure = claim.procedures().get(index);
            if (procedure == null) {
                issues.add("Procedure item " + (index + 1) + " is missing.");
                completeTotal = false;
                continue;
            }
            if (isBlank(procedure.procedureCode())) {
                issues.add("Medical code is missing for procedure item " + (index + 1) + ".");
            }
            if (!Boolean.TRUE.equals(procedure.medicalCodeVerified())) {
                issues.add("Medical code is missing or unverified for procedure item " + (index + 1) + ".");
            }
            if (procedure.amount() == null || procedure.amount().signum() <= 0) {
                issues.add("Procedure amount must be present and greater than zero for item " + (index + 1) + ".");
                completeTotal = false;
            } else {
                total = total.add(procedure.amount());
            }
        }
        return completeTotal ? total : null;
    }

    private void validatePolicy(
            InsurancePolicy policy,
            String planType,
            AnalyzeClaimRequest claim,
            CobRules rules,
            List<String> issues
    ) {
        if (Boolean.FALSE.equals(policy.active())) {
            issues.add("The " + planType + " policy is inactive.");
        } else if (!Boolean.TRUE.equals(policy.active())) {
            issues.add("The active status of the " + planType + " policy is unverified.");
        }
        if (policy.patientId() == null || !policy.patientId().equals(claim.patientId())) {
            issues.add("The " + planType + " policy does not belong to the claim patient.");
        }
        if (policy.eligibilityVerified() == null) {
            issues.add("Eligibility for the " + planType + " policy is unverified or not confirmed.");
        }
        if (Boolean.FALSE.equals(policy.eligibilityVerified())) {
            if ("primary".equals(planType)) {
                issues.add("The primary policy is confirmed ineligible for this claim.");
            }
            return;
        }
        if (isBlank(policy.policyId())) {
            issues.add("Policy ID is missing for the " + planType + " policy.");
            return;
        }
        if (policy.effectiveFrom() == null || policy.effectiveTo() == null) {
            issues.add("Effective dates are missing for the " + planType + " policy.");
        } else if (policy.effectiveFrom().isAfter(policy.effectiveTo())) {
            issues.add("Effective dates are invalid for the " + planType + " policy.");
        } else if (claim.serviceDate() != null
                && (claim.serviceDate().isBefore(policy.effectiveFrom())
                || claim.serviceDate().isAfter(policy.effectiveTo()))) {
            issues.add("The " + planType + " policy was not effective on the service date.");
        }

        if (rules == null || rules.procedureCoverage() == null) {
            issues.add("Procedure coverage and authorization rules are unavailable.");
            return;
        }
        Map<String, CobRules.ProcedureCoverageRule> policyRules =
                rules.procedureCoverage().get(policy.policyId());
        if (policyRules == null) {
            issues.add("Procedure coverage rules are missing for the " + planType + " policy.");
            return;
        }
        if (claim.procedures() == null) {
            return;
        }
        for (AnalyzeClaimRequest.ProcedureRequest procedure : claim.procedures()) {
            if (procedure == null || isBlank(procedure.procedureCode())) {
                continue;
            }
            CobRules.ProcedureCoverageRule procedureRule = policyRules.get(procedure.procedureCode());
            if (procedureRule == null || procedureRule.covered() == null) {
                issues.add("Coverage status is missing for code '" + procedure.procedureCode()
                        + "' under the " + planType + " policy.");
                continue;
            }
            if (!procedureRule.covered()) {
                continue;
            }
            if (procedureRule.preAuthorizationRequired() == null) {
                issues.add("Authorization requirement is missing for code '" + procedure.procedureCode()
                        + "' under the " + planType + " policy.");
            } else if (procedureRule.preAuthorizationRequired()
                    && !Boolean.TRUE.equals(procedureRule.preAuthorizationApproved())) {
                issues.add("Required pre-authorization is unverified or not approved for code '"
                        + procedure.procedureCode() + "' under the " + planType + " policy.");
            }
        }
    }

    private void validatePlanCalculation(
            PlanCalculation calculation,
            InsurancePolicy policy,
            String planType,
            List<String> issues
    ) {
        if (policy == null) {
            issues.add("The " + planType + " calculation has no corresponding policy.");
            return;
        }
        if (policy.policyId() == null || !policy.policyId().equals(calculation.policyId())) {
            issues.add("The " + planType + " calculation refers to the wrong policy.");
        }
        if (calculation.allowedAmount() == null
                || calculation.deductibleApplied() == null
                || calculation.copayApplied() == null
                || calculation.coinsuranceApplied() == null
                || calculation.insurerPayment() == null
                || calculation.patientResponsibility() == null) {
            issues.add("The " + planType + " calculation contains undetermined amounts.");
            return;
        }
        if (calculation.allowedAmount().signum() < 0
                || calculation.deductibleApplied().signum() < 0
                || calculation.copayApplied().signum() < 0
                || calculation.coinsuranceApplied().signum() < 0
                || calculation.insurerPayment().signum() < 0
                || calculation.insurerPayment().compareTo(calculation.allowedAmount()) > 0) {
            issues.add("The " + planType + " payment exceeds its allowed amount.");
        }
        BigDecimal patientCostShare = calculation.deductibleApplied()
                .add(calculation.copayApplied())
                .add(calculation.coinsuranceApplied());
        if (patientCostShare.compareTo(calculation.allowedAmount()) > 0) {
            issues.add("The " + planType + " cost-sharing amounts exceed its allowed amount.");
        }
        if (calculation.insurerPayment().signum() > 0
                && (policy.remainingPlanLimit() == null
                || calculation.insurerPayment().compareTo(policy.remainingPlanLimit()) > 0)) {
            issues.add("The " + planType + " payment exceeds or lacks its plan limit.");
        }
        if (calculation.patientResponsibility().signum() < 0
                || !sameCurrencyValue(
                calculation.insurerPayment().add(calculation.patientResponsibility()),
                calculation.allowedAmount())) {
            issues.add("The " + planType + " payment does not reconcile to its allowed amount.");
        }
    }

    private ValidationResult result(List<String> issues) {
        return new ValidationResult(!issues.isEmpty(), issues);
    }

    private boolean sameCurrencyValue(BigDecimal first, BigDecimal second) {
        return first.setScale(CURRENCY_SCALE, CURRENCY_ROUNDING)
                .compareTo(second.setScale(CURRENCY_SCALE, CURRENCY_ROUNDING)) == 0;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
