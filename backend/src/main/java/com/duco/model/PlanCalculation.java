package com.duco.model;

import java.math.BigDecimal;

public record PlanCalculation(
        String policyId,
        BigDecimal allowedAmount,
        BigDecimal deductibleApplied,
        BigDecimal copayApplied,
        BigDecimal coinsuranceApplied,
        BigDecimal insurerPayment,
        BigDecimal patientResponsibility
) {
}
