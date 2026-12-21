package com.crumbs.trade.advisory;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface AdvisoryLedgerRepository extends JpaRepository<AdvisoryLedger, Long> {

    // =========================================================================
    // ✅ EXISTING QUERIES (Guarded to SYSTEM rows where status is not filtered)
    // =========================================================================

    @Query(value = "SELECT * FROM advisory_ledger WHERE symbol = :symbol " +
            "AND COALESCE(source, 'SYSTEM') = 'SYSTEM' ORDER BY timestamp DESC LIMIT 1", nativeQuery = true)
    Optional<AdvisoryLedger> findTopBySymbolOrderByTimestampDesc(@Param("symbol") String symbol);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.symbol = :symbol " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.timestamp ASC")
    List<AdvisoryLedger> findBySymbolOrderByTimestampAsc(@Param("symbol") String symbol);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.symbol = :symbol " +
            "AND a.timestamp BETWEEN :startTime AND :endTime " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.timestamp ASC")
    List<AdvisoryLedger> findBySymbolAndTimestampBetweenOrderByTimestampAsc(
            @Param("symbol") String symbol,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    Optional<AdvisoryLedger> findTopBySymbolAndStatusOrderByTimestampDesc(String symbol, String status);

    List<AdvisoryLedger> findBySymbolAndStatus(String symbol, String status);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.symbol = :symbol AND a.actionTaken = :actionTaken " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.timestamp DESC")
    List<AdvisoryLedger> findBySymbolAndActionTakenOrderByTimestampDesc(
            @Param("symbol") String symbol, @Param("actionTaken") String actionTaken);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.symbol = :symbol " +
            "AND a.cycleStartDate = :cycleStartDate AND a.cycleEndDate = :cycleEndDate " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM'")
    List<AdvisoryLedger> findBySymbolAndCycleStartDateAndCycleEndDate(
            @Param("symbol") String symbol,
            @Param("cycleStartDate") LocalDate cycleStartDate,
            @Param("cycleEndDate") LocalDate cycleEndDate);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.timestamp >= :startTime " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.symbol ASC, a.timestamp ASC")
    List<AdvisoryLedger> findAllAfterTimestampOrderedBySymbolAndDate(@Param("startTime") LocalDateTime startTime);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.timestamp BETWEEN :startTime AND :endTime " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.symbol ASC, a.timestamp ASC")
    List<AdvisoryLedger> findAllInDateRangeOrderedBySymbolAndDate(
            @Param("startTime") LocalDateTime startTime, @Param("endTime") LocalDateTime endTime);

    @Query(value = "SELECT DISTINCT ON (symbol) * FROM advisory_ledger " +
            "WHERE status = 'ACTIVE' AND COALESCE(source, 'SYSTEM') = 'SYSTEM' " +
            "ORDER BY symbol, timestamp DESC", nativeQuery = true)
    List<AdvisoryLedger> findCurrentlyActivePositions();

    @Query("SELECT COUNT(*) FROM AdvisoryLedger a WHERE a.symbol = :symbol " +
            "AND a.cycleStartDate = :cycleStart AND a.cycleEndDate = :cycleEnd " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM'")
    long countTradesInCycle(@Param("symbol") String symbol,
                            @Param("cycleStart") LocalDate cycleStart,
                            @Param("cycleEnd") LocalDate cycleEnd);

    @Query("SELECT COUNT(*) FROM AdvisoryLedger a WHERE a.symbol = :symbol AND a.status = 'HISTORY' AND a.actionTaken = 'TARGET'")
    long countTargetHits(@Param("symbol") String symbol);

    @Query("SELECT COUNT(*) FROM AdvisoryLedger a WHERE a.symbol = :symbol AND a.status = 'HISTORY' AND a.actionTaken = 'SL'")
    long countStopLosses(@Param("symbol") String symbol);

    @Query("SELECT AVG(a.daysInPosition) FROM AdvisoryLedger a WHERE a.symbol = :symbol " +
            "AND a.daysInPosition > 0 AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM'")
    Double getAverageDaysInPosition(@Param("symbol") String symbol);

    @Query("SELECT COALESCE(SUM(a.realizedPnl), 0) FROM AdvisoryLedger a WHERE a.symbol = :symbol AND a.status = 'HISTORY'")
    BigDecimal getTotalRealizedPnL(@Param("symbol") String symbol);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.status = ?1 AND a.timestamp >= ?2 AND a.timestamp <= ?3 AND a.exitPremium IS NULL ORDER BY a.timestamp DESC")
    List<AdvisoryLedger> findByStatusAndTimestampBetweenAndExitPremiumIsNull(
            String status, LocalDateTime startTime, LocalDateTime endTime);

    // =========================================================================
    // ✅ ANALYTICS QUERIES
    // =========================================================================

    List<AdvisoryLedger> findByStatus(String status);

    List<AdvisoryLedger> findByStatusAndActionTaken(String status, String actionTaken);

    List<AdvisoryLedger> findByStatusOrderByTimestampAsc(String status);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.actionTaken = :actionTaken AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM'")
    List<AdvisoryLedger> findByActionTaken(@Param("actionTaken") String actionTaken);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.status = 'HISTORY' ORDER BY a.timestamp DESC")
    List<AdvisoryLedger> findAllClosedTrades();

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.status = 'ACTIVE' AND a.actionTaken IN ('NEW_ENTRY', 'MAINTAIN') ORDER BY a.entryDate DESC")
    List<AdvisoryLedger> findAllActiveTrades();

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.cycleStartDate = :cycleStart AND a.cycleEndDate = :cycleEnd " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.timestamp ASC")
    List<AdvisoryLedger> findByCycle(@Param("cycleStart") LocalDate cycleStart, @Param("cycleEnd") LocalDate cycleEnd);

    @Query("SELECT DISTINCT a.cycleStartDate, a.cycleEndDate FROM AdvisoryLedger a " +
            "WHERE COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.cycleStartDate DESC")
    List<Object[]> findAllDistinctCycles();

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.optionType = :optionType AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM'")
    List<AdvisoryLedger> findByOptionType(@Param("optionType") String optionType);

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.timestamp BETWEEN :from AND :to " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.timestamp ASC")
    List<AdvisoryLedger> findInDateRange(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    @Query("SELECT COUNT(*) FROM AdvisoryLedger a WHERE a.status = 'HISTORY' AND a.exitPremium IS NULL")
    long countMissingExitPremium();

    @Query("SELECT COUNT(*) FROM AdvisoryLedger a WHERE a.status = 'HISTORY' AND a.realizedPnl IS NULL AND a.actionTaken IN ('TARGET', 'SL')")
    long countMissingRealizedPnL();

    @Query("SELECT COUNT(*) FROM AdvisoryLedger a WHERE a.lotSize IS NULL AND a.status = 'HISTORY'")
    long countMissingLotSize();

    @Query("SELECT COUNT(*), " +
            "SUM(CASE WHEN a.actionTaken = 'TARGET' THEN 1 ELSE 0 END), " +
            "SUM(CASE WHEN a.actionTaken = 'SL' THEN 1 ELSE 0 END), " +
            "COALESCE(SUM(a.realizedPnl), 0) " +
            "FROM AdvisoryLedger a WHERE a.status = 'HISTORY'")
    Object[] getSummaryStats();

    @Query("SELECT a.symbol, " +
            "COUNT(*), " +
            "SUM(CASE WHEN a.actionTaken = 'TARGET' THEN 1 ELSE 0 END), " +
            "SUM(CASE WHEN a.actionTaken = 'SL' THEN 1 ELSE 0 END), " +
            "COALESCE(SUM(a.realizedPnl), 0), " +
            "AVG(a.daysInPosition) " +
            "FROM AdvisoryLedger a WHERE a.status = 'HISTORY' " +
            "GROUP BY a.symbol ORDER BY SUM(a.realizedPnl) DESC")
    List<Object[]> getPerSymbolStats();

    @Query("SELECT a.cycleStartDate, a.cycleEndDate, " +
            "COUNT(*), " +
            "SUM(CASE WHEN a.actionTaken = 'TARGET' THEN 1 ELSE 0 END), " +
            "SUM(CASE WHEN a.actionTaken = 'SL' THEN 1 ELSE 0 END), " +
            "COALESCE(SUM(a.realizedPnl), 0) " +
            "FROM AdvisoryLedger a WHERE a.status = 'HISTORY' " +
            "GROUP BY a.cycleStartDate, a.cycleEndDate ORDER BY a.cycleStartDate DESC")
    List<Object[]> getPerCycleStats();

    @Query("SELECT a.optionType, " +
            "COUNT(*), " +
            "SUM(CASE WHEN a.actionTaken = 'TARGET' THEN 1 ELSE 0 END), " +
            "SUM(CASE WHEN a.actionTaken = 'SL' THEN 1 ELSE 0 END), " +
            "COALESCE(SUM(a.realizedPnl), 0), " +
            "COALESCE(AVG(a.realizedPnl), 0) " +
            "FROM AdvisoryLedger a WHERE a.status = 'HISTORY' " +
            "GROUP BY a.optionType")
    List<Object[]> getPerOptionTypeStats();

    @Query("SELECT CAST(a.timestamp AS date), " +
            "SUM(a.realizedPnl) " +
            "FROM AdvisoryLedger a WHERE a.status = 'HISTORY' " +
            "GROUP BY CAST(a.timestamp AS date) ORDER BY CAST(a.timestamp AS date) ASC")
    List<Object[]> getDailyPnLTrend();

    @Query("SELECT a.symbol, a.actionTaken, COUNT(*), " +
            "AVG(a.atr14), AVG(a.daysInPosition), COALESCE(AVG(a.realizedPnl), 0) " +
            "FROM AdvisoryLedger a WHERE a.status = 'HISTORY' " +
            "GROUP BY a.symbol, a.actionTaken ORDER BY a.symbol")
    List<Object[]> getATREffectiveness();

    // =========================================================================
    // 🆕 BROKER MONITORING QUERIES (source = 'BROKER', status = 'OPEN'/'CLOSED')
    // =========================================================================

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.symbol = :symbol " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.timestamp DESC")
    List<AdvisoryLedger> findSystemBySymbolDesc(@Param("symbol") String symbol, Pageable pageable);

    default Optional<AdvisoryLedger> findTopSystemBySymbol(String symbol) {
        return findSystemBySymbolDesc(symbol, PageRequest.of(0, 1)).stream().findFirst();
    }

    @Query("SELECT a FROM AdvisoryLedger a WHERE a.symbol = :symbol AND a.status = :status " +
            "AND COALESCE(a.source, 'SYSTEM') = 'SYSTEM' ORDER BY a.timestamp DESC")
    List<AdvisoryLedger> findSystemBySymbolAndStatusDesc(
            @Param("symbol") String symbol, @Param("status") String status, Pageable pageable);

    default Optional<AdvisoryLedger> findTopSystemBySymbolAndStatus(String symbol, String status) {
        return findSystemBySymbolAndStatusDesc(symbol, status, PageRequest.of(0, 1)).stream().findFirst();
    }

    List<AdvisoryLedger> findBySourceAndStatusOrderByEntryDateDesc(String source, String status);

    List<AdvisoryLedger> findByBrokerAndSourceAndStatus(String broker, String source, String status);
}
