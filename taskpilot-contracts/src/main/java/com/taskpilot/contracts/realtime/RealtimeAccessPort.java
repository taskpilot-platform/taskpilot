package com.taskpilot.contracts.realtime;

import com.taskpilot.contracts.user.dto.RealtimeAccessContext;

import java.util.Collection;
import java.util.Map;

/**
 * Fail-closed port verifying current session/account and project membership authority
 * for STOMP and SSE subscriptions and outbound deliveries.
 */
public interface RealtimeAccessPort {

    boolean isSessionCurrent(RealtimeAccessContext context);

    boolean canReceiveProject(long projectId, RealtimeAccessContext context);

    RealtimeAccessDecision evaluateSession(RealtimeAccessContext context);

    RealtimeAccessDecision evaluateProjectAccess(long projectId, RealtimeAccessContext context);

    /**
     * Decides for all recipients of one broadcast in one transaction. The number of round trips does not depend on
     * the number of recipients. The result has a decision for every given context.
     */
    Map<RealtimeAccessContext, RealtimeAccessDecision> evaluateProjectAccess(
            long projectId, Collection<RealtimeAccessContext> contexts);
}
