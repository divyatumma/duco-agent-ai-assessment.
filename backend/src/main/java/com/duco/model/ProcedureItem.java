package com.duco.model;

import java.math.BigDecimal;

public record ProcedureItem(
        String code,
        String description,
        BigDecimal billedAmount
) {
}
