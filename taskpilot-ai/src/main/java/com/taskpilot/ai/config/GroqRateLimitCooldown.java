package com.taskpilot.ai.config;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides how long a Groq key must rest after a 429.
 * Groq states the wait in the message ("Please try again in 5.25s", "... in 7m12.5s"): a per-minute limit
 * clears within seconds, a per-day limit can take hours. Without such a hint the key rests for 10 minutes.
 */
final class GroqRateLimitCooldown {

    static final Duration DEFAULT = Duration.ofMinutes(10);
    private static final Duration MARGIN = Duration.ofSeconds(1);
    private static final Duration MAX = Duration.ofHours(24);

    private static final String AMOUNT = "(\\d+(?:\\.\\d+)?)(ms|[dhms])";
    private static final Pattern HINT = Pattern.compile("try again in ((?:" + AMOUNT + ")+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PART = Pattern.compile(AMOUNT, Pattern.CASE_INSENSITIVE);

    private GroqRateLimitCooldown() {
    }

    static Duration from(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            Matcher hint = current.getMessage() == null ? null : HINT.matcher(current.getMessage());
            if (hint != null && hint.find()) {
                Duration wait = parse(hint.group(1)).plus(MARGIN);
                return wait.compareTo(MAX) > 0 ? MAX : wait;
            }
        }
        return DEFAULT;
    }

    private static Duration parse(String text) {
        BigDecimal millis = BigDecimal.ZERO;
        Matcher part = PART.matcher(text);
        while (part.find()) {
            long unit = switch (part.group(2).toLowerCase()) {
                case "ms" -> 1L;
                case "s" -> 1_000L;
                case "m" -> 60_000L;
                case "h" -> 3_600_000L;
                default -> 86_400_000L;
            };
            millis = millis.add(new BigDecimal(part.group(1)).multiply(BigDecimal.valueOf(unit)));
        }
        return Duration.ofMillis(millis.min(BigDecimal.valueOf(MAX.toMillis())).longValue());
    }
}
