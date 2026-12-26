package com.vyomin.core_api.service;

import com.vyomin.core_api.repository.GdeltBackfillCompletedFileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * Keeps gdelt_event_history a rolling window of the most recent days: fetches any missing files,
 * and drops events that have aged out so the table fits a small Postgres plan. Previously only
 * the manual gdelt-backfill profile wrote to that table (live ingestion writes to Neo4j only), so
 * Event Study and the country dossier froze at the last manual run.
 *
 * Starts 15 minutes after the last run ends rather than on a nightly cron, so an instance that
 * was asleep or restarting catches up soon after it is back. One file at a time and capped per
 * run, to stay light on a small instance and its 5-connection pool.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ScheduledEventHistoryRefreshService {

    private final GdeltHistoricalBackfillService backfillService;
    private final GdeltBackfillCompletedFileRepository completedFileRepository;

    @Value("${vyomin.analysis.refresh.enabled:true}")
    private boolean enabled;

    @Value("${vyomin.analysis.refresh.window-days:30}")
    private int windowDays;

    @Value("${vyomin.analysis.refresh.max-files-per-run:100}")
    private int maxFilesPerRun;

    @Value("${vyomin.analysis.refresh.max-database-mb:400}")
    private long maxDatabaseMb;

    // 5-minute initial delay keeps this clear of the startup memory spike and the other jobs'
    // first runs.
    @Scheduled(fixedDelay = 900_000, initialDelay = 300_000)
    public void refreshEventHistory() {
        if (!enabled) {
            return;
        }
        try {
            // Before the size check, so freeing space is never blocked by being over the limit.
            long pruned = backfillService.pruneBefore(LocalDate.now(ZoneOffset.UTC).minusDays(windowDays));
            if (pruned > 0) {
                log.info("Pruned {} events older than {} days", pruned, windowDays);
            }

            long databaseMb = completedFileRepository.databaseSizeBytes() / (1024 * 1024);
            if (databaseMb >= maxDatabaseMb) {
                log.warn("Event history refresh skipped: database is {}MB, limit is {}MB", databaseMb, maxDatabaseMb);
                return;
            }
            log.info("Event history refresh finished: {}", backfillService.refreshRecent(windowDays, maxFilesPerRun));
        } catch (Exception e) {
            log.error("Event history refresh failed: {}", e.getMessage(), e);
        }
    }
}
