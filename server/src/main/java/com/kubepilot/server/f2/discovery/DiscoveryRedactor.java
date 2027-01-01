package com.kubepilot.server.f2.discovery;

import java.util.Locale;
import java.util.regex.Pattern;

public final class DiscoveryRedactor {
    private static final Pattern D_PROP_SECRET = Pattern.compile(
            "(?i)(-D[^\\s=]*(?:password|passwd|token|secret|key|credential)[^\\s=]*)=(\\S+)");
    private static final Pattern KV_SECRET = Pattern.compile(
            "(?i)((?:password|passwd|token|secret|api[_-]?key|credential)\\s*[=:]\\s*)([^\\s\"']+)");

    private DiscoveryRedactor() {
    }

    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        String out = D_PROP_SECRET.matcher(text).replaceAll("$1=[REDACTED]");
        out = KV_SECRET.matcher(out).replaceAll("$1[REDACTED]");
        return out;
    }

    public static String snippet(String text, int maxChars) {
        String redacted = redact(text).replace('\n', ' ').replace('\r', ' ').trim();
        return redacted.length() <= maxChars ? redacted : redacted.substring(0, maxChars);
    }

    public static boolean isSensitiveName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("password") || lower.contains("passwd") || lower.contains("token")
                || lower.contains("secret") || lower.contains("credential") || lower.contains("apikey")
                || lower.contains("api_key") || lower.contains("privatekey") || lower.contains("private_key");
    }
}
