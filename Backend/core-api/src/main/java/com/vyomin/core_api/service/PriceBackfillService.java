package com.vyomin.core_api.service;

import com.vyomin.core_api.repository.PriceDailyRepository;
import com.vyomin.core_api.service.stooq.StooqPriceClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.StringReader;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Backfills daily OHLCV history from Stooq into price_daily for the configured ticker set.
 * Never throws out of backfill(): a per-ticker failure is logged and recorded in the summary so
 * one bad symbol doesn't stop the rest.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PriceBackfillService {

    private static final List<String> EXPECTED_HEADER = List.of("Date", "Open", "High", "Low", "Close", "Volume");
    private static final int MAX_ATTEMPTS = 2;
    private static final long RETRY_BACKOFF_MS = 2000;

    private final StooqPriceClient stooqPriceClient;
    private final PriceDailyRepository priceDailyRepository;
    private final ForwardReturnService forwardReturnService;
    private final EventStudyService eventStudyService;

    // Guards the on-demand path from hammering Stooq when it's down or rate-limiting: without it
    // a stale ticker would re-attempt (and burn 2 x 15s of read timeout) on every single Event
    // Study request. Keyed by ticker, holds the last attempt regardless of outcome.
    private final Map<String, Instant> lastRefreshAttempt = new ConcurrentHashMap<>();

    @Value("#{'${vyomin.analysis.tickers}'.split(',')}")
    private List<String> tickers;

    @Value("${stooq.backfill.ticker-delay-ms:1500}")
    private long tickerDelayMs;

    // Calendar days, not trading days: 4 clears a normal Fri->Mon weekend plus one holiday
    // without declaring Monday-morning data stale before the US close has even happened.
    @Value("${stooq.refresh.stale-after-days:4}")
    private long staleAfterDays;

    @Value("${stooq.refresh.retry-cooldown-minutes:60}")
    private long retryCooldownMinutes;

    // Rolling window for a refresh (as opposed to a first-time fetch). Stooq upserts are
    // idempotent, so overlapping the last known date by a wide margin is free and self-heals any
    // gap left by a missed run, while keeping each CSV to a few hundred bytes.
    @Value("${stooq.refresh.window-days:14}")
    private long refreshWindowDays;

    /**
     * On-demand counterpart to backfill(): makes sure each requested ticker is both present and
     * current before an Event Study reads it.
     *
     * Two cases are handled, and the distinction matters for how much is fetched:
     *  - no rows at all -> full 2-year history, so Event Study isn't limited to the fixed
     *    vyomin.analysis.tickers list; a user can type any Stooq-listed symbol and get a real
     *    analysis instead of "0 testable" from an empty table.
     *  - rows present but max(trade_date) older than stale-after-days -> short rolling-window
     *    top-up only.
     *
     * The staleness branch exists because the nightly job is not a reliable refresh on its own:
     * this runs on a Render instance that spins down when idle, so a 2am cron can simply never
     * fire. Checking here makes the request path self-healing - whatever the scheduler missed
     * gets picked up by the next person who opens Event Study. (Before this existed, present
     * tickers were skipped unconditionally and prices silently froze at whenever the last manual
     * --spring.profiles.active=backfill run happened.)
     *
     * Runs synchronously on the caller's request thread: a top-up is one small CSV per stale
     * ticker, and lastRefreshAttempt keeps a dead Stooq from making every request pay the
     * timeout. A first-time 2-year fetch is the slow case, but it happens once per new symbol.
     */
    public void ensureTickersAvailable(List<String> requestedTickers) {
        LocalDate end = LocalDate.now();
        LocalDate staleBefore = end.minusDays(staleAfterDays);

        List<String> clean = requestedTickers.stream()
                .map(String::trim)
                .filter(t -> !t.isEmpty())
                .map(String::toUpperCase)
                .distinct()
                .toList();

        List<String> toFetch = new ArrayList<>();
        Map<String, LocalDate> knownMaxDate = new LinkedHashMap<>();
        for (String ticker : clean) {
            LocalDate maxDate = priceDailyRepository.findMaxTradeDate(ticker);
            if (maxDate != null && !maxDate.isBefore(staleBefore)) {
                continue;
            }
            if (!cooldownElapsed(ticker)) {
                log.debug("Skipping refresh of {} - last attempt was within the {}min cooldown",
                        ticker, retryCooldownMinutes);
                continue;
            }
            toFetch.add(ticker);
            if (maxDate != null) {
                knownMaxDate.put(ticker, maxDate);
            }
        }

        if (toFetch.isEmpty()) {
            return;
        }

        log.info("On-demand price fetch for {} ticker(s): {} new, {} stale",
                toFetch.size(), toFetch.size() - knownMaxDate.size(), knownMaxDate.size());

        boolean anyRows = false;
        for (int i = 0; i < toFetch.size(); i++) {
            String ticker = toFetch.get(i);
            LocalDate maxDate = knownMaxDate.get(ticker);
            // New ticker -> full history. Stale ticker -> overlap backwards from its last known
            // date so a long gap (instance asleep for a week) is closed in one fetch.
            LocalDate start = maxDate == null
                    ? end.minusYears(2)
                    : minDate(maxDate.minusDays(refreshWindowDays), end.minusDays(refreshWindowDays));

            lastRefreshAttempt.put(ticker, Instant.now());
            Map<String, Object> result = backfillTicker(ticker, start, end);
            anyRows |= toInt(result.get("rowsUpserted")) > 0;

            if (i < toFetch.size() - 1) {
                sleepQuietly(tickerDelayMs);
            }
        }

        if (anyRows) {
            evictPriceCaches();
        }
    }

    private boolean cooldownElapsed(String ticker) {
        Instant last = lastRefreshAttempt.get(ticker);
        return last == null || last.isBefore(Instant.now().minus(Duration.ofMinutes(retryCooldownMinutes)));
    }

    private static LocalDate minDate(LocalDate a, LocalDate b) {
        return a.isBefore(b) ? a : b;
    }

    private static int toInt(Object raw) {
        return raw instanceof Number n ? n.intValue() : 0;
    }

    /**
     * Both services cache price-derived state once per JVM lifetime with no TTL, so new rows are
     * invisible until this runs (or the process restarts). Called after any write that actually
     * landed rows - skipped when nothing changed, since rebuilding is a query per ticker.
     */
    void evictPriceCaches() {
        forwardReturnService.evictCaches();
        eventStudyService.evictCaches();
        log.info("Evicted price caches after backfill - next request reloads from price_daily");
    }

    public Map<String, Object> backfill(LocalDate start, LocalDate end) {
        LocalDate effectiveEnd = end != null ? end : LocalDate.now();
        LocalDate effectiveStart = start != null ? start : effectiveEnd.minusYears(2);

        List<Map<String, Object>> perTicker = new ArrayList<>();
        List<String> cleanTickers = tickers.stream().map(String::trim).filter(t -> !t.isEmpty()).toList();

        for (int i = 0; i < cleanTickers.size(); i++) {
            String ticker = cleanTickers.get(i).toUpperCase();
            perTicker.add(backfillTicker(ticker, effectiveStart, effectiveEnd));

            if (i < cleanTickers.size() - 1) {
                sleepQuietly(tickerDelayMs);
            }
        }

        if (perTicker.stream().anyMatch(r -> toInt(r.get("rowsUpserted")) > 0)) {
            evictPriceCaches();
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("start", effectiveStart);
        summary.put("end", effectiveEnd);
        summary.put("tickers", perTicker);
        log.info("Stooq backfill summary: {}", perTicker);
        return summary;
    }

    private Map<String, Object> backfillTicker(String ticker, LocalDate start, LocalDate end) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ticker", ticker);

        String csv = null;
        Exception lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS && csv == null; attempt++) {
            try {
                String body = stooqPriceClient.fetchDailyCsv(ticker, start, end);
                validateCsv(ticker, body);
                csv = body;
            } catch (Exception e) {
                lastError = e;
                log.warn("Stooq fetch failed for {} (attempt {}/{}): {}", ticker, attempt, MAX_ATTEMPTS, e.getMessage());
                if (attempt < MAX_ATTEMPTS) {
                    sleepQuietly(RETRY_BACKOFF_MS * attempt);
                }
            }
        }

        if (csv == null) {
            log.error("Skipping {} after {} failed attempts: {}", ticker, MAX_ATTEMPTS,
                    lastError != null ? lastError.getMessage() : "unknown error");
            result.put("status", "failed");
            result.put("error", lastError != null ? lastError.getMessage() : "unknown error");
            result.put("rowsUpserted", 0);
            return result;
        }

        return upsertCsv(ticker, csv, result);
    }

    // Stooq returns "No data" or an HTML error page (bad symbol / rate limit) instead of CSV -
    // catching that here means a malformed response is skipped loudly rather than partially
    // parsed into garbage rows.
    private void validateCsv(String ticker, String body) {
        if (body == null || body.isBlank()) {
            throw new IllegalStateException("empty response from Stooq for " + ticker);
        }
        String firstLine = body.lines().findFirst().orElse("");
        List<String> headerCols = List.of(firstLine.strip().split(","));
        if (!headerCols.equals(EXPECTED_HEADER)) {
            throw new IllegalStateException("unexpected Stooq response for " + ticker
                    + " (not a CSV header, likely bad symbol or rate limit): " + firstLine.strip());
        }
    }

    private Map<String, Object> upsertCsv(String ticker, String csv, Map<String, Object> result) {
        int rows = 0;
        int failedRows = 0;
        LocalDate minDate = null;
        LocalDate maxDate = null;

        try (CSVParser parser = CSVParser.parse(new StringReader(csv),
                CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build())) {
            for (CSVRecord record : parser) {
                try {
                    LocalDate tradeDate = LocalDate.parse(record.get("Date"));
                    BigDecimal open = parseDecimal(record.get("Open"));
                    BigDecimal high = parseDecimal(record.get("High"));
                    BigDecimal low = parseDecimal(record.get("Low"));
                    BigDecimal close = parseDecimal(record.get("Close"));
                    if (close == null) {
                        failedRows++;
                        continue;
                    }
                    Long volume = parseLong(record.get("Volume"));

                    priceDailyRepository.upsert(ticker, tradeDate, open, high, low, close, volume);
                    rows++;
                    minDate = (minDate == null || tradeDate.isBefore(minDate)) ? tradeDate : minDate;
                    maxDate = (maxDate == null || tradeDate.isAfter(maxDate)) ? tradeDate : maxDate;
                } catch (Exception e) {
                    failedRows++;
                    log.warn("Skipping malformed Stooq row for {}: {} ({})", ticker, record, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("Failed to parse Stooq CSV for {}: {}", ticker, e.getMessage(), e);
            result.put("status", "failed");
            result.put("error", "CSV parse error: " + e.getMessage());
            result.put("rowsUpserted", rows);
            return result;
        }

        log.info("Stooq backfill for {}: {} rows upserted ({} failed), range {} to {}",
                ticker, rows, failedRows, minDate, maxDate);
        result.put("status", rows > 0 ? "success" : "no-data");
        result.put("rowsUpserted", rows);
        result.put("rowsFailed", failedRows);
        result.put("minDate", minDate);
        result.put("maxDate", maxDate);
        return result;
    }

    private BigDecimal parseDecimal(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Long parseLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}