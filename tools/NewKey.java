import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Makes a new API key for a tenant.
 *
 *   java tools/NewKey.java acme user
 *   java tools/NewKey.java ops admin
 *
 * It prints the key (give it to the client, it is shown once and not stored anywhere)
 * and the config entry to add to mesh.auth.keys (only the SHA-256 hash of the key).
 */
public class NewKey {
    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !Pattern.matches("[A-Za-z0-9_-]{1,64}", args[0])
                || !(args[1].equalsIgnoreCase("user") || args[1].equalsIgnoreCase("admin"))) {
            System.out.println("usage: java tools/NewKey.java <tenant> <user|admin>");
            System.out.println("tenant: 1 to 64 letters, digits, _ or -");
            System.exit(1);
        }
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        String key = "mm_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String hash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));

        System.out.println();
        System.out.println("API key (give it to the client; it cannot be recovered later):");
        System.out.println("  " + key);
        System.out.println();
        System.out.println("Config entry (add it to mesh.auth.keys, entries separated by commas):");
        System.out.println("  " + args[0] + ":" + args[1].toLowerCase() + ":" + hash);
        System.out.println();
    }
}
