package com.vyomin.core_api.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.Map;

/**
 * Keeps price_daily current for the configured ticker basket.
 *
 * Until this existed, nothing refreshed prices at all: ScheduledIngestionService's nightly run
 * covers Finnhub companies and GDELT only, and the Stooq backfill was reachable solely through
 * PriceBackfillRunner (@Profile("backfill")), a manual one-shot. Prices therefore froze at
 * whenever someone last ran that profile by hand, and Event Study charted months-old data as if
 * it were live.
 *
 * Deliberately a short rolling window rather than a full re-backfill. Stooq's CSV endpoint is
 * date-ranged and the upsert is idempotent, so re-fetching the last couple of weeks costs a few
 * hundred bytes per ticker and transparently repairs any gap left by a missed run - which matters
 * because this is a Render instance that spins down when idle and will miss runs. The heavy
 * 2-year fetch stays where it belongs, in the manual backfill profile and the first-time
 * on-demand path.
 *
 * This is NOT the only refresh path: PriceBackfillService.ensureTickersAvailable() repeats the
 * staleness check on the request path, because an instance that was asleep at 02:30 never runs
 * this method at all.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ScheduledPriceRefreshService {

    private final PriceBackfillService priceBackfillService;

    @Value("${stooq.refresh.window-days:14}")
    private long refreshWindowDays;

    // 02:30, staggered behind ScheduledIngestionService's 02:00 GDELT+Finnhub run so the two
    // aren't contending for the 5-connection Hikari pool on a 512MB box. Both share the task
    // scheduler, so overlap would serialise them anyway - the offset just keeps the logs honest
    // about which one is slow.
    @Scheduled(cron = "${stooq.refresh.cron:0 30 2 * * *}")
    public void refreshPrices() {
        LocalDate end = LocalDate.now();
        LocalDate start = end.minusDays(refreshWindowDays);
        log.info("Starting scheduled price refresh for window [{}, {}]", start, end);
        try {
            Map<String, Object> summary = priceBackfillService.backfill(start, end);
            log.info("Scheduled price refresh finished: {}", summary);
        } catch (Exception e) {
            // backfill() already swallows per-ticker failures; this is the belt-and-braces guard
            // that keeps an unexpected throw from killing the scheduler thread for every other
            // @Scheduled job in the app.
            log.error("Scheduled price refresh failed: {}", e.getMessage(), e);
        }
    }
}
