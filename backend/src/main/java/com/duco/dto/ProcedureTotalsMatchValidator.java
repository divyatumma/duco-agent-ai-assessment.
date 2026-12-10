package com.duco.dto;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.math.BigDecimal;

public class ProcedureTotalsMatchValidator
        implements ConstraintValidator<ProcedureTotalsMatch, AnalyzeClaimRequest> {

    @Override
    public boolean isValid(AnalyzeClaimRequest request, ConstraintValidatorContext context) {
        if (request == null || request.claimAmount() == null || request.procedures() == null) {
            return true;
        }

        BigDecimal procedureTotal = BigDecimal.ZERO;
        for (AnalyzeClaimRequest.ProcedureRequest procedure : request.procedures()) {
            if (procedure == null || procedure.amount() == null) {
                return true;
            }
            procedureTotal = procedureTotal.add(procedure.amount());
        }

        return procedureTotal.compareTo(request.claimAmount()) == 0;
    }
}
