package dev.jvmmcp.core.spring;

import java.util.regex.Pattern;

/** Utility for case-insensitive glob pattern matching (*, ?). */
public final class GlobMatcher {

    private GlobMatcher() {}

    public static boolean matches(String text, String globPattern) {
        if (text == null) {
            return false;
        }
        if (globPattern == null || globPattern.isBlank() || "*".equals(globPattern)) {
            return true;
        }
        if (globPattern.length() > 256) {
            return false;
        }
        return globMatches(text, globPattern);
    }

    /**
     * Matches without a regular expression: a regex built from a glob backtracks exponentially on
     * alternating wildcards and literals, and {@code Matcher.matches()} cannot be interrupted. The
     * two-pointer walk below is O(text x pattern) and mirrors the regex that {@link
     * #compileGlob(String)} builds: {@code *} and {@code ?} consume any character including line
     * terminators, and letters compare case-insensitively with full Unicode case folding.
     */
    private static boolean globMatches(String text, String glob) {
        int[] t = text.codePoints().toArray();
        int[] g = glob.codePoints().toArray();
        int ti = 0;
        int gi = 0;
        int star = -1;
        int mark = 0;
        while (ti < t.length) {
            if (gi < g.length && g[gi] == '*') {
                star = gi++;
                mark = ti;
            } else if (gi < g.length && (g[gi] == '?' || sameIgnoreCase(g[gi], t[ti]))) {
                gi++;
                ti++;
            } else if (star >= 0) {
                gi = star + 1;
                ti = ++mark;
            } else {
                return false;
            }
        }
        while (gi < g.length && g[gi] == '*') {
            gi++;
        }
        return gi == g.length;
    }

    /**
     * Unicode-aware case-insensitive code-point comparison that mirrors {@link
     * Pattern#CASE_INSENSITIVE} combined with {@link Pattern#UNICODE_CASE}: compare directly, then
     * by folded lower case, then by folded upper case so accented and non-ASCII letters match (for
     * example {@code é}/{@code É}, {@code ü}/{@code Ü}).
     */
    private static boolean sameIgnoreCase(int a, int b) {
        return a == b
                || Character.toLowerCase(a) == Character.toLowerCase(b)
                || Character.toUpperCase(a) == Character.toUpperCase(b);
    }

    /** Rejects a glob that is too long to be a sensible filter. */
    public static void requireSupportedLength(String globPattern) {
        if (globPattern != null && globPattern.length() > 256) {
            throw new IllegalArgumentException(
                    "Glob pattern exceeds maximum length of 256 characters");
        }
    }

    public static Pattern compileGlob(String globPattern) {
        if (globPattern == null) {
            return Pattern.compile(".*");
        }
        requireSupportedLength(globPattern);
        StringBuilder regex = new StringBuilder("^");
        boolean lastWasStar = false;
        for (int i = 0; i < globPattern.length(); i++) {
            char c = globPattern.charAt(i);
            if (c == '*') {
                if (!lastWasStar) {
                    regex.append(".*");
                    lastWasStar = true;
                }
            } else {
                lastWasStar = false;
                switch (c) {
                    case '?' -> regex.append(".");
                    case '.', '(', ')', '[', ']', '{', '}', '^', '$', '+', '|', '\\' -> {
                        regex.append('\\').append(c);
                    }
                    default -> regex.append(c);
                }
            }
        }
        regex.append("$");
        return Pattern.compile(
                regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL);
    }
}
