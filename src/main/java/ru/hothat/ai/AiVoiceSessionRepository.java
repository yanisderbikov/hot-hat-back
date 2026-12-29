package ru.hothat.ai;

import org.springframework.data.jpa.repository.JpaRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AiVoiceSessionRepository extends JpaRepository<AiVoiceSession,String> {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    Optional<AiVoiceSession> findOneBySessionId(String sessionId);

    Optional<AiVoiceSession> findByRoomIdAndGameNumberAndTurnKey(
        String roomId,Integer gameNumber,String turnKey);
    List<AiVoiceSession> findByRoomIdAndGameNumberOrderByCreatedAtDesc(
        String roomId,Integer gameNumber);
    List<AiVoiceSession> findByCreatedAtGreaterThanEqualOrderByCreatedAtDesc(Instant since);
    List<AiVoiceSession> findByStatusIn(List<String> statuses);
    List<AiVoiceSession> findTop500ByOrderByCreatedAtDesc();
}
