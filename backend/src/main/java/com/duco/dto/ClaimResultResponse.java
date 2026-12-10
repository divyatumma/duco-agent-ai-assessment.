package com.duco.dto;

import java.math.BigDecimal;
import java.util.List;

public record ClaimResultResponse(
        String claimId,
        String patientId,
        String status,
        boolean reviewRequired,
        String primaryInsurer,
        String secondaryInsurer,
        BigDecimal billedAmount,
        BigDecimal primaryPayment,
        BigDecimal secondaryPayment,
        BigDecimal patientResponsibility,
        List<String> explanations
) {
}
