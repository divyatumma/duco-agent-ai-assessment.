package com.duco.model;

import java.math.BigDecimal;
import java.time.LocalDate;

public record InsurancePolicy(
        String policyId,
        String insurer,
        String patientId,
        String memberRole,
        boolean active,
        Boolean eligibilityVerified,
        LocalDate effectiveFrom,
        LocalDate effectiveTo,
        BigDecimal deductibleRemaining,
        BigDecimal coinsuranceRate,
        BigDecimal copay,
        BigDecimal remainingPlanLimit,
        String memberId,
        String policyNumber
) {
    public InsurancePolicy(
            String policyId,
            String insurer,
            String patientId,
            String memberRole,
            Boolean active,
            Boolean eligibilityVerified,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            BigDecimal deductibleRemaining,
            BigDecimal coinsuranceRate,
            BigDecimal copay,
            BigDecimal remainingPlanLimit
    ) {
        this(
                policyId,
                insurer,
                patientId,
                memberRole,
                active,
                eligibilityVerified,
                effectiveFrom,
                effectiveTo,
                deductibleRemaining,
                coinsuranceRate,
                copay,
                remainingPlanLimit,
                null,
                null
        );
    }
}
