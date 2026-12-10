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
