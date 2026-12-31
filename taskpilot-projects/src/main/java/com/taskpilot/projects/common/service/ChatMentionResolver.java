package com.taskpilot.projects.common.service;

import com.taskpilot.contracts.user.dto.UserMentionTargetDto;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Resolves @Name and @email mentions against an explicit member list.
 * NFC-normalized and case-insensitive so Vietnamese names match reliably.
 */
@Component
public class ChatMentionResolver {

    private record MentionPattern(Long userId, String normalizedToken) {}

    public Set<Long> resolveMentionedUserIds(
            String content,
            List<UserMentionTargetDto> candidates,
            Long excludeSenderId) {
        if (content == null || !content.contains("@") || candidates == null || candidates.isEmpty()) {
            return Set.of();
        }

        String normalizedText = normalize(content);
        List<MentionPattern> patterns = new ArrayList<>();
        for (UserMentionTargetDto candidate : candidates) {
            if (candidate == null || candidate.id() == null || Objects.equals(candidate.id(), excludeSenderId)) {
                continue;
            }
            if (candidate.fullName() != null && !candidate.fullName().isBlank()) {
                patterns.add(new MentionPattern(candidate.id(), normalize(candidate.fullName().trim())));
            }
            if (candidate.email() != null && !candidate.email().isBlank()) {
                patterns.add(new MentionPattern(candidate.id(), normalize(candidate.email().trim())));
            }
        }
        if (patterns.isEmpty()) {
            return Set.of();
        }

        // Longest tokens first so "@Minh Anh" does not also match "Minh".
        patterns.sort(Comparator.comparingInt((MentionPattern p) -> p.normalizedToken().length()).reversed());

        Set<Long> matched = new LinkedHashSet<>();
        int idx = 0;
        while ((idx = normalizedText.indexOf('@', idx)) >= 0) {
            if (idx > 0 && isWordChar(normalizedText.charAt(idx - 1))) {
                // Embedded '@' like user@domain.com — ignore.
                idx += 1;
                continue;
            }
            int tokenStart = idx + 1;
            int matchedLength = -1;
            String matchedToken = null;
            for (MentionPattern pattern : patterns) {
                String token = pattern.normalizedToken();
                if (matchedToken != null && token.equals(matchedToken)) {
                    // Identical display name/email shared by multiple members: notify all.
                    matched.add(pattern.userId());
                    continue;
                }
                if (matchedToken != null) {
                    // Already locked onto the longest match at this '@' position.
                    break;
                }
                int tokenEnd = tokenStart + token.length();
                if (tokenEnd > normalizedText.length()) {
                    continue;
                }
                if (!normalizedText.startsWith(token, tokenStart)) {
                    continue;
                }
                if (tokenEnd < normalizedText.length() && isWordChar(normalizedText.charAt(tokenEnd))) {
                    continue;
                }
                matchedToken = token;
                matchedLength = token.length();
                matched.add(pattern.userId());
            }
            idx = matchedLength > 0 ? tokenStart + matchedLength : idx + 1;
        }
        return matched;
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static String normalize(String input) {
        return Normalizer.normalize(input, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }
}
