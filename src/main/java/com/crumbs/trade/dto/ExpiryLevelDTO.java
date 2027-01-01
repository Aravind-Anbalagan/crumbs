package com.crumbs.trade.dto;

import java.math.BigDecimal;

public record ExpiryLevelDTO(
        BigDecimal expiryHigh,
        BigDecimal expiryLow,
        BigDecimal expiryClose
) {}
