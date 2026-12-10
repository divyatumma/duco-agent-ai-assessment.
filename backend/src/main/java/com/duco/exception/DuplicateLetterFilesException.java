package com.duco.exception;

public class DuplicateLetterFilesException extends RuntimeException {

    public DuplicateLetterFilesException() {
        super("Authorization letter documents already exist for this claim");
    }
}
