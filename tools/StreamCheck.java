import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Checks streaming against a running gateway and shows why it matters: how soon the first words
 * arrive (time to first piece) compared with when the whole answer arrives.
 *
 *   java tools/StreamCheck.java
 *   java tools/StreamCheck.java --prompt="Explain TCP slow start in two sentences" --runs=3
 *   java tools/StreamCheck.java --api-key=demo-user-key        (when authentication is on)
 *   java tools/StreamCheck.java --url=http://localhost:8081
 *
 * Options: --url=http://localhost:8080  --api-key=KEY  --prompt=TEXT  --runs=1
 * Every request sends Cache-Control: no-cache, so each run goes to a real provider call.
 * To try a real model: start the gateway with the Claude provider on (see README, "Real Claude
 * provider") and raise mesh.resilience.timeout-ms to 30000.
 */
public class StreamCheck {
    public static void main(String[] args) throws Exception {
        Map<String, String> opt = new HashMap<>();
        for (String arg : args) {
            if (arg.startsWith("--") && arg.contains("=")) {
                opt.put(arg.substring(2, arg.indexOf('=')), arg.substring(arg.indexOf('=') + 1));
            } else {
                System.out.println("usage: java tools/StreamCheck.java [--url=... --api-key=... --prompt=... --runs=N]");
                System.exit(1);
            }
        }
        String url = opt.getOrDefault("url", "http://localhost:8080");
        String apiKey = opt.get("api-key");
        String prompt = opt.getOrDefault("prompt", "Explain in three sentences why streaming makes chat apps feel faster.");
        int runs = Integer.parseInt(opt.getOrDefault("runs", "1"));
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        String body = "{\"prompt\":\"" + escape(prompt) + "\"}";

        System.out.println("prompt: " + prompt);
        for (int run = 1; run <= runs; run++) {
            System.out.println();
            System.out.println("run " + run);
            stream(http, url, apiKey, body);
            plain(http, url, apiKey, body);
        }
    }

    static void stream(HttpClient http, String url, String apiKey, String body) throws Exception {
        long start = System.nanoTime();
        HttpResponse<Stream<String>> response = http.send(request(url + "/v1/chat/stream", apiKey, body)
                .header("Accept", "text/event-stream").build(), HttpResponse.BodyHandlers.ofLines());
        if (response.statusCode() != 200) {
            System.out.println("  stream: HTTP " + response.statusCode() + " " + String.join("", (Iterable<String>) response.body()::iterator));
            return;
        }
        long firstMs = -1;
        int pieces = 0;
        StringBuilder text = new StringBuilder();
        String provider = "?", model = "?", done = null, error = null;
        String event = null;
        Iterator<String> lines = response.body().iterator();
        while (lines.hasNext()) {
            String line = lines.next();
            if (line.startsWith("event:")) {
                event = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                String data = line.substring(5).trim();
                if ("meta".equals(event)) {
                    provider = field(data, "provider");
                    model = field(data, "model");
                } else if ("delta".equals(event)) {
                    if (firstMs < 0) {
                        firstMs = (System.nanoTime() - start) / 1_000_000;
                    }
                    pieces++;
                    text.append(unescape(field(data, "text")));
                } else if ("done".equals(event)) {
                    done = data;
                } else if ("error".equals(event)) {
                    error = data;
                }
            }
        }
        long totalMs = (System.nanoTime() - start) / 1_000_000;
        System.out.printf("  stream: first piece after %d ms, complete after %d ms, %d pieces (provider %s, model %s)%n",
                firstMs, totalMs, pieces, provider, model);
        if (error != null) {
            System.out.println("  stream ended with an error event: " + error);
        }
        if (done != null) {
            System.out.printf("  done:   cache=%s finish=%s tokens in=%s out=%s estimated=%s failovers=%s%n",
                    field(done, "cache"), field(done, "finishReason"), number(done, "inputTokens"),
                    number(done, "outputTokens"), bool(done, "estimated"), number(done, "failovers"));
        }
        System.out.println("  text:   " + preview(text.toString()));
    }

    static void plain(HttpClient http, String url, String apiKey, String body) throws Exception {
        long start = System.nanoTime();
        HttpResponse<String> response = http.send(request(url + "/v1/chat", apiKey, body).build(),
                HttpResponse.BodyHandlers.ofString());
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.printf("  /v1/chat (not streamed): the whole answer arrives after %d ms (HTTP %d)%n", ms, response.statusCode());
    }

    static HttpRequest.Builder request(String uri, String apiKey, String body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(uri))
                .timeout(Duration.ofSeconds(180))
                .header("Content-Type", "application/json")
                .header("Cache-Control", "no-cache")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (apiKey != null && !apiKey.isBlank()) {
            b.header("Authorization", "Bearer " + apiKey);
        }
        return b;
    }

    static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1) : "?";
    }

    static String number(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":(-?\\d+)").matcher(json);
        return m.find() ? m.group(1) : "?";
    }

    static String bool(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":(true|false)").matcher(json);
        return m.find() ? m.group(1) : "?";
    }

    static String unescape(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                out.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n' -> out.append('\n');
                case 't' -> out.append('\t');
                case 'r' -> out.append('\r');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'u' -> {
                    out.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                    i += 4;
                }
                default -> out.append(n);
            }
        }
        return out.toString();
    }

    static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    static String preview(String text) {
        String flat = text.replace("\n", " ");
        return flat.length() > 100 ? flat.substring(0, 100) + "..." : flat;
    }
}
