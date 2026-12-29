package com.taskpilot.projects.chat.service;

import com.taskpilot.contracts.realtime.RealtimeAccessDecision;
import com.taskpilot.contracts.realtime.RealtimeAccessPort;
import com.taskpilot.contracts.user.dto.RealtimeAccessContext;
import com.taskpilot.projects.chat.dto.ChatMessageResponse;
import com.taskpilot.projects.realtime.RealtimeSubscriptionRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Sends a chat message to everybody who listens to the project chat.
 *
 * <p>The current rights of all listeners are checked together, in one transaction, and the decisions travel with the
 * message to the outbound interceptor. One transaction per listener would make a message slower with every member and
 * would keep a second database connection busy during the whole fan-out.
 */
@Component
@RequiredArgsConstructor
public class ProjectChatBroadcaster {

    /** Not a native STOMP header: clients can neither send nor see it. */
    private static final String DECISIONS_HEADER = "taskpilotAccessDecisions";

    private final SimpMessagingTemplate messagingTemplate;
    private final RealtimeSubscriptionRegistry subscriptionRegistry;
    private final RealtimeAccessPort realtimeAccessPort;

    public void broadcast(long projectId, ChatMessageResponse message) {
        SimpMessageHeaderAccessor headers = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        headers.setHeader(DECISIONS_HEADER,
                realtimeAccessPort.evaluateProjectAccess(projectId, subscriptionRegistry.contextsSubscribedTo(projectId)));
        headers.setLeaveMutable(true);
        messagingTemplate.convertAndSend("/topic/projects/" + projectId + "/chat", message, headers.getMessageHeaders());
    }

    /** Returns the decision made for this message, or null if the listener was not part of that check. */
    public static RealtimeAccessDecision decisionFor(Message<?> message, RealtimeAccessContext listener) {
        return message.getHeaders().get(DECISIONS_HEADER) instanceof Map<?, ?> decisions
                ? (RealtimeAccessDecision) decisions.get(listener)
                : null;
    }
}
