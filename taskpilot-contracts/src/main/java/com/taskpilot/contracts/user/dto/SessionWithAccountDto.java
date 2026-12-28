package com.taskpilot.contracts.user.dto;

/**
 * A session and the account that owns it, read together from one consistent snapshot.
 */
public record SessionWithAccountDto(SessionAuthStateDto session, AccountAuthStateDto account) {
}
