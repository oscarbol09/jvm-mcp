package dev.jvmmcp.server.tool;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Type-safe argument extraction utilities for MCP tool invocations. */
public final class ToolArgs {

    private ToolArgs() {}

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    public static String getStringArg(Map<String, Object> args, String key, boolean required) {
        if (args == null || !args.containsKey(key)) {
            if (required) {
                throw new IllegalArgumentException("Missing required argument: " + key);
            }
            return null;
        }
        Object val = args.get(key);

        if (val == null) {
            if (required) {
                throw new IllegalArgumentException("Missing required argument: " + key);
            }
            return null;
        }

        if (!(val instanceof String s)) {
            throw new IllegalArgumentException("Argument '" + key + "' must be a string");
        }

        if (required && s.isBlank()) {
            throw new IllegalArgumentException("Argument '" + key + "' cannot be blank");
        }

        return s;
    }

    public static long getLongArg(Map<String, Object> args, String key, boolean required) {
        if (args == null || !args.containsKey(key) || (!required && args.get(key) == null)) {
            if (required) {
                throw new IllegalArgumentException("Missing required argument: " + key);
            }
            return 0L;
        }
        Object val = args.get(key);
        if (val instanceof Number n) {
            try {
                return decimalValue(n).longValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                throw new IllegalArgumentException(
                        "Argument '" + key + "' must be a whole number in the long range", e);
            }
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "Argument '" + key + "' must be a number, got: " + s);
            }
        }
        throw new IllegalArgumentException("Argument '" + key + "' must be a number");
    }

    public static long getPositiveLongArg(Map<String, Object> args, String key, boolean required) {
        long value = getLongArg(args, key, required);
        if (required && value <= 0) {
            throw new IllegalArgumentException(
                    "Argument '" + key + "' must be a positive number (got: " + value + ")");
        }
        return value;
    }

    public static int getIntArg(
            Map<String, Object> args, String key, int defaultValue, int min, int max) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return defaultValue;
        }
        Object val = args.get(key);
        BigDecimal parsed;
        if (val instanceof Number n) {
            try {
                parsed = decimalValue(n);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "Argument '" + key + "' must be a finite number", e);
            }
        } else if (val instanceof String s && !s.isBlank()) {
            try {
                parsed = new BigDecimal(s.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "Argument '" + key + "' must be a number, got: " + s);
            }
        } else {
            throw new IllegalArgumentException("Argument '" + key + "' must be a number");
        }
        if (parsed.signum() != 0 && parsed.stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException(
                    "Argument '" + key + "' must be a whole number, got: " + val);
        }
        if (parsed.compareTo(BigDecimal.valueOf(min)) < 0) {
            return min;
        }
        return parsed.min(BigDecimal.valueOf(max)).intValue();
    }

    public static boolean getBooleanArg(
            Map<String, Object> args, String key, boolean defaultValue) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return defaultValue;
        }
        Object val = args.get(key);
        if (val instanceof Boolean b) {
            return b;
        }
        if (val instanceof String s) {
            String normalized = s.trim();
            if ("true".equalsIgnoreCase(normalized)) {
                return true;
            }
            if ("false".equalsIgnoreCase(normalized)) {
                return false;
            }
        }
        throw new IllegalArgumentException("Argument '" + key + "' must be a boolean");
    }

    private static BigDecimal decimalValue(Number number) {
        return switch (number) {
            case BigDecimal decimal -> decimal;
            case BigInteger integer -> new BigDecimal(integer);
            // Preserve the exact binary value, including the representable Long.MIN_VALUE boundary.
            case Double value -> new BigDecimal(value);
            case Float value -> new BigDecimal(value.doubleValue());
            default -> new BigDecimal(number.toString());
        };
    }

    static Map<String, Object> pidSchema(Integer defaultPid) {
        Map<String, Object> schema =
                new LinkedHashMap<>(
                        Map.of(
                                "type",
                                "integer",
                                "minimum",
                                1,
                                "maximum",
                                Long.MAX_VALUE,
                                "description",
                                "Target JVM Process ID"));
        if (defaultPid != null) {
            schema.put("default", defaultPid);
        }
        return schema;
    }

    static List<String> requiredPidArguments(Integer defaultPid) {
        return defaultPid == null ? List.of("pid") : List.of();
    }

    static long resolvePid(
            Map<String, Object> args, Integer defaultPid, boolean restrictToDefaultPid) {
        long pid;
        if (args != null && args.get("pid") != null) {
            pid = getPositiveLongArg(args, "pid", true);
        } else if (defaultPid != null) {
            pid = getPositiveLongArg(Map.of("pid", defaultPid), "pid", true);
        } else {
            pid = getPositiveLongArg(args, "pid", true);
        }

        if (restrictToDefaultPid && defaultPid != null && pid != defaultPid.longValue()) {
            throw new IllegalArgumentException(
                    "Target PID "
                            + pid
                            + " is not permitted; server is restricted to PID "
                            + defaultPid);
        }
        return pid;
    }
}
