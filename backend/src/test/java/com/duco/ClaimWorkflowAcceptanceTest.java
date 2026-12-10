package com.duco;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ClaimResultResponse;
import com.duco.dto.LetterDraftsResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ClaimWorkflowAcceptanceTest {

    private static final Path RUNTIME_DIRECTORY = Path.of(
            System.getProperty("java.io.tmpdir"),
            "duco-agent-acceptance-" + UUID.randomUUID()
    );

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @DynamicPropertySource
    static void useIsolatedRuntimeStorage(DynamicPropertyRegistry registry) {
        registry.add(
                "duco.storage.results-dir",
                () -> RUNTIME_DIRECTORY.resolve("results").toString()
        );
        registry.add(
                "duco.storage.letters-dir",
                () -> RUNTIME_DIRECTORY.resolve("letters").toString()
        );
    }

    @AfterAll
    static void removeIsolatedRuntimeStorage() throws IOException {
        if (!Files.exists(RUNTIME_DIRECTORY)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(RUNTIME_DIRECTORY)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
            });
        } catch (UncheckedIOException exception) {
            throw exception.getCause();
        }
    }

    @Test
    void analyzesPersistsAndDraftsBothSyntheticClaimsUsingConfiguredCob() throws Exception {
        assertPayerOrder(
                "APP-GENERATED-PATIENT-AARAV",
                "Insurer2",
                "Insurer1"
        );
        assertPayerOrder(
                "APP-GENERATED-PATIENT-PRIYA",
                "Insurer1",
                "Insurer2"
        );

        AnalyzeClaimRequest aaravRequest = aaravSurgeryRequest();
        assertEquals(
                new BigDecimal("450000.00"),
                aaravRequest.procedures().stream()
                        .map(AnalyzeClaimRequest.ProcedureRequest::amount)
                        .reduce(BigDecimal.ZERO, BigDecimal::add)
        );
        ClaimResultResponse aaravResult = submitAndReload(aaravRequest);
        assertEquals("Insurer2", aaravResult.primaryInsurer());
        assertEquals("Insurer1", aaravResult.secondaryInsurer());
        assertEquals("REVIEW_REQUIRED", aaravResult.status());
        assertTrue(aaravResult.reviewRequired());
        assertNull(aaravResult.primaryPayment());
        assertNull(aaravResult.secondaryPayment());
        assertNull(aaravResult.patientResponsibility());
        assertTrue(aaravResult.explanations().stream().anyMatch(message ->
                message.toLowerCase().contains("pre-authorization")
                        && (message.toLowerCase().contains("not approved")
                        || message.toLowerCase().contains("unverified"))));

        LetterDraftsResponse aaravLetters = generateAndReloadLetters(aaravResult.claimId());
        assertEquals(aaravResult.claimId(), aaravLetters.claimId());
        assertFalse(aaravLetters.readyForSubmission());
        assertEquals("Insurer2", aaravLetters.documents().get(0).insurer());
        assertEquals("Primary", aaravLetters.documents().get(0).payerRole());
        assertEquals("Insurer1", aaravLetters.documents().get(1).insurer());
        assertEquals("Secondary", aaravLetters.documents().get(1).payerRole());
        String aaravPrimaryLetter = aaravLetters.documents().get(0).content();
        assertTrue(aaravPrimaryLetter.contains("PRE-AUTHORIZATION REQUEST - DRAFT"));
        assertTrue(aaravPrimaryLetter.contains("Patient name: Aarav Sen"));
        assertTrue(aaravPrimaryLetter.contains("Complete ACL tear and medial meniscus tear"));
        assertTrue(aaravPrimaryLetter.contains("29888 | Synthetic estimate line for CPT 29888 | INR 350000.00"));
        assertTrue(aaravPrimaryLetter.contains("29881 | Synthetic estimate line for CPT 29881 | INR 100000.00"));
        assertTrue(aaravPrimaryLetter.contains("SYNTHETIC_aarav_mri_report.txt"));
        assertTrue(aaravPrimaryLetter.contains("SYNTHETIC_aarav_surgeon_estimate.txt"));
        assertTrue(aaravPrimaryLetter.contains("Authorization status: PENDING"));
        assertTrue(aaravPrimaryLetter.contains("Claim review status: MANUAL REVIEW REQUIRED"));
        assertTrue(aaravPrimaryLetter.contains("NOT AN APPROVAL OR GUARANTEE OF PAYMENT"));

        AnalyzeClaimRequest priyaRequest = priyaTherapyRequest();
        assertEquals(new BigDecimal("30000.00"), priyaRequest.claimAmount());
        ClaimResultResponse priyaResult = submitAndReload(priyaRequest);
        assertEquals("Insurer1", priyaResult.primaryInsurer());
        assertEquals("Insurer2", priyaResult.secondaryInsurer());
        assertEquals("REVIEW_REQUIRED", priyaResult.status());
        assertTrue(priyaResult.reviewRequired());
        assertNull(priyaResult.primaryPayment());
        assertNull(priyaResult.secondaryPayment());
        assertNull(priyaResult.patientResponsibility());

        LetterDraftsResponse priyaLetters = generateAndReloadLetters(priyaResult.claimId());
        assertEquals(priyaResult.claimId(), priyaLetters.claimId());
        assertFalse(priyaLetters.readyForSubmission());
        assertEquals("Insurer1", priyaLetters.documents().get(0).insurer());
        assertEquals("Primary", priyaLetters.documents().get(0).payerRole());
        assertEquals("Insurer2", priyaLetters.documents().get(1).insurer());
        assertEquals("Secondary", priyaLetters.documents().get(1).payerRole());
        String priyaPrimaryLetter = priyaLetters.documents().get(0).content();
        assertTrue(priyaPrimaryLetter.contains("CLAIM REVIEW REQUEST - DRAFT"));
        assertFalse(priyaPrimaryLetter.contains("PRE-AUTHORIZATION REQUEST"));
        assertTrue(priyaPrimaryLetter.contains("Patient name: Priya Sen"));
        assertTrue(priyaPrimaryLetter.contains("Claim amount submitted for review: INR 30000.00"));
        assertTrue(priyaPrimaryLetter.contains("SYNTHETIC_priya_pt_invoice.txt"));
        assertTrue(priyaPrimaryLetter.contains("Authorization status: Not applicable"));
        assertTrue(priyaPrimaryLetter.contains("[MISSING: diagnosis]"));
        assertTrue(priyaPrimaryLetter.contains("[MISSING: procedureCodes]"));
        assertTrue(priyaPrimaryLetter.contains("[MISSING: itemizedProcedures]"));
        assertFalse(priyaPrimaryLetter.contains("UNVERIFIED-PT-CODE"));
        assertFalse(priyaPrimaryLetter.contains("Chronic back pain"));
        assertTrue(priyaPrimaryLetter.contains("Claim review status: MANUAL REVIEW REQUIRED"));
    }

    private void assertPayerOrder(
            String patientId,
            String expectedPrimary,
            String expectedSecondary
    ) throws Exception {
        JsonNode cob = objectMapper.readTree(mockMvc.perform(
                        get("/api/cob/{patientId}", patientId)
                ).andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        assertEquals(expectedPrimary, cob.path("primaryPlan").path("insurer").asText());
        assertEquals(expectedSecondary, cob.path("secondaryPlan").path("insurer").asText());
        assertFalse(cob.path("reviewRequired").asBoolean());
    }

    private ClaimResultResponse submitAndReload(AnalyzeClaimRequest request) throws Exception {
        MvcResult submitted = mockMvc.perform(post("/api/claims/analyze")
                        .contentType(APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(request)))
                .andExpect(status().isOk())
                .andReturn();
        ClaimResultResponse result = objectMapper.readValue(
                submitted.getResponse().getContentAsByteArray(),
                ClaimResultResponse.class
        );
        assertNotNull(result.claimId());
        assertTrue(result.claimId().matches("CLM-[A-Za-z0-9-]+"));

        ClaimResultResponse persisted = objectMapper.readValue(
                mockMvc.perform(get("/api/claims/{claimId}/result", result.claimId()))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsByteArray(),
                ClaimResultResponse.class
        );
        assertEquals(result, persisted);
        return persisted;
    }

    private LetterDraftsResponse generateAndReloadLetters(String claimId) throws Exception {
        LetterDraftsResponse letters = objectMapper.readValue(
                mockMvc.perform(post("/api/claims/{claimId}/letters", claimId))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsByteArray(),
                LetterDraftsResponse.class
        );
        assertEquals(claimId, letters.claimId());
        assertEquals(2, letters.documents().size());
        assertTrue(letters.documents().stream().allMatch(document ->
                Files.exists(RUNTIME_DIRECTORY.resolve("letters").resolve(document.filename()))
        ));
        return letters;
    }

    private AnalyzeClaimRequest aaravSurgeryRequest() {
        return new AnalyzeClaimRequest(
                "APP-GENERATED-PATIENT-AARAV",
                "Aarav Sen",
                true,
                "SURGERY_PREAUTHORIZATION",
                "Complete ACL tear and medial meniscus tear",
                true,
                LocalDate.parse("2026-12-15"),
                new BigDecimal("450000.00"),
                new BigDecimal("450000.00"),
                List.of(
                        new AnalyzeClaimRequest.ProcedureRequest(
                                "29888",
                                "Synthetic estimate line for CPT 29888",
                                true,
                                new BigDecimal("350000.00")
                        ),
                        new AnalyzeClaimRequest.ProcedureRequest(
                                "29881",
                                "Synthetic estimate line for CPT 29881",
                                true,
                                new BigDecimal("100000.00")
                        )
                ),
                null,
                List.of(
                        "SYNTHETIC_aarav_mri_report.txt",
                        "SYNTHETIC_aarav_surgeon_estimate.txt"
                ),
                true
        );
    }

    private AnalyzeClaimRequest priyaTherapyRequest() {
        return new AnalyzeClaimRequest(
                "APP-GENERATED-PATIENT-PRIYA",
                "Priya Sen",
                true,
                "PHYSICAL_THERAPY",
                "Chronic back pain",
                false,
                LocalDate.parse("2026-06-01"),
                new BigDecimal("30000.00"),
                null,
                List.of(new AnalyzeClaimRequest.ProcedureRequest(
                        "UNVERIFIED-PT-CODE",
                        "Unallocated synthetic invoice total; not a verified procedure line",
                        false,
                        new BigDecimal("30000.00")
                )),
                null,
                List.of("SYNTHETIC_priya_pt_invoice.txt"),
                true
        );
    }
}
