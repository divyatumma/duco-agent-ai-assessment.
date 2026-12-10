package com.duco.service;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ClaimResultResponse;
import com.duco.dto.LetterDraftsResponse;
import com.duco.exception.ClaimNotReadyForLettersException;
import com.duco.model.CalculationResult;
import com.duco.model.CobDecision;
import com.duco.model.InsurancePolicy;
import com.duco.model.PlanCalculation;
import com.duco.repository.ClaimResultRepository;
import com.duco.repository.ClaimResultRepository.StoredClaim;
import com.duco.repository.FileDataRepository;
import com.duco.repository.LetterDocumentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthorizationLetterServiceTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void generatesPersistedPrimaryAndSecondaryDraftsFromVerifiedClaimData() throws Exception {
        AuthorizationLetterService service = service("letters");
        saveClaim("CLM001", request(true, "Verified test diagnosis", true), decision());

        LetterDraftsResponse response = service.generateLetters("CLM001");

        assertEquals("CLM001", response.claimId());
        assertEquals("DRAFT_NEEDS_INFORMATION", response.draftStatus());
        assertFalse(response.readyForSubmission());
        assertEquals(2, response.documents().size());
        assertEquals("CLM001_Insurer2_PreAuth.txt", response.documents().get(0).filename());
        assertEquals("CLM001_Insurer1_PreAuth.txt", response.documents().get(1).filename());
        assertTrue(response.documents().get(0).content().contains("Verified test diagnosis"));
        assertTrue(response.documents().get(0).content().contains("Billed amount: INR 450000.00"));
        assertTrue(response.documents().get(0).content().contains("Requested pre-authorization amount: INR 450000.00"));
        assertTrue(response.documents().get(0).content().contains("Calculated eligible expense: INR 420000.00"));
        assertTrue(response.missingRequiredFields().contains("primaryInsurerAdjudication"));
        assertTrue(Files.exists(temporaryDirectory.resolve("letters/CLM001_Insurer2_PreAuth.txt")));
        assertTrue(Files.exists(temporaryDirectory.resolve("letters/CLM001_Insurer1_PreAuth.txt")));
        assertEquals(response, claimRepository().findByClaimId("CLM001").orElseThrow().letters());
    }

    @Test
    void marksUnverifiedDiagnosisAndDoesNotIncludeItsText() {
        AuthorizationLetterService service = service("letters");
        saveClaim("CLM002", request(false, "Unverified test diagnosis", true), decision());

        LetterDraftsResponse response = service.generateLetters("CLM002");

        assertTrue(response.missingRequiredFields().contains("diagnosis"));
        assertTrue(response.documents().get(0).content().contains("[MISSING: diagnosis]"));
        assertFalse(response.documents().get(0).content().contains("Unverified test diagnosis"));
    }

    @Test
    void marksMissingMemberIdInThatInsurersDraft() {
        AuthorizationLetterService service = service("letters");
        saveClaim(
                "CLM003",
                request(true, "Verified test diagnosis", true),
                decision(null)
        );

        LetterDraftsResponse response = service.generateLetters("CLM003");

        assertTrue(response.missingRequiredFields().contains("primary.memberId"));
        assertTrue(response.documents().get(0).content().contains("[MISSING: primary.memberId]"));
        assertFalse(response.documents().get(1).missingRequiredFields().contains("secondary.memberId"));
    }

    @Test
    void marksUnverifiedProcedureCodeAndDoesNotIncludeIt() {
        AuthorizationLetterService service = service("letters");
        AnalyzeClaimRequest request = request(true, "Verified test diagnosis", false);
        saveClaim("CLM004", request, decision());

        LetterDraftsResponse response = service.generateLetters("CLM004");

        assertTrue(response.missingRequiredFields().contains("procedureCodes"));
        assertTrue(response.documents().get(0).content().contains("[MISSING: procedureCodes]"));
        assertFalse(response.documents().get(0).content().contains("UNVERIFIED-TEST-CODE"));
    }

    @Test
    void secondaryDraftExplicitlyWaitsForPrimaryInsurerAdjudication() {
        AuthorizationLetterService service = service("letters");
        saveClaim("CLM005", request(true, "Verified test diagnosis", true), decision());

        LetterDraftsResponse response = service.generateLetters("CLM005");
        String secondaryDraft = response.documents().get(1).content().replaceAll("\\s+", " ");

        assertTrue(response.missingRequiredFields().contains("primaryInsurerAdjudication"));
        assertTrue(secondaryDraft.contains("Primary insurer adjudication: PENDING - no adjudication received"));
        assertTrue(secondaryDraft.contains("No assumption is made that the secondary insurer will pay the remaining balance"));
        assertTrue(secondaryDraft.contains("Confirmed primary insurer payment: NOT CONFIRMED"));
    }

    @Test
    void surgeryDraftsPreservePayerOrderAndClearlyRequirePreAuthorizationReview() {
        AuthorizationLetterService service = service("letters");
        AnalyzeClaimRequest surgery = new AnalyzeClaimRequest(
                "TEST-AARAV",
                "Aarav",
                true,
                "SURGERY_PREAUTHORIZATION",
                "Synthetic test diagnosis",
                true,
                LocalDate.parse("2026-04-01"),
                new BigDecimal("450000.00"),
                new BigDecimal("450000.00"),
                List.of(new AnalyzeClaimRequest.ProcedureRequest(
                        "TEST-ACL-CODE",
                        "Synthetic test procedure",
                        true,
                        new BigDecimal("450000.00")
                )),
                new AnalyzeClaimRequest.ProviderInfo(
                        "Synthetic test provider",
                        "Synthetic test facility",
                        "Synthetic test address",
                        "Synthetic test contact",
                        "TEST-PROVIDER-ID",
                        true
                ),
                List.of("synthetic_mri_report.pdf", "synthetic_surgeon_estimate.jpg"),
                true
        );
        CalculationResult manualReview = new CalculationResult(
                CalculationResult.Status.MANUAL_REVIEW_REQUIRED,
                true,
                surgery.claimAmount(),
                null,
                null,
                null,
                null,
                null,
                List.of("Required pre-authorization for TEST-ACL-CODE is not confirmed.")
        );
        saveManualReviewClaim("CLM008", surgery, decision(), manualReview);

        LetterDraftsResponse response = service.generateLetters("CLM008");
        String primary = response.documents().get(0).content();
        String secondary = response.documents().get(1).content();

        assertEquals("Insurer2", response.documents().get(0).insurer());
        assertEquals("Primary", response.documents().get(0).payerRole());
        assertEquals("Insurer1", response.documents().get(1).insurer());
        assertEquals("Secondary", response.documents().get(1).payerRole());
        assertTrue(primary.contains("PRE-AUTHORIZATION REQUEST - DRAFT"));
        assertTrue(primary.contains("Payer role: Primary insurer"));
        assertTrue(primary.contains("TEST-ACL-CODE | Synthetic test procedure | INR 450000.00"));
        assertTrue(primary.contains("Clinical justification (verified information only): "
                + "Submitted diagnosis: Synthetic test diagnosis."));
        assertTrue(primary.contains("Supporting documents: synthetic_mri_report.pdf, "
                + "synthetic_surgeon_estimate.jpg"));
        assertTrue(primary.contains("Authorization status: PENDING - required pre-authorization "
                + "is not approved; manual review is required."));
        assertTrue(primary.contains("Claim review status: MANUAL REVIEW REQUIRED"));
        assertTrue(secondary.contains("To: Insurer1"));
        assertTrue(secondary.contains("Primary insurer: Insurer2"));
        assertTrue(secondary.contains("Primary insurer adjudication: PENDING - no adjudication received"));
        assertFalse(response.readyForSubmission());
        assertEquals("DRAFT_NEEDS_INFORMATION", response.draftStatus());
        assertTrue(response.missingRequiredFields().contains("claimReview"));
        assertTrue(primary.contains("NOT AN APPROVAL OR GUARANTEE OF PAYMENT"));
    }

    @Test
    void completedPhysicalTherapyDraftUsesClaimReviewAndWithholdsUnverifiedDetails() {
        AuthorizationLetterService service = service("letters");
        AnalyzeClaimRequest physicalTherapy = new AnalyzeClaimRequest(
                "TEST-PRIYA",
                "Priya",
                true,
                "PHYSICAL_THERAPY",
                "Unverified synthetic diagnosis",
                false,
                LocalDate.parse("2026-04-01"),
                new BigDecimal("30000.00"),
                null,
                List.of(
                        new AnalyzeClaimRequest.ProcedureRequest(
                                "UNVERIFIED-PT-CODE-A",
                                "Unverified synthetic PT service A",
                                false,
                                new BigDecimal("10000.00")
                        ),
                        new AnalyzeClaimRequest.ProcedureRequest(
                                "UNVERIFIED-PT-CODE-B",
                                "Unverified synthetic PT service B",
                                false,
                                new BigDecimal("20000.00")
                        )
                ),
                null,
                List.of("synthetic_pt_invoice.png"),
                false
        );
        CalculationResult manualReview = new CalculationResult(
                CalculationResult.Status.MANUAL_REVIEW_REQUIRED,
                true,
                physicalTherapy.claimAmount(),
                null,
                null,
                null,
                null,
                null,
                List.of("Diagnosis and procedure codes are unverified.")
        );
        CobDecision priyaDecision = decisionForInsurers("Insurer1", "Insurer2");
        saveManualReviewClaim("CLM009", physicalTherapy, priyaDecision, manualReview);

        LetterDraftsResponse response = service.generateLetters("CLM009");
        String primary = response.documents().get(0).content();
        String secondary = response.documents().get(1).content();

        assertEquals("CLM009_Insurer1_ClaimReview.txt", response.documents().get(0).filename());
        assertEquals("Insurer1", response.documents().get(0).insurer());
        assertEquals("Insurer2", response.documents().get(1).insurer());
        assertTrue(primary.contains("CLAIM REVIEW REQUEST - DRAFT"));
        assertTrue(primary.contains("Claim amount submitted for review: INR 30000.00"));
        assertTrue(primary.contains("Authorization status: Not applicable"));
        assertTrue(primary.contains("Claim review status: MANUAL REVIEW REQUIRED"));
        assertTrue(primary.contains("[MISSING: diagnosis]"));
        assertTrue(primary.contains("[MISSING: procedureCodes]"));
        assertTrue(primary.contains("[MISSING: itemizedProcedures]"));
        assertFalse(primary.contains("Unverified synthetic diagnosis"));
        assertFalse(primary.contains("UNVERIFIED-PT-CODE-A"));
        assertFalse(primary.contains("Unverified synthetic PT service A"));
        assertTrue(secondary.contains("COORDINATION OF BENEFITS AND CLAIM REVIEW - DRAFT"));
        assertTrue(secondary.contains("Primary insurer: Insurer1"));
        assertFalse(response.readyForSubmission());
        assertTrue(response.missingRequiredFields().contains("clinicalJustification"));
        assertTrue(response.missingRequiredFields().contains("claimReview"));
    }

    @Test
    void draftsUseConfiguredMockPayerOrderForAaravAndPriya() {
        FileDataRepository fileDataRepository = new FileDataRepository(
                new DefaultResourceLoader(),
                new ObjectMapper().findAndRegisterModules(),
                "classpath:data/policies.csv",
                "classpath:data/coverage_rules.json"
        );
        CobService cobService = new CobService(fileDataRepository);
        List<InsurancePolicy> policies = fileDataRepository.findPolicies();
        CobDecision aaravCob = cobService.determinePrimaryPlan(
                "APP-GENERATED-PATIENT-AARAV",
                policies
        );
        CobDecision priyaCob = cobService.determinePrimaryPlan(
                "APP-GENERATED-PATIENT-PRIYA",
                policies
        );
        AnalyzeClaimRequest aaravRequest = scenarioRequest(
                "APP-GENERATED-PATIENT-AARAV",
                "Aarav",
                "SURGERY_PREAUTHORIZATION",
                "450000.00",
                List.of("aarav_mri_report.pdf", "surgeon_estimate.jpg")
        );
        AnalyzeClaimRequest priyaRequest = scenarioRequest(
                "APP-GENERATED-PATIENT-PRIYA",
                "Priya",
                "PHYSICAL_THERAPY",
                "30000.00",
                List.of("priya_pt_invoice.png")
        );
        CalculationResult aaravCalculation = new CalculationResult(
                CalculationResult.Status.MANUAL_REVIEW_REQUIRED,
                true,
                aaravRequest.claimAmount(),
                null,
                null,
                null,
                null,
                null,
                List.of("Required pre-authorization is not confirmed under mock rules.")
        );
        CalculationResult priyaCalculation = new CalculationResult(
                CalculationResult.Status.MANUAL_REVIEW_REQUIRED,
                true,
                priyaRequest.claimAmount(),
                null,
                null,
                null,
                null,
                null,
                List.of("Clinical procedure details are unverified.")
        );
        saveManualReviewClaim("CLM010", aaravRequest, aaravCob, aaravCalculation);
        saveManualReviewClaim("CLM011", priyaRequest, priyaCob, priyaCalculation);

        AuthorizationLetterService service = service("letters");
        LetterDraftsResponse aaravDrafts = service.generateLetters("CLM010");
        LetterDraftsResponse priyaDrafts = service.generateLetters("CLM011");

        assertEquals("Insurer2", aaravDrafts.documents().get(0).insurer());
        assertEquals("Primary", aaravDrafts.documents().get(0).payerRole());
        assertEquals("Insurer1", aaravDrafts.documents().get(1).insurer());
        assertEquals("Secondary", aaravDrafts.documents().get(1).payerRole());
        assertTrue(aaravDrafts.documents().get(0).content().contains("Patient name: Aarav"));
        assertTrue(aaravDrafts.documents().get(0).content().contains("Billed amount: INR 450000.00"));
        assertTrue(aaravDrafts.documents().get(0).content().contains("Authorization status: PENDING"));
        assertTrue(aaravDrafts.documents().get(0).content().contains("[MISSING: diagnosis]"));
        assertTrue(aaravDrafts.documents().get(0).content().contains("[MISSING: procedureCodes]"));
        assertTrue(aaravDrafts.documents().get(0).content().contains("[MISSING: itemizedProcedures]"));
        assertTrue(aaravDrafts.documents().get(0).content().contains("[MISSING: supportingDocuments]"));
        assertTrue(aaravDrafts.documents().get(0).content().contains("MANUAL REVIEW REQUIRED"));

        assertEquals("Insurer1", priyaDrafts.documents().get(0).insurer());
        assertEquals("Primary", priyaDrafts.documents().get(0).payerRole());
        assertEquals("Insurer2", priyaDrafts.documents().get(1).insurer());
        assertEquals("Secondary", priyaDrafts.documents().get(1).payerRole());
        assertTrue(priyaDrafts.documents().get(0).content().contains("Patient name: Priya"));
        assertTrue(priyaDrafts.documents().get(0).content().contains(
                "Claim amount submitted for review: INR 30000.00"
        ));
        assertTrue(priyaDrafts.documents().get(0).content().contains("[MISSING: diagnosis]"));
        assertTrue(priyaDrafts.documents().get(0).content().contains("[MISSING: procedureCodes]"));
        assertTrue(priyaDrafts.documents().get(0).content().contains("[MISSING: itemizedProcedures]"));
        assertTrue(priyaDrafts.documents().get(0).content().contains("[MISSING: supportingDocuments]"));
        assertTrue(priyaDrafts.documents().get(0).content().contains("MANUAL REVIEW REQUIRED"));
        assertFalse(aaravDrafts.readyForSubmission());
        assertFalse(priyaDrafts.readyForSubmission());
    }

    @Test
    void surgeryPreAuthorizationStaysPendingWhenClinicalValidationHasNoRuleWarning() {
        AnalyzeClaimRequest surgery = request(false, "Unverified test diagnosis", false);
        CalculationResult manualReview = new CalculationResult(
                CalculationResult.Status.MANUAL_REVIEW_REQUIRED,
                true,
                surgery.claimAmount(),
                null,
                null,
                null,
                null,
                null,
                List.of("Diagnosis and medical code are unverified.")
        );
        saveManualReviewClaim("CLM012", surgery, decision(), manualReview);

        LetterDraftsResponse response = service("letters").generateLetters("CLM012");
        String primary = response.documents().get(0).content();

        assertTrue(primary.contains("Authorization status: PENDING"));
        assertTrue(primary.contains("Claim review status: MANUAL REVIEW REQUIRED"));
        assertTrue(primary.contains("[MISSING: diagnosis]"));
        assertTrue(primary.contains("[MISSING: procedureCodes]"));
        assertFalse(primary.contains("Unverified test diagnosis"));
        assertFalse(primary.contains("UNVERIFIED-TEST-CODE"));
        assertFalse(response.readyForSubmission());
    }

    @Test
    void unresolvedPayerOrderReturnsConflictWithoutCreatingFiles() {
        AuthorizationLetterService service = service("letters");
        CobDecision unresolved = new CobDecision(policy("Insurer2", "primary", "TEST-MEMBER-A"),
                null, "Secondary policy not verified.", List.of(), true);
        saveClaim("CLM006", request(true, "Verified test diagnosis", true), unresolved);

        ClaimNotReadyForLettersException exception = assertThrows(
                ClaimNotReadyForLettersException.class,
                () -> service.generateLetters("CLM006")
        );

        assertTrue(exception.getMissingRequiredFields().contains("payerOrder"));
        assertFalse(Files.exists(temporaryDirectory.resolve("letters")));
    }

    @Test
    void propagatesFileWritingFailures() throws Exception {
        Path lettersPath = temporaryDirectory.resolve("not-a-directory");
        Files.writeString(lettersPath, "occupied");
        AuthorizationLetterService service = service(lettersPath.toString());
        saveClaim("CLM007", request(true, "Verified test diagnosis", true), decision());

        assertThrows(UncheckedIOException.class, () -> service.generateLetters("CLM007"));
    }

    @Test
    void rejectsInvalidClaimIdsBeforeLookingUpClaim() {
        AuthorizationLetterService service = service("letters");

        assertThrows(IllegalArgumentException.class, () -> service.generateLetters("../CLM001"));
    }

    private AuthorizationLetterService service(String lettersDirectory) {
        return new AuthorizationLetterService(
                claimRepository(),
                new LetterDocumentRepository(resolve(lettersDirectory).toString()),
                new LetterService(new DefaultResourceLoader())
        );
    }

    private ClaimResultRepository claimRepository() {
        return new ClaimResultRepository(
                new ObjectMapper().findAndRegisterModules(),
                temporaryDirectory.resolve("results").toString()
        );
    }

    private Path resolve(String lettersDirectory) {
        Path path = Path.of(lettersDirectory);
        return path.isAbsolute() ? path : temporaryDirectory.resolve(path);
    }

    private void saveClaim(String claimId, AnalyzeClaimRequest request, CobDecision decision) {
        ClaimResultResponse result = new ClaimResultResponse(
                claimId,
                request.patientId(),
                "VALIDATED",
                false,
                decision.primaryPlan().insurer(),
                decision.secondaryPlan() == null ? null : decision.secondaryPlan().insurer(),
                request.claimAmount(),
                new BigDecimal("300000.00"),
                new BigDecimal("50000.00"),
                new BigDecimal("100000.00"),
                List.of("Test calculation")
        );
        CalculationResult calculation = new CalculationResult(
                CalculationResult.Status.COMPLETE,
                false,
                new BigDecimal("450000.00"),
                new BigDecimal("420000.00"),
                planCalculation("300000.00"),
                planCalculation("50000.00"),
                new BigDecimal("350000.00"),
                new BigDecimal("100000.00"),
                List.of()
        );
        claimRepository().save(new StoredClaim(result, request, decision, calculation, null));
    }

    private void saveManualReviewClaim(
            String claimId,
            AnalyzeClaimRequest request,
            CobDecision decision,
            CalculationResult calculation
    ) {
        ClaimResultResponse result = new ClaimResultResponse(
                claimId,
                request.patientId(),
                "MANUAL_REVIEW_REQUIRED",
                true,
                decision.primaryPlan().insurer(),
                decision.secondaryPlan().insurer(),
                request.claimAmount(),
                null,
                null,
                null,
                calculation.warnings()
        );
        claimRepository().save(new StoredClaim(result, request, decision, calculation, null));
    }

    private AnalyzeClaimRequest request(
            boolean diagnosisVerified,
            String diagnosis,
            boolean procedureVerified
    ) {
        return new AnalyzeClaimRequest(
                "TEST-PATIENT",
                "Sample Test Patient",
                true,
                "SURGERY",
                diagnosis,
                diagnosisVerified,
                LocalDate.parse("2026-04-01"),
                new BigDecimal("450000.00"),
                new BigDecimal("450000.00"),
                List.of(new AnalyzeClaimRequest.ProcedureRequest(
                        procedureVerified ? "TEST-VERIFIED-CODE" : "UNVERIFIED-TEST-CODE",
                        "Test procedure",
                        procedureVerified,
                        new BigDecimal("450000.00")
                )),
                new AnalyzeClaimRequest.ProviderInfo(
                        "Test Provider",
                        "Test Facility",
                        "Test Address",
                        "Test Contact",
                        "TEST-PROVIDER-ID",
                        true
                ),
                List.of("test-clinical-report.pdf"),
                true
        );
    }

    private AnalyzeClaimRequest scenarioRequest(
            String patientId,
            String patientName,
            String claimType,
            String claimAmount,
            List<String> supportingDocuments
    ) {
        BigDecimal amount = new BigDecimal(claimAmount);
        return new AnalyzeClaimRequest(
                patientId,
                patientName,
                true,
                claimType,
                "Unverified diagnosis",
                false,
                LocalDate.parse("2026-04-01"),
                amount,
                claimType.contains("SURGERY") ? amount : null,
                List.of(new AnalyzeClaimRequest.ProcedureRequest(
                        "UNVERIFIED-TEST-CODE",
                        "Unverified test procedure",
                        false,
                        amount
                )),
                null,
                supportingDocuments,
                false
        );
    }

    private CobDecision decision() {
        return decision("TEST-MEMBER-A");
    }

    private CobDecision decision(String primaryMemberId) {
        return new CobDecision(
                policy("Insurer2", "primary", primaryMemberId),
                policy("Insurer1", "secondary", "TEST-MEMBER-B"),
                "Test payer order",
                List.of(),
                false
        );
    }

    private CobDecision decisionForInsurers(String primaryInsurer, String secondaryInsurer) {
        return new CobDecision(
                policy(primaryInsurer, "primary", "TEST-PRIMARY-MEMBER"),
                policy(secondaryInsurer, "secondary", "TEST-SECONDARY-MEMBER"),
                "Synthetic test payer order",
                List.of(),
                false
        );
    }

    private InsurancePolicy policy(String insurer, String role, String memberId) {
        return new InsurancePolicy(
                "policy-" + insurer,
                insurer,
                "TEST-PATIENT",
                role,
                true,
                true,
                LocalDate.parse("2026-01-01"),
                null,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal("1000000.00"),
                memberId,
                "TEST-POLICY-" + insurer
        );
    }

    private PlanCalculation planCalculation(String payment) {
        return new PlanCalculation(
                "test-policy",
                new BigDecimal("420000.00"),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal(payment),
                BigDecimal.ZERO
        );
    }
}
