package com.taskpilot.contracts.user.port.out;

import com.taskpilot.contracts.realtime.RealtimeAccessDecision;
import com.taskpilot.contracts.user.dto.RealtimeAccessContext;

import java.util.Collection;
import java.util.Map;

/**
 * Users-owned authority port validating current account lifecycle, token version,
 * durable session revocation, token blocklist, and expiry.
 */
public interface RealtimeSessionAuthorityPort {

    boolean isSessionCurrent(RealtimeAccessContext context);

    RealtimeAccessDecision evaluateSession(RealtimeAccessContext context);

    /**
     * Decides for several sessions at once with shared row locks (users, then sessions) in the active transaction, so
     * that a revocation in progress is waited for. The result has a decision for every given context.
     */
    Map<RealtimeAccessContext, RealtimeAccessDecision> evaluateSessionsForShare(Collection<RealtimeAccessContext> contexts);

    default RealtimeAccessDecision evaluateSessionInNewTx(RealtimeAccessContext context) {
        return evaluateSession(context);
    }

    default boolean isAccountActiveInNewTx(long userId) {
        return true;
    }
}
