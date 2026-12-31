package com.taskpilot.projects.common.service;

import com.taskpilot.contracts.user.dto.UserMentionTargetDto;
import org.junit.jupiter.api.Test;

import java.text.Normalizer;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ChatMentionResolverTest {

    private final ChatMentionResolver resolver = new ChatMentionResolver();

    private final List<UserMentionTargetDto> members = List.of(
            new UserMentionTargetDto(1L, "Đặng Phú Thiện", "thien@example.com"),
            new UserMentionTargetDto(2L, "Minh", "minh@example.com"),
            new UserMentionTargetDto(3L, "Minh Anh", "minh.anh@example.com"),
            new UserMentionTargetDto(4L, "Trần Bình", "binh@example.com"),
            new UserMentionTargetDto(5L, "Trần Bình", "binh2@example.com")
    );

    @Test
    void matchesVietnameseDiacriticsNormalizedToNfcAndIgnoresCase() {
        String nfd = Normalizer.normalize("Chào @đặng phú thiện nhé!", Normalizer.Form.NFD);
        Set<Long> matched = resolver.resolveMentionedUserIds(nfd, members, 2L);
        assertThat(matched).containsExactly(1L);
    }

    @Test
    void longestMatchWinsSoMinhAnhDoesNotTriggerMinh() {
        Set<Long> matched = resolver.resolveMentionedUserIds("Nhờ @Minh Anh review PR", members, 1L);
        assertThat(matched).containsExactly(3L);
    }

    @Test
    void notifiesAllMembersWithIdenticalDisplayName() {
        Set<Long> matched = resolver.resolveMentionedUserIds("@Trần Bình ơi", members, 1L);
        assertThat(matched).containsExactlyInAnyOrder(4L, 5L);
    }

    @Test
    void matchesExplicitEmailMentionButIgnoresPlainEmailAddress() {
        assertThat(resolver.resolveMentionedUserIds("Send to minh@example.com please", members, 1L)).isEmpty();
        assertThat(resolver.resolveMentionedUserIds("CC @minh@example.com!", members, 1L)).containsExactly(2L);
    }

    @Test
    void neverSelfNotifiesSender() {
        assertThat(resolver.resolveMentionedUserIds("@Đặng Phú Thiện tự tag", members, 1L)).isEmpty();
    }
}
