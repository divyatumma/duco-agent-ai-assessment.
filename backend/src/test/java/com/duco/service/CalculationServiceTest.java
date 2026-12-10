package com.duco.service;

import com.duco.model.CalculationResult;
import com.duco.model.CobDecision;
import com.duco.model.CobRules;
import com.duco.model.CobRules.ProcedureCoverageRule;
import com.duco.model.InsurancePolicy;
import com.duco.dto.AnalyzeClaimRequest;
import com.duco.repository.FileDataRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CalculationServiceTest {

    @Test
    void appliesEachPlansOwnCostSharingToTheRemainingEligibleExpense() {
        InsurancePolicy primary = policy("plan-a", "primary", "20000", "0.20", "0", "1000000");
        InsurancePolicy secondary = policy("plan-b", "dependent", "0", "0.10", "10000", "1000000");
        CalculationService service = service(rules(
                coverage(true, "450000", true, true),
                coverage(true, "450000", false, null)
        ));

        CalculationResult result = service.calculate(
                claim("450000", procedure("ACL", "ACL reconstruction", "450000")),
                decision(primary, secondary)
        );

        assertEquals(CalculationResult.Status.COMPLETE, result.status());
        assertFalse(result.reviewRequired());
        assertEquals(new BigDecimal("344000.00"), result.primaryPlan().insurerPayment());
        assertEquals(new BigDecimal("86400.00"), result.secondaryPlan().insurerPayment());
        assertEquals(new BigDecimal("430400.00"), result.totalInsurerPayment());
        assertEquals(new BigDecimal("19600.00"), result.outOfPocket());
        assertTrue(result.totalInsurerPayment().compareTo(result.eligibleExpense()) <= 0);
    }

    @Test
    void returnsPrimaryCalculationButLeavesSecondaryUndeterminedWhenItsTermsAreMissing() {
        InsurancePolicy primary = policy("plan-a", "primary", "20000", "0.20", "0", "1000000");
        InsurancePolicy secondary = policy("plan-b", "dependent", "0", null, "10000", "1000000");
        CalculationService service = service(rules(
                coverage(true, "450000", false, null),
                coverage(true, "450000", false, null)
        ));

        CalculationResult result = service.calculate(
                claim("450000", procedure("ACL", "ACL reconstruction", "450000")),
                decision(primary, secondary)
        );

        assertEquals(CalculationResult.Status.MANUAL_REVIEW_REQUIRED, result.status());
        assertEquals(new BigDecimal("344000.00"), result.primaryPlan().insurerPayment());
        assertNull(result.secondaryPlan().insurerPayment());
        assertNull(result.totalInsurerPayment());
        assertNull(result.outOfPocket());
    }

    @Test
    void requiresManualReviewWhenPrimaryEligibilityIsUnverified() {
        InsurancePolicy primary = new InsurancePolicy(
                "plan-a", "Insurer1", "aarav", "primary", true,
                null, LocalDate.parse("2025-01-01"), LocalDate.parse("2027-12-31"),
                new BigDecimal("20000"), new BigDecimal("0.20"),
                BigDecimal.ZERO, new BigDecimal("1000000")
        );
        CalculationService service = service(rules(
                coverage(true, "450000", false, null),
                null
        ));

        CalculationResult result = service.calculate(
                claim("450000", procedure("ACL", "ACL reconstruction", "450000")),
                decision(primary, null)
        );

        assertEquals(CalculationResult.Status.MANUAL_REVIEW_REQUIRED, result.status());
        assertNull(result.primaryPlan().insurerPayment());
        assertTrue(result.warnings().get(0).contains("Eligibility"));
    }

    @Test
    void treatsConfirmedExclusionAsUncoveredWithoutInventingBenefitTerms() {
        InsurancePolicy primary = policy("plan-a", "primary", null, null, null, null);
        CalculationService service = service(rules(
                coverage(false, null, null, null),
                null
        ));

        CalculationResult result = service.calculate(
                claim("1000", procedure("EXCLUDED", "Excluded service", "1000")),
                decision(primary, null)
        );

        assertEquals(CalculationResult.Status.COMPLETE, result.status());
        assertEquals(new BigDecimal("0.00"), result.primaryPlan().insurerPayment());
        assertEquals(new BigDecimal("1000.00"), result.outOfPocket());
    }

    @Test
    void roundsCoinsuranceUsingConfiguredHalfUpMode() {
        InsurancePolicy primary = policy("plan-a", "primary", "0", "0.50", "0", "100");
        CalculationService service = service(rules(
                coverage(true, "1.01", false, null),
                null
        ));

        CalculationResult result = service.calculate(
                claim("1.01", procedure("PT", "Therapy", "1.01")),
                decision(primary, null)
        );

        assertEquals(new BigDecimal("0.51"), result.primaryPlan().coinsuranceApplied());
        assertEquals(new BigDecimal("0.50"), result.primaryPlan().insurerPayment());
        assertEquals(new BigDecimal("0.51"), result.outOfPocket());
    }

    @Test
    void capsPrimaryPaymentAtItsRemainingPlanLimit() {
        InsurancePolicy primary = policy("plan-a", "primary", "20000", "0.20", "0", "200000");
        CalculationService service = service(rules(
                coverage(true, "450000", false, null),
                null
        ));

        CalculationResult result = service.calculate(
                claim("450000", procedure("ACL", "ACL reconstruction", "450000")),
                decision(primary, null)
        );

        assertEquals(new BigDecimal("200000.00"), result.primaryPlan().insurerPayment());
        assertEquals(new BigDecimal("250000.00"), result.outOfPocket());
    }

    @Test
    void requiresManualReviewWhenRequiredPreAuthorizationIsNotConfirmed() {
        InsurancePolicy primary = policy("plan-a", "primary", "0", "0.20", "0", "1000000");
        CalculationService service = service(rules(
                coverage(true, "450000", true, false),
                null
        ));

        CalculationResult result = service.calculate(
                claim("450000", procedure("ACL", "ACL reconstruction", "450000")),
                decision(primary, null)
        );

        assertEquals(CalculationResult.Status.MANUAL_REVIEW_REQUIRED, result.status());
        assertNull(result.primaryPlan().insurerPayment());
        assertTrue(result.warnings().get(0).contains("pre-authorization"));
    }

    @Test
    void appliesConfiguredPerClaimCopayOnlyOnce() {
        InsurancePolicy primary = policy("plan-a", "primary", "0", "0", "0.75", "100");
        CobRules rules = rules(
                coverage(true, "1", false, null),
                null,
                CobRules.CopayApplication.PER_CLAIM
        );
        CalculationService service = service(rules);

        CalculationResult result = service.calculate(
                claim(
                        "2",
                        procedure("ACL", "First service", "1"),
                        procedure("PT", "Second service", "1")
                ),
                decision(primary, null)
        );

        assertEquals(new BigDecimal("1.25"), result.primaryPlan().insurerPayment());
        assertEquals(new BigDecimal("0.75"), result.primaryPlan().copayApplied());
    }

    @Test
    void doesNotInventPaymentAmountsWithoutAResolvedCobDecision() {
        FileDataRepository repository = new FileDataRepository(
                new DefaultResourceLoader(),
                new ObjectMapper().findAndRegisterModules(),
                "classpath:data/policies.csv",
                "classpath:data/coverage_rules.json"
        );
        CalculationService service = new CalculationService(repository, new ValidationService());
        AnalyzeClaimRequest claim = new AnalyzeClaimRequest(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                new BigDecimal("450000.00"),
                null,
                List.of(
                        new AnalyzeClaimRequest.ProcedureRequest(
                                null, null, null, new BigDecimal("350000.00")),
                        new AnalyzeClaimRequest.ProcedureRequest(
                                null, null, null, new BigDecimal("100000.00"))
                ),
                null,
                null,
                null
        );
        CobDecision unresolvedDecision = new CobDecision(
                null,
                null,
                "No verified policy data is available.",
                List.of(),
                true
        );

        CalculationResult result = service.calculate(claim, unresolvedDecision);

        assertEquals(CalculationResult.Status.MANUAL_REVIEW_REQUIRED, result.status());
        assertEquals(new BigDecimal("450000.00"), result.billedAmount());
        assertNull(result.eligibleExpense());
        assertNull(result.primaryPlan());
        assertNull(result.secondaryPlan());
        assertNull(result.totalInsurerPayment());
        assertNull(result.outOfPocket());
    }

    private CalculationService service(CobRules rules) {
        FileDataRepository repository = mock(FileDataRepository.class);
        when(repository.loadCobRules()).thenReturn(rules);
        return new CalculationService(repository, new ValidationService());
    }

    private AnalyzeClaimRequest claim(String billedAmount, AnalyzeClaimRequest.ProcedureRequest... procedures) {
        return new AnalyzeClaimRequest(
                "aarav",
                "Aarav Sen",
                "medical",
                "Complete ACL tear",
                true,
                LocalDate.parse("2026-04-01"),
                new BigDecimal(billedAmount),
                List.of(procedures)
        );
    }

    private AnalyzeClaimRequest.ProcedureRequest procedure(String code, String description, String amount) {
        return new AnalyzeClaimRequest.ProcedureRequest(
                code,
                description,
                true,
                new BigDecimal(amount)
        );
    }

    private CobRules rules(
            ProcedureCoverageRule primaryCoverage,
            ProcedureCoverageRule secondaryCoverage
    ) {
        return rules(primaryCoverage, secondaryCoverage, CobRules.CopayApplication.PER_PROCEDURE);
    }

    private CobRules rules(
            ProcedureCoverageRule primaryCoverage,
            ProcedureCoverageRule secondaryCoverage,
            CobRules.CopayApplication copayApplication
    ) {
        ProcedureCoverageRule excluded = coverage(false, null, null, null);
        Map<String, Map<String, ProcedureCoverageRule>> coverageByPolicy = Map.of(
                "plan-a", Map.of(
                        "ACL", primaryCoverage == null ? excluded : primaryCoverage,
                        "PT", primaryCoverage == null ? excluded : primaryCoverage,
                        "EXCLUDED", primaryCoverage == null ? excluded : primaryCoverage
                ),
                "plan-b", Map.of(
                        "ACL", secondaryCoverage == null ? excluded : secondaryCoverage,
                        "PT", secondaryCoverage == null ? excluded : secondaryCoverage,
                        "EXCLUDED", secondaryCoverage == null ? excluded : secondaryCoverage
                )
        );
        return new CobRules(
                "subscriber",
                "dependent",
                CobRules.PrimaryPlanRule.SUBSCRIBER_PRIMARY,
                CobRules.SecondaryPaymentRule.COST_SHARE_ON_REMAINING_ELIGIBLE_EXPENSE,
                CobRules.CostSharingRule.DEDUCTIBLE_THEN_COPAY_THEN_COINSURANCE,
                copayApplication,
                2,
                RoundingMode.HALF_UP,
                coverageByPolicy
        );
    }

    private ProcedureCoverageRule coverage(
            boolean covered,
            String allowedAmount,
            Boolean preAuthorizationRequired,
            Boolean preAuthorizationApproved
    ) {
        return new ProcedureCoverageRule(
                covered,
                allowedAmount == null ? null : new BigDecimal(allowedAmount),
                preAuthorizationRequired,
                preAuthorizationApproved
        );
    }

    private InsurancePolicy policy(
            String policyId,
            String role,
            String deductible,
            String coinsurance,
            String copay,
            String planLimit
    ) {
        return new InsurancePolicy(
                policyId,
                policyId,
                "aarav",
                role,
                true,
                true,
                LocalDate.parse("2025-01-01"),
                LocalDate.parse("2027-12-31"),
                decimal(deductible),
                decimal(coinsurance),
                decimal(copay),
                decimal(planLimit)
        );
    }

    private BigDecimal decimal(String value) {
        return value == null ? null : new BigDecimal(value);
    }

    private CobDecision decision(InsurancePolicy primary, InsurancePolicy secondary) {
        return new CobDecision(primary, secondary, "Test COB decision", List.of(), false);
    }
}
