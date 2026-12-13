package com.crumbs.trade.dto;


import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import lombok.*;

public class DualVwapDtos {

    public enum CardStatus {
        READY,   // 1 of 2 signals active
        VOID,    // Cancelled before 2nd signal confirmed
        ENTRY,   // Both signals active (single-strike short leg open)
        TARGET,  // Closed at target
        SL,      // Closed at stop loss
        EXIT     // Closed by 1st opposite signal or EOD square-off
    }

    @Data @Builder @NoArgsConstructor @AllArgsConstructor
    public static class BoardResponse {
        private LocalDate tradeDate;
        private boolean liveToday;
        private String executionMode;       // LIVE | PAPER | OFF
        private boolean exactStrikeMode;
        private LocalDateTime updatedAt;
        private SummaryCounts summary;
        private List<SymbolBoardDto> symbols;
    }

    @Data @Builder @NoArgsConstructor @AllArgsConstructor
    public static class SummaryCounts {
        private int ready;
        private int entry;
        private int voided;
        private int target;
        private int sl;
        private int exit;
    }

    @Data @Builder @NoArgsConstructor @AllArgsConstructor
    public static class SymbolBoardDto {
        private String symbol;
        private String segment;             // NSE | MCX
        private String sessionStart;        // "09:15" | "16:00"
        private String sessionEnd;          // "15:30" | "23:30"
        private CardStatus latestStatus;

        // Active / latest price reference for chart overlays
        private String activeTradeAction;   // SELL PE | SELL CE
        private Integer activeEntryStrike;
        private BigDecimal activeEntryPrice;
        private BigDecimal currentPrice;    // Live LTP from MonitorOrderService (or latest point price)

        // Time-series line & signal highlights
        private List<PricePointDto> chartPoints;
        private List<SignalMarkerDto> chartMarkers;

        private SetupCardDto currentCard;
        private List<SetupCardDto> cards;
    }

    /** One (time, price) point along the line chart */
    @Data @Builder @NoArgsConstructor @AllArgsConstructor
    public static class PricePointDto {
        private LocalDateTime time;
        private BigDecimal price;
        private Integer strike;
        private String source;              // TREND_VWAP | VWAP_DOMINANCE | LIVE_LTP | ORDER_ENTRY | ORDER_EXIT
    }

    /** Highlighted signal pin placed directly on the time-series line */
    @Data @Builder @NoArgsConstructor @AllArgsConstructor
    public static class SignalMarkerDto {
        private LocalDateTime time;
        private BigDecimal price;
        private Integer strike;
        private String tag;                 // READY | VOID | ENTRY | SIDEWAYS | HOLD | EXIT | SL | TARGET
        private String source;              // TREND_VWAP | VWAP_DOMINANCE | RISK_ENGINE
        private String signalType;
        private String tradeAction;         // SELL PE | SELL CE
        private String tradeCycleId;
        private String detail;
    }

    @Data @Builder @NoArgsConstructor @AllArgsConstructor
    public static class SetupCardDto {
        private int cardNumber;
        private String tradeCycleId;
        private String symbol;
        private String bias;                // BULL | BEAR
        private String tradeAction;         // SELL PE | SELL CE
        private CardStatus status;
        private int activeStage;            // 1=READY, 2=ENTRY/VOID, 3=SL/TARGET/EXIT
        private boolean holdingSideways;

        private SignalLampDto trendVwap;
        private SignalLampDto vwapDominance;

        private LocalDateTime readyAt;
        private Integer readyStrike;
        private LocalDateTime voidAt;
        private String voidReason;

        private LocalDateTime entryAt;
        private Integer entryStrike;
        private BigDecimal entryPrice;      // Order entry price (or alert option price)
        private BigDecimal currentPrice;    // Live LTP while ENTRY is active
        private String tradingSymbol;
        private Integer quantity;
        private String orderMode;           // LIVE | PAPER | SIGNAL_ONLY

        private LocalDateTime closedAt;
        private Integer exitStrike;
        private BigDecimal exitPrice;
        private String outcomeReason;

        private List<CardEventDto> events;
    }

    @Data @Builder @NoArgsConstructor @AllArgsConstructor
    public static class SignalLampDto {
        private String name;
        private boolean active;
        private String signalType;
        private Integer strike;
        private LocalDateTime triggeredAt;
    }

    @Data @Builder @NoArgsConstructor @AllArgsConstructor
    public static class CardEventDto {
        private Long alertId;
        private LocalDateTime time;
        private String source;
        private String signalType;
        private Integer strike;
        private BigDecimal price;
        private String tag;
        private String detail;
    }
}