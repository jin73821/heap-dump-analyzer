package com.heapdump.analyzer.repository;

import com.heapdump.analyzer.model.entity.AiChatMessage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface AiChatMessageRepository extends JpaRepository<AiChatMessage, Long> {

    List<AiChatMessage> findBySessionIdOrderByCreatedAtAsc(Long sessionId);

    @Transactional
    void deleteBySessionId(Long sessionId);

    long countBySessionId(Long sessionId);

    /** 파일에 연결된 <b>모든 사용자</b>의 채팅 메시지 — ADMIN 의 기록 삭제에서만 쓴다(보안 조치 S2-004). */
    @Modifying
    @Transactional
    @Query("DELETE FROM AiChatMessage m WHERE m.sessionId IN " +
           "(SELECT s.id FROM AiChatSession s WHERE s.filename = :filename)")
    void deleteByFilename(@Param("filename") String filename);

    /** 파일에 연결된 채팅 중 그 사용자 세션의 메시지만 — USER 의 기록 삭제(S2-004). */
    @Modifying
    @Transactional
    @Query("DELETE FROM AiChatMessage m WHERE m.sessionId IN " +
           "(SELECT s.id FROM AiChatSession s WHERE s.filename = :filename AND s.username = :username)")
    int deleteByFilenameAndUsername(@Param("filename") String filename, @Param("username") String username);

    /** 사용자의 모든 채팅 메시지 — 사용자 삭제 시(S2-011). */
    @Modifying
    @Transactional
    @Query("DELETE FROM AiChatMessage m WHERE m.sessionId IN " +
           "(SELECT s.id FROM AiChatSession s WHERE s.username = :username)")
    int deleteAllByUsername(@Param("username") String username);
}
