package com.crumbs.trade.advisory;

import java.math.BigDecimal;

public record TechContext(
        BigDecimal spotPrice,
        BigDecimal ma20,
        BigDecimal ma50,
        BigDecimal atr14,
        BigDecimal expiryHigh,
        BigDecimal expiryLow
) {}
