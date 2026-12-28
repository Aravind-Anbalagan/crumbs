package com.crumbs.trade.stockengine;

import org.springframework.data.jpa.repository.JpaRepository;

public interface StockDailyStateRepo extends JpaRepository<StockDailyState, String> {}
