package com.duco.exception;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class GlobalExceptionHandlerTest {

    @Test
    void logsUnexpectedFailureTypeWithoutExceptionDetails() {
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            var response = new GlobalExceptionHandler().handleUnexpected(
                    new IllegalStateException("Sensitive patient details")
            );

            assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
            assertEquals("An unexpected server error occurred", response.getBody().get("error"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        ILoggingEvent event = appender.list.get(0);
        assertEquals(
                "Unexpected request failure (IllegalStateException)",
                event.getFormattedMessage()
        );
        assertFalse(event.getFormattedMessage().contains("Sensitive patient details"));
        assertNull(event.getThrowableProxy());
    }
}
