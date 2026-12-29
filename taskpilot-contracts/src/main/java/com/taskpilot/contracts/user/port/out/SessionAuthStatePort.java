package com.taskpilot.contracts.user.port.out;

import com.taskpilot.contracts.user.dto.SessionAuthStateDto;
import com.taskpilot.contracts.user.dto.SessionWithAccountDto;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Outbound port providing durable session authority state by session UUID ({@code sid}).
 */
public interface SessionAuthStatePort {

    Optional<SessionAuthStateDto> findById(UUID sessionId);

    /**
     * Loads the session and its owner in one database round trip. Every authenticated HTTP request
     * pays for this read, so it must stay a single query.
     */
    Optional<SessionWithAccountDto> findWithAccount(UUID sessionId);

    /** Loads several sessions in one query, with shared row locks inside the active transaction. */
    Map<UUID, SessionAuthStateDto> findSessionsForShare(Collection<UUID> sessionIds);

    default Optional<SessionAuthStateDto> findByIdForUpdate(UUID sessionId) {
        return findById(sessionId);
    }
}
