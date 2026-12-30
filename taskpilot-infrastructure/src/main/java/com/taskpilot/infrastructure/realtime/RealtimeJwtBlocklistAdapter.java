package com.taskpilot.infrastructure.realtime;

import com.taskpilot.contracts.user.port.out.RealtimeTokenBlocklistPort;
import com.taskpilot.infrastructure.config.security.JwtTokenBlocklistService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Set;

/**
 * Infrastructure adapter exposing JWT {@code jti} blocklist state to {@link RealtimeTokenBlocklistPort}.
 */
@Component
@RequiredArgsConstructor
public class RealtimeJwtBlocklistAdapter implements RealtimeTokenBlocklistPort {

    private final JwtTokenBlocklistService jwtTokenBlocklistService;

    @Override
    public boolean isTokenRevoked(String tokenId) {
        return jwtTokenBlocklistService != null && jwtTokenBlocklistService.isJtiRevoked(tokenId);
    }

    @Override
    public Set<String> findRevokedTokens(Collection<String> tokenIds) {
        return jwtTokenBlocklistService != null ? jwtTokenBlocklistService.findRevoked(tokenIds) : Set.of();
    }
}
