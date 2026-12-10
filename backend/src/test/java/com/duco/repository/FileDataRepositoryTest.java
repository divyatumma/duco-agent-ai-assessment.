package com.duco.repository;

import com.duco.model.CobRules;
import com.duco.model.InsurancePolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileDataRepositoryTest {

    @TempDir
    Path tempDirectory;

    @Test
    void mapsPolicyCsvRowsToInsurancePolicies() throws IOException {
        Path csvFile = tempDirectory.resolve("policies.csv");
        Files.writeString(csvFile, """
                policyId,insurer,patientId,memberRole,active,eligibilityVerified,effectiveFrom,effectiveTo,deductibleRemaining,coinsuranceRate,copay,remainingPlanLimit
                plan-a,Insurer1,priya,primary,true,true,2025-01-01,2027-12-31,12000.00,0.2,100.00,50000.00
                """);
        FileDataRepository repository = repositoryFor(csvFile);

        List<InsurancePolicy> policies = repository.findPolicies();

        assertEquals(List.of(new InsurancePolicy(
                "plan-a",
                "Insurer1",
                "priya",
                "primary",
                true,
                true,
                LocalDate.parse("2025-01-01"),
                LocalDate.parse("2027-12-31"),
                new BigDecimal("12000.00"),
                new BigDecimal("0.2"),
                new BigDecimal("100.00"),
                new BigDecimal("50000.00")
        )), policies);
    }

    @Test
    void rejectsCoinsuranceRatesOutsideZeroToOne() throws IOException {
        Path csvFile = tempDirectory.resolve("policies.csv");
        Files.writeString(csvFile, """
                policyId,insurer,patientId,memberRole,active,eligibilityVerified,effectiveFrom,effectiveTo,deductibleRemaining,coinsuranceRate,copay,remainingPlanLimit
                plan-a,Insurer1,priya,primary,true,true,2025-01-01,2027-12-31,12000,1.2,0,50000
                """);
        FileDataRepository repository = repositoryFor(csvFile);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                repository::findPolicies
        );

        assertTrue(exception.getMessage().contains("coinsuranceRate"));
    }

    @Test
    void preservesMissingBenefitTermsAsUnknown() throws IOException {
        Path csvFile = tempDirectory.resolve("policies.csv");
        Files.writeString(csvFile, """
                policyId,insurer,patientId,memberRole,active,eligibilityVerified,effectiveFrom,effectiveTo,deductibleRemaining,coinsuranceRate,copay,remainingPlanLimit
                plan-a,Insurer1,priya,primary,true,,,,,,,
                """);

        InsurancePolicy policy = repositoryFor(csvFile).findPolicies().get(0);

        assertNull(policy.eligibilityVerified());
        assertNull(policy.effectiveFrom());
        assertNull(policy.effectiveTo());
        assertNull(policy.deductibleRemaining());
        assertNull(policy.coinsuranceRate());
        assertNull(policy.copay());
        assertNull(policy.remainingPlanLimit());
    }

    @Test
    void preservesMissingActiveStatusAsUnknown() throws IOException {
        Path csvFile = tempDirectory.resolve("policies.csv");
        Files.writeString(csvFile, """
                policyId,insurer,patientId,memberRole,active,eligibilityVerified,effectiveFrom,effectiveTo,deductibleRemaining,coinsuranceRate,copay,remainingPlanLimit,memberId,policyNumber
                app-plan-a,Insurer1,app-patient-priya,primary,,,,,,,,,,
                """);

        InsurancePolicy policy = repositoryFor(csvFile).findPolicies().get(0);

        assertNull(policy.active());
    }

    @Test
    void loadsMockBenefitTermsForAllAssessmentMembershipsWithoutInventedIdentifiers() {
        FileDataRepository repository = new FileDataRepository(
                new DefaultResourceLoader(),
                new ObjectMapper().findAndRegisterModules(),
                "classpath:data/policies.csv",
                "classpath:data/coverage_rules.json"
        );

        List<InsurancePolicy> policies = repository.findPolicies();

        assertEquals(4, policies.size());
        for (InsurancePolicy policy : policies) {
            assertEquals(Boolean.TRUE, policy.active());
            assertEquals(Boolean.TRUE, policy.eligibilityVerified());
            assertNotNull(policy.effectiveFrom());
            assertNotNull(policy.effectiveTo());
            assertNotNull(policy.deductibleRemaining());
            assertNotNull(policy.coinsuranceRate());
            assertNotNull(policy.copay());
            assertNotNull(policy.remainingPlanLimit());
            assertNull(policy.memberId());
            assertNull(policy.policyNumber());
        }
    }

    @Test
    void rejectsMissingPolicyFile() {
        Path missingFile = tempDirectory.resolve("missing-policies.csv");

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> repositoryFor(missingFile).findPolicies()
        );

        assertTrue(exception.getMessage().contains("Policy data file not found"));
    }

    @Test
    void rejectsIncompletePolicyCsvHeaders() throws IOException {
        Path csvFile = tempDirectory.resolve("policies-incomplete.csv");
        Files.writeString(csvFile, "policyId,insurer,patientId\n");

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> repositoryFor(csvFile).findPolicies()
        );

        assertTrue(exception.getMessage().contains("missing required headers"));
    }

    @Test
    void rejectsMalformedPolicyCsvSyntax() throws IOException {
        Path csvFile = tempDirectory.resolve("policies-malformed.csv");
        Files.writeString(csvFile, """
                policyId,insurer,patientId,memberRole,active,eligibilityVerified,effectiveFrom,effectiveTo,deductibleRemaining,coinsuranceRate,copay,remainingPlanLimit
                "unterminated
                """);

        UncheckedIOException exception = assertThrows(
                UncheckedIOException.class,
                () -> repositoryFor(csvFile).findPolicies()
        );

        assertNotNull(exception.getCause());
    }

    @Test
    void rejectsMissingCobRulesFile() {
        Path missingFile = tempDirectory.resolve("missing-rules.json");

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> repositoryForRules(missingFile).loadCobRules()
        );

        assertTrue(exception.getMessage().contains("COB rules file not found"));
    }

    @Test
    void rejectsMalformedCobRulesJson() throws IOException {
        Path rulesFile = tempDirectory.resolve("rules-malformed.json");
        Files.writeString(rulesFile, "{ invalid");

        assertThrows(UncheckedIOException.class, () -> repositoryForRules(rulesFile).loadCobRules());
    }

    @Test
    void rejectsIncompleteCobRulesJson() throws IOException {
        Path rulesFile = tempDirectory.resolve("rules-incomplete.json");
        Files.writeString(rulesFile, "{}");

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> repositoryForRules(rulesFile).loadCobRules()
        );

        assertTrue(exception.getMessage().contains("subscriberRole"));
    }

    @Test
    void requiresCobRulesToLabelMockAssumptions() throws IOException {
        Path rulesFile = tempDirectory.resolve("rules-without-assumption-label.json");
        Files.writeString(rulesFile, """
                {
                  "subscriberRole": "primary",
                  "dependentRole": "dependent",
                  "primaryPlanRule": "SUBSCRIBER_PRIMARY",
                  "secondaryPaymentRule": "COST_SHARE_ON_REMAINING_ELIGIBLE_EXPENSE",
                  "costSharingRule": "DEDUCTIBLE_THEN_COPAY_THEN_COINSURANCE",
                  "copayApplication": "PER_PROCEDURE",
                  "roundingScale": 2,
                  "roundingMode": "HALF_UP",
                  "procedureCoverage": {}
                }
                """);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> repositoryForRules(rulesFile).loadCobRules()
        );

        assertTrue(exception.getMessage().contains("assumptionLabel"));
    }

    @Test
    void loadsConfiguredCobRules() {
        FileDataRepository repository = new FileDataRepository(
                new DefaultResourceLoader(),
                new ObjectMapper(),
                "classpath:data/policies.csv",
                "classpath:data/coverage_rules.json"
        );

        CobRules rules = repository.loadCobRules();

        assertEquals("primary", rules.subscriberRole());
        assertEquals("dependent", rules.dependentRole());
        assertEquals(CobRules.PrimaryPlanRule.SUBSCRIBER_PRIMARY, rules.primaryPlanRule());
        assertEquals(
                CobRules.SecondaryPaymentRule.COST_SHARE_ON_REMAINING_ELIGIBLE_EXPENSE,
                rules.secondaryPaymentRule()
        );
        assertEquals(
                CobRules.CostSharingRule.DEDUCTIBLE_THEN_COPAY_THEN_COINSURANCE,
                rules.costSharingRule()
        );
        assertEquals(CobRules.CopayApplication.PER_PROCEDURE, rules.copayApplication());
        assertEquals(2, rules.roundingScale());
        assertEquals(RoundingMode.HALF_UP, rules.roundingMode());
        assertTrue(rules.assumptionLabel().contains("MOCK ASSESSMENT ASSUMPTIONS"));
        assertEquals(4, rules.procedureCoverage().get("APP-GENERATED-PLAN-A").size());
        assertEquals(
                new BigDecimal("300000.00"),
                rules.procedureCoverage().get("APP-GENERATED-PLAN-A")
                        .get("29888").allowedAmount()
        );
        assertTrue(rules.procedureCoverage().get("APP-GENERATED-PLAN-B")
                .get("29888").preAuthorizationRequired());
        assertEquals(Boolean.FALSE, rules.procedureCoverage().get("APP-GENERATED-PLAN-B")
                .get("29888").preAuthorizationApproved());
    }

    private FileDataRepository repositoryFor(Path csvFile) {
        return new FileDataRepository(
                new DefaultResourceLoader(),
                new ObjectMapper(),
                csvFile.toUri().toString(),
                "classpath:data/coverage_rules.json"
        );
    }

    private FileDataRepository repositoryForRules(Path rulesFile) {
        return new FileDataRepository(
                new DefaultResourceLoader(),
                new ObjectMapper(),
                "classpath:data/policies.csv",
                rulesFile.toUri().toString()
        );
    }
}
