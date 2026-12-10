package com.duco.controller;

import com.duco.dto.CobResultResponse;
import com.duco.service.CobService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(CobController.class)
class CobControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private CobService cobService;

    @Test
    void returnsReviewRequiredResponseWhenPayerOrderIsUnavailable() throws Exception {
        when(cobService.determine("patient-under-test")).thenReturn(
                new CobResultResponse(
                        "patient-under-test",
                        null,
                        null,
                        "No policy records were found.",
                        List.of(),
                        true
                )
        );

        mockMvc.perform(get("/api/cob/patient-under-test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.patientId").value("patient-under-test"))
                .andExpect(jsonPath("$.primaryPlan").doesNotExist())
                .andExpect(jsonPath("$.secondaryPlan").doesNotExist())
                .andExpect(jsonPath("$.reason").value("No policy records were found."))
                .andExpect(jsonPath("$.reviewRequired").value(true));

        verify(cobService).determine("patient-under-test");
    }

    @Test
    void mapsCobServiceIllegalArgumentToBadRequest() throws Exception {
        when(cobService.determine(anyString())).thenThrow(
                new IllegalArgumentException("patientId must not be blank")
        );

        mockMvc.perform(get("/api/cob/patient-under-test"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("patientId must not be blank"));

        verify(cobService).determine("patient-under-test");
    }
}
