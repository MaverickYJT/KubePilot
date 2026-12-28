package com.kubepilot.server.validation;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public final class QuantityParser {
    private static final Pattern CPU_PATTERN = Pattern.compile(
            "^\\+?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?(?:n|u|m|k|K|M|G|T|P|E)?$");
    private static final Pattern MEMORY_PATTERN = Pattern.compile(
            "^\\+?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?(?:n|u|m|k|K|M|G|T|P|E|Ki|Mi|Gi|Ti|Pi|Ei)?$");

    private static final List<String> SUFFIXES = List.of(
            "Ki", "Mi", "Gi", "Ti", "Pi", "Ei",
            "n", "u", "m", "k", "K", "M", "G", "T", "P", "E");

    private static final Map<String, BigDecimal> FACTORS = Map.ofEntries(
            Map.entry("n", new BigDecimal("1e-9")),
            Map.entry("u", new BigDecimal("1e-6")),
            Map.entry("m", new BigDecimal("1e-3")),
            Map.entry("k", new BigDecimal("1e3")),
            Map.entry("K", new BigDecimal("1e3")),
            Map.entry("M", new BigDecimal("1e6")),
            Map.entry("G", new BigDecimal("1e9")),
            Map.entry("T", new BigDecimal("1e12")),
            Map.entry("P", new BigDecimal("1e15")),
            Map.entry("E", new BigDecimal("1e18")),
            Map.entry("Ki", new BigDecimal(1024).pow(1)),
            Map.entry("Mi", new BigDecimal(1024).pow(2)),
            Map.entry("Gi", new BigDecimal(1024).pow(3)),
            Map.entry("Ti", new BigDecimal(1024).pow(4)),
            Map.entry("Pi", new BigDecimal(1024).pow(5)),
            Map.entry("Ei", new BigDecimal(1024).pow(6)));

    private QuantityParser() {
    }

    public static BigDecimal parse(String value, String resource) {
        if (value == null || (!"cpu".equals(resource) && !"memory".equals(resource))) {
            throw new IllegalArgumentException("Invalid resource quantity");
        }
        Pattern pattern = "cpu".equals(resource) ? CPU_PATTERN : MEMORY_PATTERN;
        if (!pattern.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + resource + " quantity");
        }
        String suffix = "";
        for (String candidate : SUFFIXES) {
            if (value.endsWith(candidate)) {
                suffix = candidate;
                break;
            }
        }
        String number = suffix.isEmpty() ? value : value.substring(0, value.length() - suffix.length());
        while (number.startsWith("+")) {
            number = number.substring(1);
        }
        BigDecimal parsed;
        try {
            parsed = new BigDecimal(number);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid " + resource + " quantity", ex);
        }
        if (parsed.signum() < 0) {
            throw new IllegalArgumentException(resource + " quantity cannot be negative");
        }
        return parsed.multiply(FACTORS.getOrDefault(suffix, BigDecimal.ONE));
    }

    public static Double toDouble(Map<String, String> values, String resource) {
        if (values == null || !values.containsKey(resource)) {
            return null;
        }
        try {
            return parse(values.get(resource), resource).doubleValue();
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
