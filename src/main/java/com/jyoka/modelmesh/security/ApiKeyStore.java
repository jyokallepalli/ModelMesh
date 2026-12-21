package com.jyoka.modelmesh.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The API keys the gateway accepts. Only SHA-256 hashes are stored, never the
 * keys themselves, so a leaked config file does not leak working keys. The keys
 * are long random strings (see tools/NewKey.java), so a plain unsalted hash is
 * enough: there is nothing to guess.
 *
 * Config format, comma separated: tenant:role:sha256hex
 *   acme:user:3f2a...,ops:admin:9b1c...
 * A tenant can have several keys (for example while rotating a key).
 */
public class ApiKeyStore {

    private static final Pattern TENANT = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");

    private record Entry(byte[] hash, Caller caller) {}

    private final List<Entry> entries;

    private ApiKeyStore(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    /**
     * Reads the config string. A blank string gives an empty store. A bad entry
     * throws, so a typo stops the gateway at startup instead of silently
     * leaving a key out. Error messages name the entry's position only: an
     * entry might hold a raw key by mistake, and that must never reach a log.
     */
    public static ApiKeyStore parse(String config) {
        List<Entry> entries = new ArrayList<>();
        if (config == null || config.isBlank()) {
            return new ApiKeyStore(entries);
        }
        Set<String> seenHashes = new HashSet<>();
        int position = 0;
        for (String raw : config.split(",")) {
            String item = raw.trim();
            if (item.isEmpty()) {
                continue;
            }
            position++;
            String[] parts = item.split(":", -1);
            if (parts.length != 3) {
                throw bad(position, "expected tenant:role:sha256hex");
            }
            String tenant = parts[0].trim();
            if (!TENANT.matcher(tenant).matches()) {
                throw bad(position, "tenant must be 1 to 64 letters, digits, '_' or '-'");
            }
            Role role;
            try {
                role = Role.valueOf(parts[1].trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw bad(position, "role must be user or admin");
            }
            String hash = parts[2].trim();
            if (!SHA256_HEX.matcher(hash).matches()) {
                throw bad(position, "the third part must be a 64 character SHA-256 hex hash, "
                        + "not the key itself (make one with tools/NewKey.java)");
            }
            if (!seenHashes.add(hash.toLowerCase(Locale.ROOT))) {
                throw bad(position, "this key hash appears more than once");
            }
            entries.add(new Entry(HexFormat.of().parseHex(hash), new Caller(tenant, role)));
        }
        return new ApiKeyStore(entries);
    }

    private static IllegalArgumentException bad(int position, String why) {
        return new IllegalArgumentException("mesh.auth.keys entry " + position + " is invalid: " + why);
    }

    /** SHA-256 of the key as lowercase hex: the form that goes in the config. */
    public static String hash(String key) {
        return HexFormat.of().formatHex(sha256(key));
    }

    /**
     * Finds the caller for a key. Every stored hash is compared in constant
     * time and the loop never stops early, so how long this takes does not
     * depend on which key (if any) matched.
     */
    public Optional<Caller> authenticate(String key) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        byte[] presented = sha256(key);
        Caller found = null;
        for (Entry entry : entries) {
            if (MessageDigest.isEqual(presented, entry.hash())) {
                found = entry.caller();
            }
        }
        return Optional.ofNullable(found);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public int size() {
        return entries.size();
    }

    /** The tenants that have at least one key, sorted. */
    public Set<String> tenants() {
        Set<String> out = new TreeSet<>();
        for (Entry entry : entries) {
            out.add(entry.caller().tenant());
        }
        return out;
    }

    private static byte[] sha256(String key) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
