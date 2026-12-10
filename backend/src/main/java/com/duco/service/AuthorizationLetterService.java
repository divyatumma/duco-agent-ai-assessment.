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
import java.util.Locale;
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
        String suffix = isPreAuthorizationRequest(request) ? "PreAuth" : "ClaimReview";
        String filename = claimId + "_" + sanitize(insurerName(policy)) + "_" + suffix + ".txt";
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
        boolean preAuthorizationRequest = isPreAuthorizationRequest(request);
        values.put("claimId", claimId);
        values.put(
                "documentTitle",
                documentTitle(payerRole, preAuthorizationRequest)
        );
        values.put(
                "requestAmountLabel",
                preAuthorizationRequest
                        ? payerRole.equals("Primary")
                                ? "Requested pre-authorization amount"
                                : "Requested coordination/pre-authorization amount"
                        : payerRole.equals("Primary")
                                ? "Claim amount submitted for review"
                                : "Claim amount submitted for coordination review"
        );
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
        values.put("itemizedProcedures", itemizedProcedures(request, proceduresVerified, missing));
        values.put(
                "clinicalJustification",
                clinicalJustification(request, proceduresVerified, missing)
        );

        values.put("billedAmount", moneyValue(request.claimAmount(), "billedAmount", missing));
        BigDecimal requestedAmount = request.requestedAmount() != null
                ? request.requestedAmount()
                : preAuthorizationRequest ? null : request.claimAmount();
        values.put("requestedAmount", moneyValue(
                requestedAmount,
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
        values.put("authorizationStatus", authorizationStatus(calculation, preAuthorizationRequest));
        values.put("claimReviewStatus", result.reviewRequired()
                ? "MANUAL REVIEW REQUIRED"
                : "Backend did not flag manual review; insurer approval is not confirmed");
        values.put(
                "calculationStatus",
                calculation == null || calculation.reviewRequired()
                        ? "REVIEW REQUIRED; estimates may be incomplete"
                        : "CALCULATED; insurer adjudication is not confirmed"
        );
        values.put("requestInstruction", requestInstruction(payerRole, preAuthorizationRequest));
        values.put(
                "financialStatusDisclaimer",
                preAuthorizationRequest
                        ? "No insurer payment or authorization has been confirmed."
                        : "No insurer coverage determination or payment has been confirmed."
        );
        if (result.reviewRequired()) {
            addMissing(missing, "claimReview");
        }
        return values;
    }

    private boolean isPreAuthorizationRequest(AnalyzeClaimRequest request) {
        return request.claimType() != null
                && (request.claimType().toUpperCase(Locale.ROOT).contains("SURGERY")
                || request.claimType().toUpperCase(Locale.ROOT).contains("PREAUTH"));
    }

    private String documentTitle(String payerRole, boolean preAuthorizationRequest) {
        if (preAuthorizationRequest) {
            return payerRole.equals("Primary")
                    ? "PRE-AUTHORIZATION REQUEST - DRAFT"
                    : "COORDINATION OF BENEFITS AND PRE-AUTHORIZATION REVIEW - DRAFT";
        }
        return payerRole.equals("Primary")
                ? "CLAIM REVIEW REQUEST - DRAFT"
                : "COORDINATION OF BENEFITS AND CLAIM REVIEW - DRAFT";
    }

    private String requestInstruction(String payerRole, boolean preAuthorizationRequest) {
        if (preAuthorizationRequest && payerRole.equals("Primary")) {
            return "Please review the verified clinical information and supporting documents "
                    + "to determine whether the proposed procedure meets authorization requirements. "
                    + "No authorization has been issued.";
        }
        if (preAuthorizationRequest) {
            return "Please review this request under the applicable coordination-of-benefits "
                    + "and pre-authorization rules. Primary adjudication is pending. No assumption "
                    + "is made that the secondary insurer will pay the remaining balance.";
        }
        if (payerRole.equals("Primary")) {
            return "Please review and adjudicate the submitted claim and supporting information. "
                    + "No coverage determination or payment is implied.";
        }
        return "Please consider this claim under coordination-of-benefits rules after primary "
                + "adjudication. Primary adjudication is pending; no secondary payment is assumed.";
    }

    private String clinicalJustification(
            AnalyzeClaimRequest request,
            boolean proceduresVerified,
            List<String> missing
    ) {
        if (!Boolean.TRUE.equals(request.diagnosisVerified())
                || !hasText(request.diagnosis())
                || !proceduresVerified) {
            return missingValue("clinicalJustification", null, missing);
        }
        String procedures = request.procedures().stream()
                .map(AnalyzeClaimRequest.ProcedureRequest::description)
                .map(AuthorizationLetterService::safeText)
                .collect(Collectors.joining("; "));
        return "Submitted diagnosis: " + safeText(request.diagnosis())
                + ". Proposed procedures: " + procedures
                + ". Please review the supporting clinical records to determine medical necessity.";
    }

    private String itemizedProcedures(
            AnalyzeClaimRequest request,
            boolean proceduresVerified,
            List<String> missing
    ) {
        boolean documentsVerified = Boolean.TRUE.equals(request.supportingDocumentsVerified())
                && request.supportingDocuments() != null
                && request.supportingDocuments().stream().anyMatch(AuthorizationLetterService::hasText);
        if (!proceduresVerified || !documentsVerified
                || request.procedures().stream().anyMatch(procedure ->
                        procedure.amount() == null || procedure.amount().signum() <= 0)) {
            return missingValue("itemizedProcedures", null, missing);
        }
        return request.procedures().stream()
                .map(procedure -> safeText(procedure.procedureCode())
                        + " | " + safeText(procedure.description())
                        + " | " + moneyValue(procedure.amount(), "itemizedProcedureAmount", missing))
                .collect(Collectors.joining("; "));
    }

    private String authorizationStatus(
            CalculationResult calculation,
            boolean preAuthorizationRequest
    ) {
        if (!preAuthorizationRequest) {
            return "Not applicable - this is a submitted-claim review draft; no coverage or payment decision is implied.";
        }
        if (calculation != null && calculation.warnings() != null) {
            boolean pending = calculation.warnings().stream()
                    .filter(AuthorizationLetterService::hasText)
                    .map(warning -> warning.toLowerCase(Locale.ROOT))
                    .anyMatch(warning -> warning.contains("pre-authorization")
                            && (warning.contains("not confirmed")
                            || warning.contains("not approved")
                            || warning.contains("unverified")));
            if (pending) {
                return "PENDING - required pre-authorization is not approved; manual review is required. "
                        + "No authorization number has been issued.";
            }
        }
        return "PENDING - pre-authorization approval has not been confirmed; no authorization "
                + "number has been issued. This document is a request draft.";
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
