package com.duco.controller;

import com.duco.dto.CobResultResponse;
import com.duco.service.CobService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/cob")
public class CobController {

    private final CobService cobService;

    public CobController(CobService cobService) {
        this.cobService = cobService;
    }

    @GetMapping("/{patientId}")
    public ResponseEntity<CobResultResponse> determine(@PathVariable String patientId) {
        return ResponseEntity.ok(cobService.determine(patientId));
    }
}
