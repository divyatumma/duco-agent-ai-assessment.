package com.duco.controller;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ClaimResultResponse;
import com.duco.dto.LetterDraftsResponse;
import com.duco.exception.ClaimNotFoundException;
import com.duco.exception.ClaimNotReadyForLettersException;
import com.duco.exception.DuplicateLetterFilesException;
import com.duco.service.ClaimService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ClaimController.class)
class ClaimControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ClaimService claimService;

    @Test
    void analyzesValidClaimAndReturnsTypedResponse() throws Exception {
        when(claimService.analyze(any(AnalyzeClaimRequest.class))).thenReturn(
                new ClaimResultResponse(
                        "CLM-test",
                        "AARAV001",
                        "VALIDATED",
                        false,
                        "Insurer2",
                        "Insurer1",
                        new BigDecimal("100.00"),
                        new BigDecimal("80.00"),
                        new BigDecimal("10.00"),
                        new BigDecimal("10.00"),
                        List.of("Calculation completed.")
                )
        );

        mockMvc.perform(post("/api/claims/analyze")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "AARAV001",
                                  "patientName": "Aarav Sen",
                                  "patientNameVerified": true,
                                  "claimType": "SURGERY",
                                  "diagnosis": "Complete ACL tear",
                                  "diagnosisVerified": true,
                                  "serviceDate": "2026-04-01",
                                  "claimAmount": 100.00,
                                  "procedures": [
                                    {
                                      "procedureCode": "ACL",
                                      "description": "ACL reconstruction",
                                      "medicalCodeVerified": true,
                                      "amount": 100.00
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.claimId").value("CLM-test"))
                .andExpect(jsonPath("$.status").value("VALIDATED"))
                .andExpect(jsonPath("$.reviewRequired").value(false))
                .andExpect(jsonPath("$.primaryPayment").value(80.00));

        verify(claimService).analyze(any(AnalyzeClaimRequest.class));
    }

    @Test
    void rejectsInvalidRequestBeforeCallingService() throws Exception {
        mockMvc.perform(post("/api/claims/analyze")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": " ",
                                  "patientName": "Aarav Sen",
                                  "patientNameVerified": true,
                                  "claimType": "SURGERY",
                                  "diagnosis": "Complete ACL tear",
                                  "diagnosisVerified": true,
                                  "serviceDate": "2026-04-01",
                                  "claimAmount": 100.00,
                                  "procedures": [
                                    {
                                      "procedureCode": "ACL",
                                      "description": "ACL reconstruction",
                                      "medicalCodeVerified": true,
                                      "amount": 100.00
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("patientId: must not be blank"));

        verifyNoInteractions(claimService);
    }

    @Test
    void rejectsNegativeClaimAndProcedureAmounts() throws Exception {
        mockMvc.perform(post("/api/claims/analyze")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "patientId": "AARAV001",
                                  "patientName": "Aarav Sen",
                                  "patientNameVerified": true,
                                  "claimType": "SURGERY",
                                  "diagnosis": "Complete ACL tear",
                                  "diagnosisVerified": true,
                                  "serviceDate": "2026-04-01",
                                  "claimAmount": -100.00,
                                  "procedures": [
                                    {
                                      "procedureCode": "ACL",
                                      "description": "ACL reconstruction",
                                      "medicalCodeVerified": true,
                                      "amount": -100.00
                                    }
                                  ]
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        verifyNoInteractions(claimService);
    }

    @Test
    void returnsConsistentErrorForMalformedJson() throws Exception {
        mockMvc.perform(post("/api/claims/analyze")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Invalid or malformed JSON"));

        verifyNoInteractions(claimService);
    }

    @Test
    void retrievesPreviouslyAnalyzedResult() throws Exception {
        when(claimService.getResult("CLM-test")).thenReturn(
                new ClaimResultResponse(
                        "CLM-test",
                        "AARAV001",
                        "REVIEW_REQUIRED",
                        true,
                        "Insurer2",
                        "Insurer1",
                        new BigDecimal("100.00"),
                        null,
                        null,
                        null,
                        List.of("Coverage rules need review.")
                )
        );

        mockMvc.perform(get("/api/claims/CLM-test/result"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.claimId").value("CLM-test"))
                .andExpect(jsonPath("$.status").value("REVIEW_REQUIRED"))
                .andExpect(jsonPath("$.reviewRequired").value(true));

        verify(claimService).getResult("CLM-test");
    }

    @Test
    void returnsNotFoundWhenClaimResultDoesNotExist() throws Exception {
        when(claimService.getResult("CLM-missing"))
                .thenThrow(new ClaimNotFoundException("CLM-missing"));

        mockMvc.perform(get("/api/claims/CLM-missing/result"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("Claim result not found for ID: CLM-missing"));

        verify(claimService).getResult("CLM-missing");
    }

    @Test
    void hidesUnexpectedExceptionDetailsFromClient() throws Exception {
        when(claimService.getResult("CLM-failure"))
                .thenThrow(new IllegalStateException("internal implementation detail"));

        mockMvc.perform(get("/api/claims/CLM-failure/result"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("An unexpected server error occurred"));

        verify(claimService).getResult("CLM-failure");
    }

    @Test
    void generatesTypedDraftLettersForInsurers() throws Exception {
        when(claimService.generateLetters("CLM-test")).thenReturn(
                new LetterDraftsResponse(
                        "CLM-test",
                        "DRAFT_NEEDS_INFORMATION",
                        false,
                        List.of("requestedAmount"),
                        List.of(
                                new LetterDraftsResponse.LetterDocument(
                                        "CLM-test_Insurer2_PreAuth.txt",
                                        "Insurer2",
                                        "Primary",
                                        "DRAFT_NEEDS_INFORMATION",
                                        List.of("requestedAmount"),
                                        "PRE-AUTHORIZATION REQUEST - DRAFT"
                                ),
                                new LetterDraftsResponse.LetterDocument(
                                        "CLM-test_Insurer1_PreAuth.txt",
                                        "Insurer1",
                                        "Secondary",
                                        "DRAFT_NEEDS_INFORMATION",
                                        List.of("requestedAmount"),
                                        "COORDINATION REVIEW DRAFT"
                                )
                        )
                )
        );

        mockMvc.perform(post("/api/claims/CLM-test/letters"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.claimId").value("CLM-test"))
                .andExpect(jsonPath("$.readyForSubmission").value(false))
                .andExpect(jsonPath("$.documents[0].insurer").value("Insurer2"))
                .andExpect(jsonPath("$.documents[0].filename").value("CLM-test_Insurer2_PreAuth.txt"))
                .andExpect(jsonPath("$.documents[0].content").value(containsString("DRAFT")))
                .andExpect(jsonPath("$.documents[1].insurer").value("Insurer1"));

        verify(claimService).generateLetters("CLM-test");
    }

    @Test
    void returnsConflictWhenClaimIsNotReadyForLetters() throws Exception {
        when(claimService.generateLetters("CLM-review"))
                .thenThrow(new ClaimNotReadyForLettersException("Diagnosis is not verified."));

        mockMvc.perform(post("/api/claims/CLM-review/letters"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("Diagnosis is not verified."))
                .andExpect(jsonPath("$.missingRequiredFields").isArray());

        verify(claimService).generateLetters("CLM-review");
    }

    @Test
    void returnsConflictWhenLetterFilesAlreadyExist() throws Exception {
        when(claimService.generateLetters("CLM-duplicate"))
                .thenThrow(new DuplicateLetterFilesException());

        mockMvc.perform(post("/api/claims/CLM-duplicate/letters"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error")
                        .value("Authorization letter documents already exist for this claim"));

        verify(claimService).generateLetters("CLM-duplicate");
    }
}
