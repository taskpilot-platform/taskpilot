package com.taskpilot.users.auth.adapter.out;

import com.taskpilot.contracts.user.dto.*;
import com.taskpilot.contracts.user.port.out.*;
import com.taskpilot.contracts.realtime.RealtimeAccessDenyReason;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class P4ReviewAuthorityTest {
    static class MutableClock extends Clock {
        Instant now=Instant.parse("2026-11-17T00:00:00Z");
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return now;}
    }
    @Test void verificationRevokedAccountCannotReceiveRealtimeOrAccountNotifications() {
        var accounts=mock(AccountAuthStatePort.class);var sessions=mock(SessionAuthStatePort.class);
        var clock=new MutableClock();var sid=UUID.randomUUID();
        when(accounts.findById(1L)).thenReturn(Optional.of(new AccountAuthStateDto(1L,"a@example.com","USER","ACTIVE",false,0L)));
        when(accounts.findByIdForUpdate(1L)).thenReturn(Optional.of(new AccountAuthStateDto(1L,"a@example.com","USER","ACTIVE",false,0L)));
        when(sessions.findById(sid)).thenReturn(Optional.of(new SessionAuthStateDto(sid,1L,0L,clock.now.plusSeconds(3600),false)));
        var guard=new RealtimeSessionAuthorityAdapter(accounts,sessions,null,clock);
        assertFalse(guard.evaluateSession(new RealtimeAccessContext(1L,sid,"jti",0L,clock.now.plusSeconds(60))).allowed());
        assertFalse(guard.isAccountActiveInNewTx(1L));
    }
    @Test void expiryWhileWaitingForAuthorityLocksIsRecheckedAfterTheWait() {
        var accounts=mock(AccountAuthStatePort.class);var sessions=mock(SessionAuthStatePort.class);
        var clock=new MutableClock();var sid=UUID.randomUUID();var expiry=clock.now.plusSeconds(60);
        when(accounts.findAccountsForShare(List.of(1L))).thenAnswer(call->{clock.now=clock.now.plusSeconds(120);return Map.of(1L,new AccountAuthStateDto(1L,"a@example.com","USER","ACTIVE",true,0L));});
        when(sessions.findSessionsForShare(List.of(sid))).thenReturn(Map.of(sid,new SessionAuthStateDto(sid,1L,0L,clock.now.plusSeconds(3600),false)));
        var guard=new RealtimeSessionAuthorityAdapter(accounts,sessions,null,clock);
        var context=new RealtimeAccessContext(1L,sid,"jti",0L,expiry);
        var decision=guard.evaluateSessionsForShare(List.of(context)).get(context);
        assertFalse(decision.allowed());assertEquals(RealtimeAccessDenyReason.AUTH_EXPIRED,decision.denyReason());
    }
    @Test void manySessionsGetTheSameDecisionsAsEachOneAlone() {
        var accounts=mock(AccountAuthStatePort.class);var sessions=mock(SessionAuthStatePort.class);
        var blocklist=mock(RealtimeTokenBlocklistPort.class);var clock=new MutableClock();
        var accountById=new HashMap<Long,AccountAuthStateDto>();var sessionById=new HashMap<UUID,SessionAuthStateDto>();
        var expected=new LinkedHashMap<RealtimeAccessContext,RealtimeAccessDenyReason>();
        record Case(String state,boolean verified,long accountVersion,boolean revoked,long sessionOwner,String token,long lifetime,RealtimeAccessDenyReason reason){}
        long id=0;
        for (var c : List.of(
                new Case("ACTIVE",true,0,false,0,"ok",60,null),
                new Case("ACTIVE",true,0,false,0,"ok",60,null),
                new Case("SUSPENDED",true,0,false,0,"ok",60,RealtimeAccessDenyReason.ACCOUNT_INACTIVE),
                new Case("ACTIVE",false,0,false,0,"ok",60,RealtimeAccessDenyReason.ACCOUNT_INACTIVE),
                new Case(null,true,0,false,0,"ok",60,RealtimeAccessDenyReason.ACCOUNT_INACTIVE),
                new Case("ACTIVE",true,1,false,0,"ok",60,RealtimeAccessDenyReason.SESSION_REVOKED),
                new Case("ACTIVE",true,0,true,0,"ok",60,RealtimeAccessDenyReason.SESSION_REVOKED),
                new Case("ACTIVE",true,0,false,99,"ok",60,RealtimeAccessDenyReason.SESSION_REVOKED),
                new Case("ACTIVE",true,0,false,0,"blocked",60,RealtimeAccessDenyReason.SESSION_REVOKED),
                new Case("ACTIVE",true,0,false,0,"ok",-1,RealtimeAccessDenyReason.AUTH_EXPIRED),
                new Case("ACTIVE",true,0,false,0," ",60,RealtimeAccessDenyReason.UNAUTHENTICATED))) {
            long userId=++id;var sid=UUID.randomUUID();
            if (c.state()!=null) accountById.put(userId,new AccountAuthStateDto(userId,"a@example.com","USER",c.state(),c.verified(),c.accountVersion()));
            sessionById.put(sid,new SessionAuthStateDto(sid,c.sessionOwner()!=0?c.sessionOwner():userId,0L,clock.now.plusSeconds(3600),c.revoked()));
            expected.put(new RealtimeAccessContext(userId,sid,c.token(),0L,clock.now.plusSeconds(c.lifetime())),c.reason());
        }
        when(accounts.findAccountsForShare(any())).thenReturn(accountById);
        when(sessions.findSessionsForShare(any())).thenReturn(sessionById);
        when(accounts.findById(anyLong())).thenAnswer(call->Optional.ofNullable(accountById.get(call.<Long>getArgument(0))));
        when(sessions.findById(any())).thenAnswer(call->Optional.ofNullable(sessionById.get(call.<UUID>getArgument(0))));
        when(blocklist.isTokenRevoked("blocked")).thenReturn(true);
        when(blocklist.findRevokedTokens(any())).thenReturn(Set.of("blocked"));
        var guard=new RealtimeSessionAuthorityAdapter(accounts,sessions,blocklist,clock);

        var decisions=guard.evaluateSessionsForShare(expected.keySet());

        assertEquals(expected.keySet(),decisions.keySet());
        expected.forEach((context,reason)->{
            assertEquals(reason,decisions.get(context).denyReason());
            assertEquals(guard.evaluateSession(context),decisions.get(context));
        });
        verify(accounts,times(1)).findAccountsForShare(any());
        verify(sessions,times(1)).findSessionsForShare(any());
        verify(blocklist,times(1)).findRevokedTokens(any());
    }
}
