package com.taskpilot.users.auth.adapter.out;

import com.taskpilot.contracts.realtime.RealtimeAccessDecision;
import com.taskpilot.contracts.realtime.RealtimeAccessDenyReason;
import com.taskpilot.contracts.user.dto.AccountAuthStateDto;
import com.taskpilot.contracts.user.dto.RealtimeAccessContext;
import com.taskpilot.contracts.user.dto.SessionAuthStateDto;
import com.taskpilot.contracts.user.port.out.AccountAuthStatePort;
import com.taskpilot.contracts.user.port.out.RealtimeSessionAuthorityPort;
import com.taskpilot.contracts.user.port.out.RealtimeTokenBlocklistPort;
import com.taskpilot.contracts.user.port.out.SessionAuthStatePort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Authoritative users-owned realtime session and account evaluator.
 * Supports non-locking reads and canonical user -> session pessimistic-locked checks.
 */
@Component
public class RealtimeSessionAuthorityAdapter implements RealtimeSessionAuthorityPort {

    private static final String ACTIVE_LIFECYCLE = "ACTIVE";

    private final AccountAuthStatePort accountAuthStatePort;
    private final SessionAuthStatePort sessionAuthStatePort;
    private final RealtimeTokenBlocklistPort tokenBlocklistPort;
    private final Clock clock;

    @Autowired
    public RealtimeSessionAuthorityAdapter(
            AccountAuthStatePort accountAuthStatePort,
            SessionAuthStatePort sessionAuthStatePort,
            ObjectProvider<RealtimeTokenBlocklistPort> tokenBlocklistPortProvider
    ) {
        this(
                accountAuthStatePort,
                sessionAuthStatePort,
                tokenBlocklistPortProvider != null ? tokenBlocklistPortProvider.getIfAvailable() : null,
                Clock.systemUTC()
        );
    }

    public RealtimeSessionAuthorityAdapter(
            AccountAuthStatePort accountAuthStatePort,
            SessionAuthStatePort sessionAuthStatePort,
            RealtimeTokenBlocklistPort tokenBlocklistPort,
            Clock clock
    ) {
        this.accountAuthStatePort = Objects.requireNonNull(accountAuthStatePort, "accountAuthStatePort must not be null");
        this.sessionAuthStatePort = Objects.requireNonNull(sessionAuthStatePort, "sessionAuthStatePort must not be null");
        this.tokenBlocklistPort = tokenBlocklistPort;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isSessionCurrent(RealtimeAccessContext context) {
        return evaluateSession(context).allowed();
    }

    @Override
    @Transactional(readOnly = true)
    public RealtimeAccessDecision evaluateSession(RealtimeAccessContext context) {
        return evaluateInternal(context, false);
    }

    @Override
    @Transactional
    public Map<RealtimeAccessContext, RealtimeAccessDecision> evaluateSessionsForShare(
            Collection<RealtimeAccessContext> contexts) {
        List<RealtimeAccessContext> complete = contexts.stream().filter(RealtimeSessionAuthorityAdapter::isComplete).toList();
        Set<String> revokedTokens = tokenBlocklistPort == null ? Set.of()
                : tokenBlocklistPort.findRevokedTokens(complete.stream().map(RealtimeAccessContext::tokenId).toList());
        Map<Long, AccountAuthStateDto> accounts = accountAuthStatePort.findAccountsForShare(
                complete.stream().map(RealtimeAccessContext::userId).distinct().sorted().toList());
        Map<UUID, SessionAuthStateDto> sessions = sessionAuthStatePort.findSessionsForShare(
                complete.stream().map(RealtimeAccessContext::sessionId).distinct().toList());
        return contexts.stream().distinct().collect(Collectors.toMap(Function.identity(),
                context -> decide(context, revokedTokens::contains, accounts::get, sessions::get)));
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public RealtimeAccessDecision evaluateSessionInNewTx(RealtimeAccessContext context) {
        return evaluateInternal(context, true);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean isAccountActiveInNewTx(long userId) {
        if (userId <= 0) {
            return false;
        }
        return accountAuthStatePort.findByIdForUpdate(userId)
                .map(account -> ACTIVE_LIFECYCLE.equals(account.lifecycle()) && account.emailVerified())
                .orElse(false);
    }

    private static boolean isComplete(RealtimeAccessContext context) {
        return context != null
                && context.userId() > 0
                && context.sessionId() != null
                && context.tokenId() != null
                && !context.tokenId().isBlank()
                && context.expiresAt() != null;
    }

    private RealtimeAccessDecision evaluateInternal(RealtimeAccessContext context, boolean lockRows) {
        return decide(context,
                tokenId -> tokenBlocklistPort != null && tokenBlocklistPort.isTokenRevoked(tokenId),
                userId -> (lockRows ? accountAuthStatePort.findByIdForUpdate(userId) : accountAuthStatePort.findById(userId))
                        .orElse(null),
                sessionId -> (lockRows ? sessionAuthStatePort.findByIdForUpdate(sessionId) : sessionAuthStatePort.findById(sessionId))
                        .orElse(null));
    }

    private RealtimeAccessDecision decide(
            RealtimeAccessContext context,
            Predicate<String> isTokenRevoked,
            Function<Long, AccountAuthStateDto> accountById,
            Function<UUID, SessionAuthStateDto> sessionById
    ) {
        if (!isComplete(context)) {
            return RealtimeAccessDecision.deny(
                    RealtimeAccessDenyReason.UNAUTHENTICATED,
                    "Missing realtime session context"
            );
        }

        Instant now = clock.instant();
        if (!context.expiresAt().isAfter(now)) {
            return RealtimeAccessDecision.deny(
                    RealtimeAccessDenyReason.AUTH_EXPIRED,
                    "Access token expired"
            );
        }

        if (isTokenRevoked.test(context.tokenId())) {
            return RealtimeAccessDecision.deny(
                    RealtimeAccessDenyReason.SESSION_REVOKED,
                    "Access token revoked"
            );
        }

        AccountAuthStateDto account = accountById.apply(context.userId());
        if (account == null) {
            return RealtimeAccessDecision.deny(
                    RealtimeAccessDenyReason.ACCOUNT_INACTIVE,
                    "Account unavailable"
            );
        }
        if (!ACTIVE_LIFECYCLE.equals(account.lifecycle())
                || !account.emailVerified()
                || account.role() == null
                || account.role().isBlank()) {
            return RealtimeAccessDecision.deny(
                    RealtimeAccessDenyReason.ACCOUNT_INACTIVE,
                    "Account inactive"
            );
        }
        if (account.tokenVersion() != context.authVersion()) {
            return RealtimeAccessDecision.deny(
                    RealtimeAccessDenyReason.SESSION_REVOKED,
                    "Security version invalidated"
            );
        }

        SessionAuthStateDto session = sessionById.apply(context.sessionId());
        if (session == null
                || session.revoked()
                || session.userId() != context.userId()
                || session.tokenVersion() != context.authVersion()) {
            return RealtimeAccessDecision.deny(
                    RealtimeAccessDenyReason.SESSION_REVOKED,
                    "Session revoked"
            );
        }
        // Lock acquisition can outlive the token/session deadline.
        now = clock.instant();
        if (!context.expiresAt().isAfter(now) || session.expiresAt() == null || !session.expiresAt().isAfter(now)) {
            return RealtimeAccessDecision.deny(
                    RealtimeAccessDenyReason.AUTH_EXPIRED,
                    "Session expired"
            );
        }

        return RealtimeAccessDecision.allow();
    }
}
