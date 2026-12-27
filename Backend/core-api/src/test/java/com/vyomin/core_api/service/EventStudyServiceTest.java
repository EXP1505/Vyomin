package com.vyomin.core_api.service;

import com.vyomin.core_api.dto.EventStudyDtos.EventStudyRequest;
import com.vyomin.core_api.dto.EventStudyDtos.WindowSummary;
import com.vyomin.core_api.model.PriceDaily;
import com.vyomin.core_api.repository.DyadEventProjection;
import com.vyomin.core_api.repository.GdeltEventHistoryRepository;
import com.vyomin.core_api.repository.PriceDailyRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EventStudyServiceTest {

    private static final LocalDate START = LocalDate.parse("2026-12-01");
    private static final int TRADING_DAYS = 20;
    // The last 2 days have no forward return yet, as with any date range ending today.
    private static final int DAYS_WITH_RETURNS = 18;

    @Test
    void eventsOnEveryDayWithAReturnAreSaturatedRatherThanSignificant() {
        WindowSummary summary = runWithEventsOnFirst(DAYS_WITH_RETURNS);

        assertThat(summary.coverage()).isLessThan(new BigDecimal("0.98"));
        assertThat(summary.bootstrapStatus()).isEqualTo("INVALID_SATURATED");
        assertThat(summary.bootstrapPValue()).isNull();
    }

    @Test
    void eventsOnSomeDaysAreStillTested() {
        WindowSummary summary = runWithEventsOnFirst(9);

        assertThat(summary.bootstrapStatus()).isEqualTo("OK");
        assertThat(summary.bootstrapPValue()).isNotNull();
    }

    private WindowSummary runWithEventsOnFirst(int eventDays) {
        GdeltEventHistoryRepository events = mock(GdeltEventHistoryRepository.class);
        PriceDailyRepository prices = mock(PriceDailyRepository.class);
        ForwardReturnService returns = mock(ForwardReturnService.class);

        List<PriceDaily> calendar = IntStream.range(0, TRADING_DAYS)
                .mapToObj(i -> PriceDaily.builder().ticker("SPY").tradeDate(START.plusDays(i)).build()).toList();
        when(prices.findByTickerOrderByTradeDateAsc("SPY")).thenReturn(calendar);
        when(returns.resolveBaselineTradingDay(any())).thenAnswer(call -> call.getArgument(0));
        when(returns.basketForwardReturn(any(), any(), anyInt())).thenAnswer(call -> {
            int day = (int) (((LocalDate) call.getArgument(1)).toEpochDay() - START.toEpochDay());
            return day < DAYS_WITH_RETURNS
                    ? new BasketForwardReturn(new BigDecimal("0.001").multiply(BigDecimal.valueOf(day * day % 7)), 1, 1)
                    : new BasketForwardReturn(null, 0, 1);
        });
        List<DyadEventProjection> dyads = IntStream.range(0, eventDays).mapToObj(i -> {
            DyadEventProjection event = mock(DyadEventProjection.class);
            when(event.getEventDate()).thenReturn(START.plusDays(i));
            when(event.getArticleCount()).thenReturn(1L);
            return event;
        }).toList();
        when(events.findDyadEvents(any(), any(), any(), any(), any())).thenReturn(dyads);

        return new EventStudyService(events, prices, returns)
                .runEventStudy(new EventStudyRequest("Fight", "USA", "CHN", START,
                        START.plusDays(TRADING_DAYS - 1), List.of("LMT"), List.of(1)))
                .summary().get(0);
    }
}
