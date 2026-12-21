package com.crumbs.trade.advisory;

import jakarta.persistence.*;
import lombok.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Entity
@Table(name = "advisory_ledger", indexes = {
        @Index(name = "idx_timestamp", columnList = "timestamp DESC"),
        @Index(name = "idx_status_timestamp", columnList = "status, timestamp DESC"),
        @Index(name = "idx_symbol_timestamp", columnList = "symbol, timestamp DESC"),
        @Index(name = "idx_source_status_broker", columnList = "source, status, broker")
})
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AdvisoryLedger {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // --- Core Identifiers ---
    private String symbol;

    @Column(name = "expiry_date")
    private String expiryDate;

    // 🚀 THE LAST UPDATE DATE (Updates every single day the cron runs)
    @Column(nullable = false)
    private LocalDateTime timestamp;

    // 🚀 NSE CYCLE TRACKING: Mark which cycle this trade belongs to
    @Column(name = "cycle_start_date")
    private LocalDate cycleStartDate;  // Day after last Tuesday expiry

    @Column(name = "cycle_end_date")
    private LocalDate cycleEndDate;    // Last Tuesday of month

    // --- Technical State ---
    private String status; // SYSTEM: ACTIVE or HISTORY | BROKER: OPEN or CLOSED

    @Column(name = "spot_price", precision = 10, scale = 2)
    private BigDecimal spotPrice;

    @Column(name = "daily_trend")
    private String dailyTrend;

    @Column(precision = 10, scale = 2)
    private BigDecimal atr14;

    @Column(name = "india_vix", precision = 10, scale = 2)
    private BigDecimal indiaVix;

    @Column(precision = 10, scale = 2)
    private BigDecimal pcr;

    // --- Samco Institutional Walls ---
    @Column(name = "put_wall_strike", precision = 10, scale = 2)
    private BigDecimal putWallStrike;

    @Column(name = "put_wall_oi")
    private BigDecimal putWallOi;

    @Column(name = "call_wall_strike", precision = 10, scale = 2)
    private BigDecimal callWallStrike;

    @Column(name = "call_wall_oi")
    private BigDecimal callWallOi;

    @Column(name = "max_pain_strike", precision = 10, scale = 2)
    private BigDecimal maxPainStrike;

    // --- THE TRADE DATA (Carried over during MAINTAIN) ---
    @Column(name = "recommended_strike", precision = 10, scale = 2)
    private BigDecimal recommendedStrike;

    @Column(name = "option_type")
    private String optionType;

    @Column(name = "entry_premium", precision = 10, scale = 2)
    private BigDecimal entryPremium;

    @Column(name = "entry_delta", precision = 10, scale = 4)
    private BigDecimal entryDelta;

    @Column(name = "entry_iv", precision = 10, scale = 2)
    private BigDecimal entryIv;

    // THE ORIGINAL ENTRY DATE (Stays exactly the same during MAINTAIN loops)
    @Column(name = "entry_date")
    private LocalDateTime entryDate;

    // --- Output & Reasoning ---
    @Column(name = "action_taken")
    private String actionTaken;

    @Column(length = 1000)
    private String reasoning;

    @Column(name = "smc_signal")
    private String smcSignal;

    @Column(name = "exit_premium", precision = 10, scale = 2)
    private BigDecimal exitPremium;

    @Column(name = "realized_pnl", precision = 10, scale = 2)
    private BigDecimal realizedPnl;

    @Column(name = "current_premium", precision = 10, scale = 2)
    private BigDecimal currentPremium;

    @Column(name = "unrealized_pnl", precision = 10, scale = 2)
    private BigDecimal unrealizedPnl;

    // --- Position Tracking Additions ---
    @Column(name = "days_in_position")
    private Integer daysInPosition;

    @Column(name = "previous_record_id")
    private Long previousRecordId;

    @Column(name = "previous_status", length = 50)
    private String previousStatus;

    @Column(name = "previous_action", length = 50)
    private String previousAction;

    @Builder.Default
    @Column(name = "is_new_day", columnDefinition = "boolean default true")
    private Boolean isNewDay = true;

    @Column(name = "lot_size")
    private Integer lotSize;

    // --- 20-Day Swing Anchors (Locked at Entry) ---
    @Column(name = "anchor_swing_low", precision = 10, scale = 2)
    private BigDecimal anchorSwingLow;

    @Column(name = "anchor_swing_high", precision = 10, scale = 2)
    private BigDecimal anchorSwingHigh;

    @Column(name = "market_zone", length = 50)
    private String marketZone;

    @Column(name = "expiry_high_anchor", precision = 10, scale = 2)
    private BigDecimal expiryHighAnchor;

    @Column(name = "expiry_low_anchor", precision = 10, scale = 2)
    private BigDecimal expiryLowAnchor;

    @Column(name = "suggestion", columnDefinition = "TEXT")
    private String suggestion;

    // --- Broker Position Monitoring Additions ---
    @Builder.Default
    @Column(name = "source", length = 20, columnDefinition = "varchar(20) default 'SYSTEM'")
    private String source = "SYSTEM"; // SYSTEM or BROKER

    @Column(name = "broker", length = 20)
    private String broker; // ANGELONE or ZERODHA

    @Column(name = "exchange", length = 20)
    private String exchange;

    @Column(name = "tradingsymbol", length = 100)
    private String tradingsymbol;

    @Column(name = "product", length = 30)
    private String product;

    @Column(name = "instrument_type", length = 10)
    private String instrumentType; // CE, PE, FUT, EQ

    @Column(name = "side", length = 10)
    private String side; // BUY or SELL

    @Column(name = "quantity")
    private Integer quantity; // signed: > 0 BUY, < 0 SELL

    @Column(name = "hedged")
    private Boolean hedged;

    @Column(name = "strategy_label", length = 50)
    private String strategyLabel;

    @Column(name = "health_status", length = 20)
    private String healthStatus; // OK, WATCH, WARNING, CRITICAL

    // Frozen on first enriched observation (enables multi-week OI drift checks)
    @Column(name = "entry_spot_price", precision = 10, scale = 2)
    private BigDecimal entrySpotPrice;

    @Column(name = "entry_strike_oi")
    private BigDecimal entryStrikeOi;

    @Column(name = "current_strike_oi")
    private BigDecimal currentStrikeOi;

    @Column(name = "oi_change_pct_vs_entry", precision = 10, scale = 2)
    private BigDecimal oiChangePctVsEntry;

    // Peak/drawdown & consecutive bleed tracking
    @Column(name = "peak_pnl", precision = 12, scale = 2)
    private BigDecimal peakPnl;

    @Column(name = "worst_pnl", precision = 12, scale = 2)
    private BigDecimal worstPnl;

    @Column(name = "prev_pnl", precision = 12, scale = 2)
    private BigDecimal prevPnl;

    @Builder.Default
    @Column(name = "consecutive_bleed_count", columnDefinition = "integer default 0")
    private Integer consecutiveBleedCount = 0;

    // Alert deduplication
    @Column(name = "last_alert_key", length = 500)
    private String lastAlertKey;

    @Column(name = "last_notified_pnl", precision = 12, scale = 2)
    private BigDecimal lastNotifiedPnl;

    @Column(name = "last_notified_at")
    private LocalDateTime lastNotifiedAt;
}
