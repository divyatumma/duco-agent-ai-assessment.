package com.duco.dto;

import java.util.List;

public record LetterDraftsResponse(
        String claimId,
        String draftStatus,
        boolean readyForSubmission,
        List<String> missingRequiredFields,
        List<LetterDocument> documents
) {
    public LetterDraftsResponse {
        missingRequiredFields = List.copyOf(missingRequiredFields);
        documents = List.copyOf(documents);
    }

    public record LetterDocument(
            String filename,
            String insurer,
            String payerRole,
            String status,
            List<String> missingRequiredFields,
            String content
    ) {
        public LetterDocument {
            missingRequiredFields = List.copyOf(missingRequiredFields);
        }
    }
}
