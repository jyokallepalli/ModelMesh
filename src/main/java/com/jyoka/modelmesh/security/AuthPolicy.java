package com.jyoka.modelmesh.security;

import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Decides whether a request may proceed. It works on plain strings, so it
 * knows nothing about servlets and is easy to test.
 *
 * Rules, in order:
 *   1. A path with anything unusual in it is refused (400). See {@link #isSuspicious}.
 *   2. A public path (default only /metrics) needs no key.
 *   3. Every other path needs a valid key (401). Unknown paths need one too, so
 *      the gateway does not reveal which paths exist.
 *   4. /admin and everything under it needs an ADMIN key (403 for a USER key).
 *
 * The default is "deny": a new endpoint is protected without anyone having to
 * remember to list it.
 */
public class AuthPolicy {

    public enum Verdict { ALLOW, BAD_REQUEST, UNAUTHORIZED, FORBIDDEN }

    /** caller is set only for ALLOW on a path that needed a key. */
    public record Decision(Verdict verdict, Caller caller) {}

    private final ApiKeyStore store;
    private final Set<String> publicPaths;

    public AuthPolicy(ApiKeyStore store, Set<String> publicPaths) {
        this.store = store;
        this.publicPaths = new HashSet<>(publicPaths);
    }

    public Decision decide(String path, String authorizationHeader, String apiKeyHeader) {
        if (isSuspicious(path)) {
            return new Decision(Verdict.BAD_REQUEST, null);
        }
        if (publicPaths.contains(path)) {
            return new Decision(Verdict.ALLOW, null);
        }
        String key = extractKey(authorizationHeader, apiKeyHeader);
        Optional<Caller> caller = store.authenticate(key);
        if (caller.isEmpty()) {
            return new Decision(Verdict.UNAUTHORIZED, null);
        }
        if (isAdminPath(path) && !caller.get().isAdmin()) {
            return new Decision(Verdict.FORBIDDEN, null);
        }
        return new Decision(Verdict.ALLOW, caller.get());
    }

    /** True when the key was missing altogether (as opposed to wrong). */
    public static boolean keyMissing(String authorizationHeader, String apiKeyHeader) {
        String key = extractKey(authorizationHeader, apiKeyHeader);
        return key == null || key.isBlank();
    }

    /** "Authorization: Bearer KEY" first, otherwise "X-API-Key: KEY". */
    static String extractKey(String authorizationHeader, String apiKeyHeader) {
        if (authorizationHeader != null) {
            String value = authorizationHeader.trim();
            if (value.length() > 7 && value.regionMatches(true, 0, "Bearer ", 0, 7)) {
                return value.substring(7).trim();
            }
        }
        return apiKeyHeader == null ? null : apiKeyHeader.trim();
    }

    static boolean isAdminPath(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.equals("/admin") || lower.startsWith("/admin/");
    }

    /**
     * No real endpoint of this gateway needs a ';' (path parameters), a '%'
     * (encoded characters), a backslash, an empty segment, or '.' and '..'
     * segments. Spring can treat such paths as an ordinary one (for example
     * "/admin;x/providers" reaches the same controller as "/admin/providers"),
     * so a check that only looks at the raw text could be walked around.
     * Refusing them outright closes that door.
     */
    static boolean isSuspicious(String path) {
        if (path == null || path.isEmpty() || path.charAt(0) != '/') {
            return true;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == ';' || c == '%' || c == '\\' || c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        if (path.contains("//")) {
            return true;
        }
        for (String segment : path.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return true;
            }
        }
        return false;
    }
}
