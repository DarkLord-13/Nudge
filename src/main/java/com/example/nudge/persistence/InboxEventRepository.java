package com.example.nudge.persistence;

import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import com.example.nudge.persistence.InboxEvent;

public interface InboxEventRepository extends JpaRepository<InboxEvent, Long> {
    @Query("select e.id from InboxEvent e where e.processedAt is null order by e.receivedAt")
    List<Long> findUnprocessedIds(Pageable page);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("select e from InboxEvent e where e.id = :id and e.processedAt is null")
    Optional<InboxEvent> lockUnprocessed(long id);

    /** Provider retries are expected; conflict handling must not roll back the receiving transaction. */
    @Modifying
    @Query(value = """
            insert into inbox_events (source, event_id, payload)
            values (:source, :eventId, cast(:payload as jsonb)) on conflict (source, event_id) do nothing
            """, nativeQuery = true)
    void addIfAbsent(String source, String eventId, String payload);
}
