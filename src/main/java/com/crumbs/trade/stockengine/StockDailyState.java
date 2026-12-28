package com.crumbs.trade.stockengine;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDate;

@Entity
@Table(name = "stock_daily_state")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StockDailyState {

    @Id
    private String symbol;

    // Last completed trading day rolled into this state (prevents double-rolling & detects gaps)
    private LocalDate lastRolledDate;

    // Comma-separated last 49 completed daily closes (oldest -> newest) for exact rolling 20MA/50MA
    @Column(length = 1200)
    private String last49Closes;

    @Column(precision = 14, scale = 4) private BigDecimal prevClose;
    @Column(precision = 14, scale = 6) private BigDecimal prevAvgGain;
    @Column(precision = 14, scale = 6) private BigDecimal prevAvgLoss;
    @Column(precision = 14, scale = 4) private BigDecimal prevAtr14;

    // Static Pivot & CPR valid for the current trading day (derived from previous day's H/L/C)
    @Column(precision = 14, scale = 2) private BigDecimal pivot;
    @Column(precision = 14, scale = 2) private BigDecimal cprBc;
    @Column(precision = 14, scale = 2) private BigDecimal cprTc;
    @Column(precision = 14, scale = 2) private BigDecimal r1;
    @Column(precision = 14, scale = 2) private BigDecimal s1;

    // Wilder SuperTrend(10, 3) state as of lastRolledDate
    @Column(precision = 14, scale = 4) private BigDecimal prevAtr10;
    @Column(precision = 14, scale = 4) private BigDecimal prevFinalUpper;
    @Column(precision = 14, scale = 4) private BigDecimal prevFinalLower;
    private Boolean prevUptrend;
}
