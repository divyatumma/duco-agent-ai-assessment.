package com.duco.service;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ClaimResultResponse;
import com.duco.dto.LetterDraftsResponse;
import com.duco.exception.ClaimNotFoundException;
import com.duco.exception.ClaimNotReadyForLettersException;
import com.duco.model.CalculationResult;
import com.duco.model.CobDecision;
import com.duco.model.InsurancePolicy;
import com.duco.model.PlanCalculation;
import com.duco.repository.ClaimResultRepository;
import com.duco.repository.ClaimResultRepository.StoredClaim;
import com.duco.repository.LetterDocumentRepository;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class AuthorizationLetterService {

    private static final Pattern CLAIM_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");
    private static final String NEEDS_INFORMATION = "DRAFT_NEEDS_INFORMATION";

    private final ClaimResultRepository claimResultRepository;
    private final LetterDocumentRepository letterDocumentRepository;
    private final LetterService letterService;

    public AuthorizationLetterService(
            ClaimResultRepository claimResultRepository,
            LetterDocumentRepository letterDocumentRepository,
            LetterService letterService
    ) {
        this.claimResultRepository = claimResultRepository;
        this.letterDocumentRepository = letterDocumentRepository;
        this.letterService = letterService;
    }

    public LetterDraftsResponse generateLetters(String claimId) {
        if (claimId == null || !CLAIM_ID_PATTERN.matcher(claimId).matches()) {
            throw new IllegalArgumentException("claimId contains unsupported characters");
        }
        StoredClaim storedClaim = claimResultRepository.findByClaimId(claimId)
                .orElseThrow(() -> new ClaimNotFoundException(claimId));
        if (storedClaim.letters() != null) {
            return storedClaim.letters();
        }

        CobDecision decision = storedClaim.cobDecision();
        InsurancePolicy primary = decision == null ? null : decision.primaryPlan();
        InsurancePolicy secondary = decision == null ? null : decision.secondaryPlan();
        if (decision == null || decision.manualReviewRequired()
                || !hasText(insurerName(primary)) || !hasText(insurerName(secondary))) {
            throw new ClaimNotReadyForLettersException(
                    "A verified primary and secondary payer order is required before insurer-specific drafts can be created.",
                    List.of("primaryInsurer", "secondaryInsurer", "payerOrder")
            );
        }

        AnalyzeClaimRequest request = storedClaim.request();
        ClaimResultResponse result = storedClaim.result();
        CalculationResult calculation = storedClaim.calculation();
        Set<String> allMissingFields = new LinkedHashSet<>();
        LetterDraftsResponse.LetterDocument primaryLetter = createDraft(
                claimId,
                "Primary",
                primary,
                null,
                request,
                result,
                calculation,
                allMissingFields
        );
        LetterDraftsResponse.LetterDocument secondaryLetter = createDraft(
                claimId,
                "Secondary",
                secondary,
                primary,
                request,
                result,
                calculation,
                allMissingFields
        );
        List<LetterDraftsResponse.LetterDocument> documents =
                List.of(primaryLetter, secondaryLetter);
        List<String> missingFields = List.copyOf(allMissingFields);
        LetterDraftsResponse response = new LetterDraftsResponse(
                claimId,
                missingFields.isEmpty() ? "DRAFT_READY_FOR_PROVIDER_REVIEW" : NEEDS_INFORMATION,
                false,
                missingFields,
                documents
        );

        letterDocumentRepository.saveAll(documents);
        try {
            claimResultRepository.save(new StoredClaim(
                    result,
                    request,
                    decision,
                    calculation,
                    response
            ));
        } catch (RuntimeException exception) {
            try {
                letterDocumentRepository.deleteAll(documents);
            } catch (RuntimeException cleanupException) {
                exception.addSuppressed(cleanupException);
            }
            throw exception;
        }
        return response;
    }

    private LetterDraftsResponse.LetterDocument createDraft(
            String claimId,
            String payerRole,
            InsurancePolicy policy,
            InsurancePolicy primaryPolicy,
            AnalyzeClaimRequest request,
            ClaimResultResponse result,
            CalculationResult calculation,
            Set<String> allMissingFields
    ) {
        List<String> missingFields = new ArrayList<>();
        Map<String, String> values = createTemplateValues(
                claimId,
                payerRole,
                policy,
                primaryPolicy,
                request,
                result,
                calculation,
                missingFields
        );
        String template = payerRole.equals("Primary")
                ? "classpath:templates/preauth-primary.txt"
                : "classpath:templates/preauth-secondary.txt";
        String content = letterService.renderTemplate(template, values);
        allMissingFields.addAll(missingFields);
        String filename = claimId + "_" + sanitize(insurerName(policy)) + "_PreAuth.txt";
        String status = missingFields.isEmpty()
                ? "DRAFT_READY_FOR_PROVIDER_REVIEW"
                : NEEDS_INFORMATION;
        return new LetterDraftsResponse.LetterDocument(
                filename,
                insurerName(policy),
                payerRole,
                status,
                missingFields,
                content
        );
    }

    private Map<String, String> createTemplateValues(
            String claimId,
            String payerRole,
            InsurancePolicy policy,
            InsurancePolicy primaryPolicy,
            AnalyzeClaimRequest request,
            ClaimResultResponse result,
            CalculationResult calculation,
            List<String> missing
    ) {
        Map<String, String> values = new java.util.LinkedHashMap<>();
        values.put("claimId", claimId);
        values.put("insurer", safeText(insurerName(policy)));
        values.put("primaryInsurer", Optional.ofNullable(insurerName(primaryPolicy))
                .orElse("Not applicable"));
        values.put("primaryDecision", payerRole.equals("Secondary")
                ? missingValue(
                        "primaryInsurerAdjudication",
                        "PENDING - no adjudication received",
                        missing
                )
                : "Not applicable - this is the primary authorization request");
        if (payerRole.equals("Secondary")) {
            addMissing(missing, "primaryInsurerAdjudication");
        }
        values.put("patientName", verifiedValue(
                request.patientName(),
                Boolean.TRUE.equals(request.patientNameVerified()),
                "patientName",
                missing
        ));
        values.put("memberId", missingValue(
                payerRole.toLowerCase() + ".memberId",
                policy.memberId(),
                missing
        ));
        values.put("policyNumber", missingValue(
                payerRole.toLowerCase() + ".policyNumber",
                policy.policyNumber(),
                missing
        ));
        values.put("diagnosis", verifiedValue(
                request.diagnosis(),
                Boolean.TRUE.equals(request.diagnosisVerified()),
                "diagnosis",
                missing
        ));

        boolean proceduresVerified = request.procedures() != null
                && !request.procedures().isEmpty()
                && request.procedures().stream().allMatch(procedure ->
                        procedure != null
                                && hasText(procedure.procedureCode())
                                && hasText(procedure.description())
                                && Boolean.TRUE.equals(procedure.medicalCodeVerified()));
        values.put("procedureCodes", proceduresVerified
                ? request.procedures().stream()
                        .map(AnalyzeClaimRequest.ProcedureRequest::procedureCode)
                        .map(AuthorizationLetterService::safeText)
                        .collect(Collectors.joining(", "))
                : missingValue("procedureCodes", null, missing));
        values.put("procedureName", proceduresVerified
                ? request.procedures().stream()
                        .map(AnalyzeClaimRequest.ProcedureRequest::description)
                        .map(AuthorizationLetterService::safeText)
                        .collect(Collectors.joining("; "))
                : "[MISSING: verified procedure name]");
        if (!proceduresVerified) {
            addMissing(missing, "procedureCodes");
            addMissing(missing, "procedureName");
        }

        values.put("billedAmount", moneyValue(request.claimAmount(), "billedAmount", missing));
        values.put("requestedAmount", moneyValue(
                request.requestedAmount(),
                "requestedAmount",
                missing
        ));
        values.put("eligibleAmount", calculation == null
                ? missingValue("eligibleAmount", null, missing)
                : moneyValue(calculation.eligibleExpense(), "eligibleAmount", missing));
        values.put("primaryPaymentEstimate", planPaymentValue(
                calculation == null ? null : calculation.primaryPlan(),
                "primaryPaymentEstimate",
                missing
        ));
        values.put("secondaryPaymentEstimate", planPaymentValue(
                calculation == null ? null : calculation.secondaryPlan(),
                "secondaryPaymentEstimate",
                missing
        ));
        values.put("primaryConfirmedPayment", "NOT CONFIRMED - insurer adjudication is pending");
        values.put("secondaryConfirmedPayment", "NOT CONFIRMED - insurer adjudication is pending");

        AnalyzeClaimRequest.ProviderInfo provider = request.providerInfo();
        boolean providerVerified = provider != null && Boolean.TRUE.equals(provider.verified());
        values.put("providerName", verifiedProviderValue(
                provider == null ? null : provider.providerName(),
                providerVerified,
                "providerName",
                missing
        ));
        values.put("facilityName", verifiedProviderValue(
                provider == null ? null : provider.facilityName(),
                providerVerified,
                "facilityName",
                missing
        ));
        values.put("providerAddress", verifiedProviderValue(
                provider == null ? null : provider.address(),
                providerVerified,
                "providerAddress",
                missing
        ));
        values.put("providerContact", verifiedProviderValue(
                provider == null ? null : provider.contactDetails(),
                providerVerified,
                "providerContact",
                missing
        ));
        values.put("providerId", verifiedProviderValue(
                provider == null ? null : provider.providerId(),
                providerVerified,
                "providerId",
                missing
        ));
        values.put("supportingDocuments", supportingDocumentsValue(request, missing));
        values.put(
                "authorizationDetails",
                "No authorization number has been issued; this document is a request draft."
        );
        values.put(
                "calculationStatus",
                calculation == null || calculation.reviewRequired()
                        ? "REVIEW REQUIRED; estimates may be incomplete"
                        : "CALCULATED; insurer adjudication is not confirmed"
        );
        if (result.reviewRequired()) {
            addMissing(missing, "claimReview");
        }
        return values;
    }

    private String verifiedProviderValue(
            String value,
            boolean providerVerified,
            String field,
            List<String> missing
    ) {
        if (!providerVerified || !hasText(value)) {
            return missingValue(field, null, missing);
        }
        return safeText(value);
    }

    private String supportingDocumentsValue(
            AnalyzeClaimRequest request,
            List<String> missing
    ) {
        if (!Boolean.TRUE.equals(request.supportingDocumentsVerified())
                || request.supportingDocuments() == null
                || request.supportingDocuments().isEmpty()) {
            return missingValue("supportingDocuments", null, missing);
        }
        List<String> documents = request.supportingDocuments().stream()
                .filter(AuthorizationLetterService::hasText)
                .map(AuthorizationLetterService::documentName)
                .toList();
        if (documents.isEmpty()) {
            return missingValue("supportingDocuments", null, missing);
        }
        return String.join(", ", documents);
    }

    private String planPaymentValue(
            PlanCalculation planCalculation,
            String field,
            List<String> missing
    ) {
        return planCalculation == null
                ? missingValue(field, null, missing)
                : moneyValue(planCalculation.insurerPayment(), field, missing);
    }

    private String moneyValue(BigDecimal amount, String field, List<String> missing) {
        if (amount == null) {
            return missingValue(field, null, missing);
        }
        return "INR " + amount.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private String verifiedValue(
            String value,
            boolean verified,
            String field,
            List<String> missing
    ) {
        if (!verified || !hasText(value)) {
            return missingValue(field, null, missing);
        }
        return safeText(value);
    }

    private String missingValue(String field, String value, List<String> missing) {
        if (hasText(value)) {
            return safeText(value);
        }
        addMissing(missing, field);
        return "[MISSING: " + field + "]";
    }

    private void addMissing(List<String> missing, String field) {
        if (!missing.contains(field)) {
            missing.add(field);
        }
    }

    private String insurerName(InsurancePolicy policy) {
        return policy == null ? null : policy.insurer();
    }

    private String sanitize(String value) {
        return value.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String safeText(String value) {
        return value.replace('\r', ' ')
                .replace('\n', ' ')
                .replace("{{", "[")
                .replace("}}", "]")
                .trim();
    }

    private static String documentName(String value) {
        String normalized = safeText(value).replace('\\', '/');
        int separator = normalized.lastIndexOf('/');
        return separator < 0 ? normalized : normalized.substring(separator + 1);
    }
}
