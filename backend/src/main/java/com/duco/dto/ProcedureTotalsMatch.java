package com.duco.dto;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Documented
@Constraint(validatedBy = ProcedureTotalsMatchValidator.class)
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface ProcedureTotalsMatch {

    String message() default "Procedure billed amounts must add up to the claim billed amount";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
