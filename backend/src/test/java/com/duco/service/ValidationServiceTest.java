package com.duco.service;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ValidationResult;
import com.duco.model.CalculationResult;
import com.duco.model.CobDecision;
import com.duco.model.CobRules;
import com.duco.model.CobRules.ProcedureCoverageRule;
import com.duco.model.InsurancePolicy;
import com.duco.model.PlanCalculation;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValidationServiceTest {

    private final ValidationService validationService = new ValidationService();

    @Test
    void flagsClaimTotalMismatchAndUnverifiedMedicalCode() {
        AnalyzeClaimRequest claim = claim("101", "100", false, LocalDate.parse("2026-04-01"));

        ValidationResult result = validationService.validateClaim(
                claim,
                decision(policy("plan-a", "aarav", "subscriber", true, "2025-01-01", "2027-12-31", "50")),
                rules(Map.of("plan-a", Map.of(
                        "ACL", coverage(true, false, true)
                )))
        );

        assertTrue(result.reviewRequired());
        assertTrue(result.issues().stream().anyMatch(issue -> issue.contains("itemized procedure charges")));
        assertTrue(result.issues().stream().anyMatch(issue -> issue.contains("unverified")));
    }

    @Test
    void flagsUnverifiedEligibilityAndServiceOutsideEffectiveDates() {
        AnalyzeClaimRequest claim = claim("100", "100", true, LocalDate.parse("2026-04-01"));
        InsurancePolicy policy = policy(
                "plan-a", "aarav", "subscriber", true, "2026-05-01", "2027-12-31", "50"
        );
        policy = new InsurancePolicy(
                policy.policyId(), policy.insurer(), policy.patientId(), policy.memberRole(), policy.active(),
                null, policy.effectiveFrom(), policy.effectiveTo(), policy.deductibleRemaining(),
                policy.coinsuranceRate(), policy.copay(), policy.remainingPlanLimit()
        );

        ValidationResult result = validationService.validateClaim(
                claim,
                decision(policy),
                rules(Map.of("plan-a", Map.of("ACL", coverage(true, false, true))))
        );

        assertTrue(result.reviewRequired());
        assertTrue(result.issues().stream().anyMatch(issue -> issue.contains("Eligibility")));
        assertTrue(result.issues().stream().anyMatch(issue -> issue.contains("effective on the service date")));
    }

    @Test
    void flagsUnknownPolicyActiveStatus() {
        AnalyzeClaimRequest claim = claim("100", "100", true, LocalDate.parse("2026-04-01"));
        InsurancePolicy policy = new InsurancePolicy(
                "plan-a",
                "Insurer1",
                "aarav",
                "subscriber",
                (Boolean) null,
                true,
                LocalDate.parse("2025-01-01"),
                LocalDate.parse("2027-12-31"),
                BigDecimal.ZERO,
                new BigDecimal("0.2"),
                BigDecimal.ZERO,
                new BigDecimal("100000")
        );

        ValidationResult result = validationService.validateClaim(
                claim,
                decision(policy),
                rules(Map.of("plan-a", Map.of("ACL", coverage(true, false, true))))
        );

        assertTrue(result.reviewRequired());
        assertTrue(result.issues().stream().anyMatch(issue -> issue.contains("active status")));
    }

    @Test
    void flagsMissingPreAuthorizationRequirement() {
        AnalyzeClaimRequest claim = claim("100", "100", true, LocalDate.parse("2026-04-01"));

        ValidationResult result = validationService.validateClaim(
                claim,
                decision(policy("plan-a", "aarav", "subscriber", true, "2025-01-01", "2027-12-31", "50")),
                rules(Map.of("plan-a", Map.of("ACL", coverage(true, null, null))))
        );

        assertTrue(result.reviewRequired());
        assertTrue(result.issues().stream().anyMatch(issue -> issue.contains("Authorization requirement is missing")));
    }

    @Test
    void flagsPlanAndCombinedPaymentCaps() {
        AnalyzeClaimRequest claim = claim("100", "100", true, LocalDate.parse("2026-04-01"));
        InsurancePolicy primary = policy("plan-a", "aarav", "subscriber", true, "2025-01-01", "2027-12-31", "50");
        InsurancePolicy secondary = policy("plan-b", "aarav", "dependent", true, "2025-01-01", "2027-12-31", "30");
        CobDecision decision = new CobDecision(primary, secondary, "test", List.of(), false);
        CalculationResult calculation = new CalculationResult(
                CalculationResult.Status.COMPLETE,
                false,
                new BigDecimal("100.00"),
                new BigDecimal("80.00"),
                planCalculation("plan-a", "70", "60", "10"),
                planCalculation("plan-b", "30", "30", "0"),
                new BigDecimal("90.00"),
                new BigDecimal("10.00"),
                List.of()
        );

        ValidationResult result = validationService.validateCalculation(claim, decision, calculation);

        assertTrue(result.reviewRequired());
        assertTrue(result.issues().stream().anyMatch(issue -> issue.contains("plan limit")));
        assertTrue(result.issues().stream().anyMatch(issue -> issue.contains("eligible expenses")));
    }

    @Test
    void flagsCalculationTotalsThatDoNotReconcile() {
        AnalyzeClaimRequest claim = claim("100", "100", true, LocalDate.parse("2026-04-01"));
        InsurancePolicy primary = policy("plan-a", "aarav", "subscriber", true, "2025-01-01", "2027-12-31", "100");
        CalculationResult calculation = new CalculationResult(
                CalculationResult.Status.COMPLETE,
                false,
                new BigDecimal("100.00"),
                new BigDecimal("100.00"),
                planCalculation("plan-a", "100", "50", "50"),
                null,
                new BigDecimal("60.00"),
                new BigDecimal("40.00"),
                List.of()
        );

        ValidationResult result = validationService.validateCalculation(
                claim,
                decision(primary),
                calculation
        );

        assertTrue(result.reviewRequired());
        assertTrue(result.issues().stream().anyMatch(issue -> issue.contains("does not reconcile")));
    }

    @Test
    void acceptsValidClaimAndReconciledCalculation() {
        AnalyzeClaimRequest claim = claim("100", "100", true, LocalDate.parse("2026-04-01"));
        InsurancePolicy primary = policy("plan-a", "aarav", "subscriber", true, "2025-01-01", "2027-12-31", "100");
        CobDecision decision = decision(primary);
        CobRules rules = rules(Map.of("plan-a", Map.of("ACL", coverage(true, false, null))));
        CalculationResult calculation = new CalculationResult(
                CalculationResult.Status.COMPLETE,
                false,
                new BigDecimal("100.00"),
                new BigDecimal("100.00"),
                planCalculation("plan-a", "100", "80", "20"),
                null,
                new BigDecimal("80.00"),
                new BigDecimal("20.00"),
                List.of()
        );

        assertFalse(validationService.validateClaim(claim, decision, rules).reviewRequired());
        assertFalse(validationService.validateCalculation(claim, decision, calculation).reviewRequired());
    }

    private AnalyzeClaimRequest claim(
            String billedAmount,
            String procedureAmount,
            Boolean codeVerified,
            LocalDate serviceDate
    ) {
        return new AnalyzeClaimRequest(
                "aarav",
                "Aarav Sen",
                "medical",
                "Complete ACL tear",
                true,
                serviceDate,
                new BigDecimal(billedAmount),
                List.of(new AnalyzeClaimRequest.ProcedureRequest(
                        "ACL",
                        "ACL reconstruction",
                        codeVerified,
                        new BigDecimal(procedureAmount)
                ))
        );
    }

    private InsurancePolicy policy(
            String policyId,
            String patientId,
            String role,
            boolean eligible,
            String effectiveFrom,
            String effectiveTo,
            String remainingPlanLimit
    ) {
        return new InsurancePolicy(
                policyId,
                policyId,
                patientId,
                role,
                true,
                eligible,
                LocalDate.parse(effectiveFrom),
                LocalDate.parse(effectiveTo),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal(remainingPlanLimit)
        );
    }

    private CobDecision decision(InsurancePolicy primary) {
        return new CobDecision(primary, null, "test", List.of(), false);
    }

    private CobRules rules(Map<String, Map<String, ProcedureCoverageRule>> procedureCoverage) {
        return new CobRules(
                "subscriber",
                "dependent",
                CobRules.PrimaryPlanRule.SUBSCRIBER_PRIMARY,
                CobRules.SecondaryPaymentRule.COST_SHARE_ON_REMAINING_ELIGIBLE_EXPENSE,
                CobRules.CostSharingRule.DEDUCTIBLE_THEN_COPAY_THEN_COINSURANCE,
                CobRules.CopayApplication.PER_PROCEDURE,
                2,
                RoundingMode.HALF_UP,
                procedureCoverage
        );
    }

    private ProcedureCoverageRule coverage(
            boolean covered,
            Boolean preAuthorizationRequired,
            Boolean preAuthorizationApproved
    ) {
        return new ProcedureCoverageRule(
                covered,
                covered ? new BigDecimal("100.00") : null,
                preAuthorizationRequired,
                preAuthorizationApproved
        );
    }

    private PlanCalculation planCalculation(
            String policyId,
            String allowedAmount,
            String insurerPayment,
            String patientResponsibility
    ) {
        return new PlanCalculation(
                policyId,
                new BigDecimal(allowedAmount),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal(insurerPayment),
                new BigDecimal(patientResponsibility)
        );
    }
}
