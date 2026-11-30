package com.example.nudge.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import com.example.nudge.persistence.IdempotencyKey;

public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKey, IdempotencyKey.Key> {
    @Override
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<IdempotencyKey> findById(IdempotencyKey.Key id);
}
