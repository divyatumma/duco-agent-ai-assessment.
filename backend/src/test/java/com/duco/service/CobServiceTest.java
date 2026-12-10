package com.duco.service;

import com.duco.dto.CobResultResponse;
import com.duco.model.CobDecision;
import com.duco.model.CobRules;
import com.duco.model.InsurancePolicy;
import com.duco.repository.FileDataRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CobServiceTest {

    @Test
    void derivesSubscriberPrimaryForBothMembersFromPolicyRoles() {
        FileDataRepository repository = repositoryWithRule(CobRules.PrimaryPlanRule.SUBSCRIBER_PRIMARY);
        CobService service = new CobService(repository);
        List<InsurancePolicy> policies = List.of(
                policy("plan-a-priya", "priya", "subscriber", true),
                policy("plan-a-aarav", "aarav", "dependent", true),
                policy("plan-b-aarav", "aarav", "subscriber", true),
                policy("plan-b-priya", "priya", "dependent", true)
        );

        CobDecision aaravDecision = service.determinePrimaryPlan("aarav", policies);
        CobDecision priyaDecision = service.determinePrimaryPlan("priya", policies);

        assertEquals("plan-b-aarav", aaravDecision.primaryPlan().policyId());
        assertEquals("plan-a-aarav", aaravDecision.secondaryPlan().policyId());
        assertEquals("plan-a-priya", priyaDecision.primaryPlan().policyId());
        assertEquals("plan-b-priya", priyaDecision.secondaryPlan().policyId());
        assertFalse(aaravDecision.manualReviewRequired());
        assertFalse(priyaDecision.manualReviewRequired());
    }

    @Test
    void returnsTypedPayerOrderForPatientFromConfiguredPolicyData() {
        FileDataRepository repository = repositoryWithRule(CobRules.PrimaryPlanRule.SUBSCRIBER_PRIMARY);
        List<InsurancePolicy> policies = List.of(
                policy("plan-a-aarav", "aarav", "dependent", true),
                policy("plan-b-aarav", "aarav", "subscriber", true)
        );
        when(repository.findPolicies()).thenReturn(policies);

        CobResultResponse result = new CobService(repository).determine("aarav");

        assertEquals("plan-b-aarav", result.primaryPlan().policyId());
        assertEquals("plan-a-aarav", result.secondaryPlan().policyId());
        assertFalse(result.reviewRequired());
    }

    @Test
    void followsConfiguredDependentPrimaryRule() {
        CobService service = new CobService(repositoryWithRule(CobRules.PrimaryPlanRule.DEPENDENT_PRIMARY));
        List<InsurancePolicy> policies = List.of(
                policy("plan-a", "aarav", "subscriber", true),
                policy("plan-b", "aarav", "dependent", true)
        );

        CobDecision decision = service.determinePrimaryPlan("aarav", policies);

        assertEquals("plan-b", decision.primaryPlan().policyId());
        assertEquals("plan-a", decision.secondaryPlan().policyId());
    }

    @Test
    void requiresManualReviewWhenRolesCannotDetermineOrder() {
        CobService service = new CobService(repositoryWithRule(CobRules.PrimaryPlanRule.SUBSCRIBER_PRIMARY));
        List<InsurancePolicy> policies = List.of(
                policy("plan-a", "aarav", "subscriber", true),
                policy("plan-b", "aarav", "subscriber", true)
        );

        CobDecision decision = service.determinePrimaryPlan("aarav", policies);

        assertTrue(decision.manualReviewRequired());
        assertNull(decision.primaryPlan());
        assertNull(decision.secondaryPlan());
        assertTrue(decision.reason().contains("Multiple active policies"));
    }

    @Test
    void requiresManualReviewWhenPatientHasNoActiveCoverage() {
        CobService service = new CobService(repositoryWithRule(CobRules.PrimaryPlanRule.SUBSCRIBER_PRIMARY));

        CobDecision decision = service.determinePrimaryPlan(
                "aarav",
                List.of(policy("plan-a", "aarav", "subscriber", false))
        );

        assertTrue(decision.manualReviewRequired());
        assertTrue(decision.warnings().contains("Inactive policies were excluded from COB determination."));
    }

    @Test
    void requiresManualReviewWhenNoPolicyRecordsAreFound() {
        CobService service = new CobService(repositoryWithPolicies(List.of()));

        CobResultResponse result = service.determine("patient-under-test");

        assertTrue(result.reviewRequired());
        assertNull(result.primaryPlan());
        assertNull(result.secondaryPlan());
        assertTrue(result.reason().contains("No policy records were found"));
    }

    @Test
    void rejectsBlankPatientIdBeforeLoadingPolicies() {
        FileDataRepository repository = mock(FileDataRepository.class);
        CobService service = new CobService(repository);

        assertThrows(IllegalArgumentException.class, () -> service.determine(" "));
        verifyNoInteractions(repository);
    }

    private FileDataRepository repositoryWithRule(CobRules.PrimaryPlanRule primaryPlanRule) {
        FileDataRepository repository = mock(FileDataRepository.class);
        when(repository.loadCobRules())
                .thenReturn(new CobRules(
                        "subscriber",
                        "dependent",
                        primaryPlanRule,
                        CobRules.SecondaryPaymentRule.COST_SHARE_ON_REMAINING_ELIGIBLE_EXPENSE,
                        CobRules.CostSharingRule.DEDUCTIBLE_THEN_COPAY_THEN_COINSURANCE,
                        CobRules.CopayApplication.PER_PROCEDURE,
                        2,
                        RoundingMode.HALF_UP,
                        Map.of()
                ));
        return repository;
    }

    private FileDataRepository repositoryWithPolicies(List<InsurancePolicy> policies) {
        FileDataRepository repository =
                repositoryWithRule(CobRules.PrimaryPlanRule.SUBSCRIBER_PRIMARY);
        when(repository.findPolicies()).thenReturn(policies);
        return repository;
    }

    private InsurancePolicy policy(String policyId, String patientId, String role, boolean active) {
        return new InsurancePolicy(
                policyId,
                policyId,
                patientId,
                role,
                active,
                true,
                LocalDate.parse("2025-01-01"),
                LocalDate.parse("2027-12-31"),
                BigDecimal.ZERO,
                new BigDecimal("0.2"),
                BigDecimal.ZERO,
                new BigDecimal("100000")
        );
    }
}
