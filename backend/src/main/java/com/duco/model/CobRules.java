package com.duco.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

public record CobRules(
        String subscriberRole,
        String dependentRole,
        PrimaryPlanRule primaryPlanRule,
        SecondaryPaymentRule secondaryPaymentRule,
        CostSharingRule costSharingRule,
        CopayApplication copayApplication,
        Integer roundingScale,
        RoundingMode roundingMode,
        Map<String, Map<String, ProcedureCoverageRule>> procedureCoverage,
        String assumptionLabel
) {

    public CobRules(
            String subscriberRole,
            String dependentRole,
            PrimaryPlanRule primaryPlanRule,
            SecondaryPaymentRule secondaryPaymentRule,
            CostSharingRule costSharingRule,
            CopayApplication copayApplication,
            Integer roundingScale,
            RoundingMode roundingMode,
            Map<String, Map<String, ProcedureCoverageRule>> procedureCoverage
    ) {
        this(
                subscriberRole,
                dependentRole,
                primaryPlanRule,
                secondaryPaymentRule,
                costSharingRule,
                copayApplication,
                roundingScale,
                roundingMode,
                procedureCoverage,
                null
        );
    }

    public enum PrimaryPlanRule {
        SUBSCRIBER_PRIMARY,
        DEPENDENT_PRIMARY
    }

    public enum SecondaryPaymentRule {
        COST_SHARE_ON_REMAINING_ELIGIBLE_EXPENSE
    }

    public enum CostSharingRule {
        DEDUCTIBLE_THEN_COPAY_THEN_COINSURANCE
    }

    public enum CopayApplication {
        PER_CLAIM,
        PER_PROCEDURE
    }

    public record ProcedureCoverageRule(
            Boolean covered,
            BigDecimal allowedAmount,
            Boolean preAuthorizationRequired,
            Boolean preAuthorizationApproved
    ) {
    }
}
