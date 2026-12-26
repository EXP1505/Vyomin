package com.vyomin.core_api.repository;

import com.vyomin.core_api.model.GdeltBackfillCompletedFile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface GdeltBackfillCompletedFileRepository extends JpaRepository<GdeltBackfillCompletedFile, String> {

    @Query(value = "SELECT file_url FROM gdelt_backfill_completed_file", nativeQuery = true)
    List<String> findAllFileUrls();

    @Query(value = "SELECT pg_database_size(current_database())", nativeQuery = true)
    long databaseSizeBytes();

    // Must accompany pruning of gdelt_event_history: a file still marked completed after its rows
    // are deleted could never be backfilled again. URLs share a prefix and embed a fixed-width
    // timestamp, so comparing the URLs compares the timestamps.
    @Modifying
    @Transactional
    @Query(value = "DELETE FROM gdelt_backfill_completed_file WHERE file_url < :cutoffUrl", nativeQuery = true)
    int deleteFilesBefore(@Param("cutoffUrl") String cutoffUrl);

    // ON CONFLICT DO NOTHING: multiple worker threads may (harmlessly) race to mark the same file
    // if a resume overlaps with an in-flight run - this makes that a no-op instead of an error.
    @Modifying
    @Transactional
    @Query(value = "INSERT INTO gdelt_backfill_completed_file (file_url, completed_at) VALUES (:fileUrl, now()) ON CONFLICT (file_url) DO NOTHING",
            nativeQuery = true)
    void markCompleted(@Param("fileUrl") String fileUrl);
}
