import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Closed-loop load generator for ModelMesh. Run with: java loadtest/LoadTest.java load|failure [options]
 *
 *   load     steady traffic; reports throughput and p50/p95/p99
 *   failure  same traffic, but mock-a is taken down for the middle third of the run
 *
 * Options: --url=http://localhost:8080 --workers=32 --seconds=30 --warmup=3 --victim=mock-a --out=file.md
 *          --api-key=KEY (an admin key, when the gateway runs with authentication on)
 *   --slow=mock-a:0.05:800   give mock-a a slow tail: 5% of its calls take 800 ms
 *   --hedge-ms=150           turn hedging on with a 150 ms delay (0 = off)
 */
public class LoadTest {

    static final Pattern PROVIDER = Pattern.compile("\"provider\"\\s*:\\s*\"([^\"]+)\"");
    static final Pattern FAILOVERS = Pattern.compile("\"failovers\"\\s*:\\s*(\\d+)");

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || !(args[0].equals("load") || args[0].equals("failure"))) {
            System.out.println("usage: java loadtest/LoadTest.java load|failure [--url= --workers= --seconds= --warmup= --victim= --out= --api-key=]");
            return;
        }
        String mode = args[0];
        Map<String, String> opt = new ConcurrentHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--") && a.contains("=")) opt.put(a.substring(2, a.indexOf('=')), a.substring(a.indexOf('=') + 1));
        }
        String url = opt.getOrDefault("url", "http://localhost:8080");
        int workers = Integer.parseInt(opt.getOrDefault("workers", "32"));
        int seconds = Integer.parseInt(opt.getOrDefault("seconds", "30"));
        int warmup = Integer.parseInt(opt.getOrDefault("warmup", "3"));
        String victim = opt.getOrDefault("victim", "mock-a");
        String out = opt.get("out");
        String slow = opt.get("slow");
        String hedgeMs = opt.getOrDefault("hedge-ms", "0");
        apiKey = opt.get("api-key"); // needed when the gateway runs with mesh.auth.enabled=true (use an admin key)

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newVirtualThreadPerTaskExecutor()).build();

        // make sure the gateway is up and healthy before starting
        setFailureRate(http, url, victim, 0.0);
        if (slow != null) {
            String[] parts = slow.split(":");
            postAdmin(http, url, "/admin/providers/" + parts[0] + "/slow?rate=" + parts[1] + "&ms=" + parts[2]);
        }
        postAdmin(http, url, "/admin/hedge?delayMs=" + hedgeMs);
        postAdmin(http, url, "/admin/metrics/reset");
        System.out.printf("ModelMesh load test: mode=%s workers=%d seconds=%d warmup=%d url=%s%n", mode, workers, seconds, warmup, url);

        long startNs = System.nanoTime();
        long warmEndNs = startNs + warmup * 1_000_000_000L;
        long endNs = warmEndNs + seconds * 1_000_000_000L;

        int buckets = seconds + 2;
        AtomicLong[] okPerSec = new AtomicLong[buckets];
        AtomicLong[] failPerSec = new AtomicLong[buckets];
        for (int i = 0; i < buckets; i++) { okPerSec[i] = new AtomicLong(); failPerSec[i] = new AtomicLong(); }

        long[][] latencies = new long[workers][];
        AtomicInteger ok = new AtomicInteger(), fail = new AtomicInteger(), failedOver = new AtomicInteger();
        Map<String, AtomicInteger> byProvider = new ConcurrentHashMap<>();
        Map<Integer, AtomicInteger> byStatus = new ConcurrentHashMap<>();
        AtomicBoolean stop = new AtomicBoolean();

        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            final int id = w;
            threads.add(Thread.ofVirtual().start(() -> {
                long[] buf = new long[1 << 16];
                int n = 0;
                long seq = 0;
                String client = "load-" + id;
                while (!stop.get()) {
                    String body = "{\"prompt\":\"load " + id + "-" + (seq++) + "\",\"clientId\":\"" + client + "\"}";
                    HttpRequest req = request(url + "/v1/chat")
                            .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build();
                    long t0 = System.nanoTime();
                    int status = -1;
                    String resp = "";
                    try {
                        HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
                        status = r.statusCode();
                        resp = r.body();
                    } catch (Exception e) {
                        status = -1;
                    }
                    long t1 = System.nanoTime();
                    if (t0 < warmEndNs) continue; // warmup: not measured
                    int sec = (int) ((t0 - warmEndNs) / 1_000_000_000L);
                    if (sec >= buckets) sec = buckets - 1;
                    byStatus.computeIfAbsent(status, k -> new AtomicInteger()).incrementAndGet();
                    if (status == 200) {
                        ok.incrementAndGet();
                        okPerSec[sec].incrementAndGet();
                        if (n == buf.length) buf = Arrays.copyOf(buf, n * 2);
                        buf[n++] = (t1 - t0) / 1000; // microseconds
                        Matcher pm = PROVIDER.matcher(resp);
                        if (pm.find()) byProvider.computeIfAbsent(pm.group(1), k -> new AtomicInteger()).incrementAndGet();
                        Matcher fm = FAILOVERS.matcher(resp);
                        if (fm.find() && Integer.parseInt(fm.group(1)) > 0) failedOver.incrementAndGet();
                    } else {
                        fail.incrementAndGet();
                        failPerSec[sec].incrementAndGet();
                    }
                }
                latencies[id] = Arrays.copyOf(buf, n);
            }));
        }

        // control: take the victim down for the middle third of the measured window
        boolean downDone = false, upDone = false;
        long downAtNs = warmEndNs + (seconds / 3) * 1_000_000_000L;
        long upAtNs = warmEndNs + (2L * seconds / 3) * 1_000_000_000L;
        String downSec = "-", upSec = "-";
        while (System.nanoTime() < endNs) {
            long now = System.nanoTime();
            if (mode.equals("failure") && !downDone && now >= downAtNs) {
                setFailureRate(http, url, victim, 1.0);
                downDone = true; downSec = String.valueOf((now - warmEndNs) / 1_000_000_000L);
                System.out.println("  t=" + downSec + "s  " + victim + " taken DOWN (failure rate 100%)");
            }
            if (mode.equals("failure") && !upDone && now >= upAtNs) {
                setFailureRate(http, url, victim, 0.0);
                upDone = true; upSec = String.valueOf((now - warmEndNs) / 1_000_000_000L);
                System.out.println("  t=" + upSec + "s  " + victim + " restored");
            }
            Thread.sleep(50);
        }
        stop.set(true);
        for (Thread t : threads) t.join();
        setFailureRate(http, url, victim, 0.0);
        String metricsJson = get(http, url, "/admin/metrics");
        if (slow != null) {
            postAdmin(http, url, "/admin/providers/" + slow.split(":")[0] + "/slow?rate=0&ms=0");
        }
        postAdmin(http, url, "/admin/hedge?delayMs=0");

        long total = ok.get() + fail.get();
        double throughput = ok.get() / (double) seconds;
        int count = 0;
        for (long[] l : latencies) if (l != null) count += l.length;
        long[] all = new long[count];
        int p = 0;
        for (long[] l : latencies) if (l != null) { System.arraycopy(l, 0, all, p, l.length); p += l.length; }
        Arrays.sort(all);

        StringBuilder sb = new StringBuilder();
        sb.append("### ModelMesh ").append(mode).append(" test\n\n");
        if (slow != null) sb.append("- slow tail: ").append(slow).append(" (provider:share of calls:ms)\n");
        sb.append("- hedging: ").append(hedgeMs.equals("0") ? "off" : "on, after " + hedgeMs + " ms").append('\n');
        Matcher hm = Pattern.compile("\"hedges\"\\s*:\\s*\\{\"fired\"\\s*:\\s*(\\d+),\\s*\"won\"\\s*:\\s*(\\d+)").matcher(metricsJson);
        if (hm.find() && !hedgeMs.equals("0")) sb.append("- hedges fired: ").append(hm.group(1)).append(", won by the second provider: ").append(hm.group(2)).append('\n');
        sb.append(String.format("- workers: %d, measured window: %d s (after %d s warmup)%n", workers, seconds, warmup));
        sb.append(String.format("- requests: %d  succeeded: %d  failed: %d  (%.2f%% success)%n", total, ok.get(), fail.get(), total == 0 ? 0 : 100.0 * ok.get() / total));
        sb.append(String.format("- throughput: %.0f req/s%n", throughput));
        sb.append(String.format("- latency ms: p50=%.1f  p95=%.1f  p99=%.1f  max=%.1f%n", pct(all, 0.50), pct(all, 0.95), pct(all, 0.99), pct(all, 1.0)));
        sb.append("- served by: ").append(new TreeMap<>(snapshot(byProvider))).append('\n');
        sb.append("- requests that failed over to another provider: ").append(failedOver.get()).append('\n');
        if (!byStatus.keySet().equals(java.util.Set.of(200)) && !byStatus.isEmpty()) sb.append("- status codes: ").append(new TreeMap<>(snapshotI(byStatus))).append('\n');
        if (mode.equals("failure")) {
            sb.append(String.format("- %s down from t=%ss to t=%ss%n", victim, downSec, upSec));
            sb.append("\n| second | ok | failed |\n|---|---|---|\n");
            for (int i = 0; i < seconds; i++) sb.append(String.format("| %d | %d | %d |%n", i, okPerSec[i].get(), failPerSec[i].get()));
        }
        System.out.println();
        System.out.println(sb);
        if (out != null) {
            Files.writeString(Path.of(out), sb.toString(), StandardCharsets.UTF_8);
            System.out.println("saved to " + out);
        }
    }

    static Map<String, Integer> snapshot(Map<String, AtomicInteger> m) {
        Map<String, Integer> r = new TreeMap<>();
        m.forEach((k, v) -> r.put(k, v.get()));
        return r;
    }

    static Map<Integer, Integer> snapshotI(Map<Integer, AtomicInteger> m) {
        Map<Integer, Integer> r = new TreeMap<>();
        m.forEach((k, v) -> r.put(k, v.get()));
        return r;
    }

    /** latencies are in microseconds, sorted; returns milliseconds (nearest-rank). */
    static double pct(long[] sorted, double p) {
        if (sorted.length == 0) return 0;
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        idx = Math.max(0, Math.min(sorted.length - 1, idx));
        return sorted[idx] / 1000.0;
    }

    /** Set by --api-key=KEY: sent as a Bearer token on every request. */
    static volatile String apiKey;

    static HttpRequest.Builder request(String uri) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(uri));
        if (apiKey != null && !apiKey.isBlank()) {
            b.header("Authorization", "Bearer " + apiKey);
        }
        return b;
    }

    static void postAdmin(HttpClient http, String url, String path) throws Exception {
        HttpRequest r = request(url + path)
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            System.out.println("Admin call failed: " + path + " -> HTTP " + resp.statusCode() + " " + resp.body());
            System.exit(1);
        }
    }

    static String get(HttpClient http, String url, String path) throws Exception {
        HttpRequest r = request(url + path).timeout(Duration.ofSeconds(5)).GET().build();
        return http.send(r, HttpResponse.BodyHandlers.ofString()).body();
    }

    static void setFailureRate(HttpClient http, String url, String name, double value) throws Exception {
        HttpRequest r = request(url + "/admin/providers/" + name + "/failure-rate?value=" + value)
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> resp;
        try {
            resp = http.send(r, HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException e) {
            System.out.println("Cannot reach ModelMesh at " + url + ". Start it first (see README).");
            System.exit(1);
            return;
        }
        if (resp.statusCode() != 200) {
            System.out.println("Admin call failed: HTTP " + resp.statusCode() + " " + resp.body());
            System.exit(1);
        }
    }
}
