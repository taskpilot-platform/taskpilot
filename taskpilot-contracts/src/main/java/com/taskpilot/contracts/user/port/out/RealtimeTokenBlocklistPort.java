package com.taskpilot.contracts.user.port.out;

import java.util.Collection;
import java.util.Set;

/**
 * Port checking whether an access token's {@code jti} has been explicitly blocklisted.
 */
public interface RealtimeTokenBlocklistPort {

    boolean isTokenRevoked(String tokenId);

    /** Returns those of the given token ids that are blocklisted. */
    Set<String> findRevokedTokens(Collection<String> tokenIds);
}
