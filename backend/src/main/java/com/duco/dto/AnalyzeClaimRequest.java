package com.duco.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

@ProcedureTotalsMatch
public record AnalyzeClaimRequest(
        @NotBlank String patientId,
        @NotBlank String patientName,
        @NotNull Boolean patientNameVerified,
        @NotBlank String claimType,
        @NotBlank String diagnosis,
        @NotNull Boolean diagnosisVerified,
        @NotNull LocalDate serviceDate,
        @NotNull @Positive BigDecimal claimAmount,
        @Positive BigDecimal requestedAmount,
        @NotEmpty List<@NotNull @Valid ProcedureRequest> procedures,
        @Valid ProviderInfo providerInfo,
        List<String> supportingDocuments,
        Boolean supportingDocumentsVerified
) {

    public AnalyzeClaimRequest(
            String patientId,
            String patientName,
            String claimType,
            String diagnosis,
            Boolean diagnosisVerified,
            LocalDate serviceDate,
            BigDecimal claimAmount,
            List<ProcedureRequest> procedures
    ) {
        this(
                patientId,
                patientName,
                false,
                claimType,
                diagnosis,
                diagnosisVerified,
                serviceDate,
                claimAmount,
                null,
                procedures,
                null,
                null,
                null
        );
    }

    public record ProviderInfo(
            String providerName,
            String facilityName,
            String address,
            String contactDetails,
            String providerId,
            Boolean verified
    ) {
    }

    public record ProcedureRequest(
            @NotBlank String procedureCode,
            @NotBlank String description,
            @NotNull Boolean medicalCodeVerified,
            @NotNull @Positive BigDecimal amount
    ) {
    }
}
