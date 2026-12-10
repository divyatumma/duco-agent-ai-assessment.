package com.duco.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.util.List;

@ResponseStatus(HttpStatus.CONFLICT)
public class ClaimNotReadyForLettersException extends RuntimeException {

    private final List<String> missingRequiredFields;

    public ClaimNotReadyForLettersException(String reason) {
        this(reason, List.of());
    }

    public ClaimNotReadyForLettersException(String reason, List<String> missingRequiredFields) {
        super(reason);
        this.missingRequiredFields = List.copyOf(missingRequiredFields);
    }

    public List<String> getMissingRequiredFields() {
        return missingRequiredFields;
    }
}
