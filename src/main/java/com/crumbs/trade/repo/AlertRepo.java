package com.crumbs.trade.repo;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crumbs.trade.entity.Alert;

public interface AlertRepo extends JpaRepository<Alert, Long> {
    List<Alert> findByStrategyName(String strategyName);
    List<Alert> findByStrategyNameAndSignalType(String strategyName, String signalType);
    List<Alert> findBySentAtBetween(LocalDateTime from, LocalDateTime to);

    @Modifying
    @Query("delete from Alert a")
    void deleteAll();

    // ── Dominance alerts — filter by symbol + signalType only
    //    strategyName removed: saved as "VWAP_DOMINANCE" by StraddleIntradayService
    //    but queried as "VWAP_OPTION_SELLER" by DominanceService → always 0 results
    @Query("""
        SELECT a FROM Alert a
        WHERE a.symbol     = :symbol
          AND a.signalType IN ('VWAP_DOMINANCE_CE', 'VWAP_DOMINANCE_PE')
        ORDER BY a.sentAt DESC
        """)
    List<Alert> findTopDominanceAlerts(
            @Param("symbol")   String symbol,
            Pageable           pageable);

    // ── Crossover alerts — filter by symbol + signalType + time window
    @Query("""
        SELECT a FROM Alert a
        WHERE a.symbol     = :symbol
          AND a.signalType IN ('CE_PE_CROSSOVER', 'PE_CE_CROSSOVER')
          AND a.sentAt    >= :since
        ORDER BY a.sentAt DESC
        """)
    List<Alert> findRecentCrossoverAlerts(
            @Param("symbol") String symbol,
            @Param("since")  LocalDateTime since);

    // ── Recent dominance alerts — for SL check (last N ticks)
    @Query("""
        SELECT a FROM Alert a
        WHERE a.symbol     = :symbol
          AND a.signalType IN ('VWAP_DOMINANCE_CE', 'VWAP_DOMINANCE_PE')
          AND a.sentAt    >= :since
        ORDER BY a.sentAt DESC
        """)
    List<Alert> findRecentDominanceAlerts(
            @Param("symbol") String symbol,
            @Param("since")  LocalDateTime since);

    // Chronological TREND_VWAP + VWAP_DOMINANCE alerts for a trading day (all symbols — uses idx_alert_sent_at)
    @Query("""
        SELECT a FROM Alert a
        WHERE a.symbol IS NOT NULL
          AND a.sentAt >= :from
          AND a.sentAt <  :to
          AND (
                (a.strategyName = 'TREND_VWAP' AND a.signalType IN ('BULLISH', 'BEARISH', 'SIDEWAYS'))
             OR a.signalType IN ('VWAP_DOMINANCE_CE', 'VWAP_DOMINANCE_PE')
          )
        ORDER BY a.sentAt ASC, a.id ASC
        """)
    List<Alert> findDualVwapAlertsForWindow(
            @Param("from") LocalDateTime from,
            @Param("to")   LocalDateTime to);

    // Chronological TREND_VWAP + VWAP_DOMINANCE alerts for a trading day (optional symbol filter)
    @Query("""
        SELECT a FROM Alert a
        WHERE a.symbol IS NOT NULL
          AND a.sentAt >= :from
          AND a.sentAt <  :to
          AND (
                (a.strategyName = 'TREND_VWAP' AND a.signalType IN ('BULLISH', 'BEARISH', 'SIDEWAYS'))
             OR a.signalType IN ('VWAP_DOMINANCE_CE', 'VWAP_DOMINANCE_PE')
          )
          AND (CAST(:symbol AS string) IS NULL OR UPPER(TRIM(a.symbol)) = UPPER(CAST(:symbol AS string)))
        ORDER BY a.sentAt ASC, a.id ASC
        """)
    List<Alert> findDualVwapAlertsForWindow(
            @Param("from")   LocalDateTime from,
            @Param("to")     LocalDateTime to,
            @Param("symbol") String symbol);

    // Recent dates present in the alert table (for UI date dropdown & latest session resolution)
    @Query(value = """
        SELECT DISTINCT CAST(sent_at AS DATE)
        FROM alert
        WHERE symbol IS NOT NULL
          AND (
                (strategy_name = 'TREND_VWAP' AND signal_type IN ('BULLISH', 'BEARISH', 'SIDEWAYS'))
             OR signal_type IN ('VWAP_DOMINANCE_CE', 'VWAP_DOMINANCE_PE')
          )
        ORDER BY 1 DESC
        LIMIT 30
        """, nativeQuery = true)
    List<java.sql.Date> findRecentDualVwapDates();

    // Fetches all available TREND_VWAP + VWAP_DOMINANCE alerts in chronological order
    @Query("""
        SELECT a FROM Alert a
        WHERE a.symbol IS NOT NULL
          AND (
                (a.strategyName = 'TREND_VWAP' AND a.signalType IN ('BULLISH', 'BEARISH', 'SIDEWAYS'))
             OR a.signalType IN ('VWAP_DOMINANCE_CE', 'VWAP_DOMINANCE_PE')
          )
        ORDER BY a.sentAt ASC, a.id ASC
        """)
    List<Alert> findAllDualVwapAlerts();
}
