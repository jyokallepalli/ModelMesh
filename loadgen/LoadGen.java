import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Open-loop load generator for ModelMesh (and anything else that takes POST /v1/chat).
 *
 *   java loadgen/LoadGen.java --url=http://localhost:8080/v1/chat --rate=100 --seconds=60
 *
 * Open loop means requests are sent on a fixed schedule (--rate per second) whether or not earlier
 * ones have finished. A closed-loop tool (loadtest/LoadTest.java) slows down when the system slows
 * down and so hides queueing; this one keeps sending. Latency is measured from the moment a request
 * was SUPPOSED to be sent, so if the generator itself falls behind that shows up as latency instead
 * of being hidden.
 *
 * Options (all optional):
 *   --url=A,B,C         one or more chat URLs; requests go to them in turn (client-side round robin)
 *   --rate=50           requests per second
 *   --seconds=30        how long to send
 *   --prompts=0         0 = a unique prompt per request (never cached); N = pick from N prompts (cache hits)
 *   --clients=64        number of distinct clientId values (the rate limit is per client)
 *   --timeout-ms=5000   per-request client timeout
 *   --max-in-flight=5000  requests beyond this are counted as "dropped" and not sent
 *   --api-key=KEY       sent as Authorization: Bearer KEY
 *   --header=Name:Value extra request header; repeat it (for example --header=X-Require:reasoning)
 *   --at=20=COMMAND     run a shell command 20 seconds into the run; repeat it. Use it to stop and start things.
 *   --out=report.md     write the report here as well as printing it
 *   --csv=timeline.csv  write the per-second timeline as CSV
 *   --max-error-pct=1   exit with status 1 if more than this percent of requests failed (429 is not counted as failure)
 */
public class LoadGen {

    /** One finished request. */
    record Rec(int second, long latencyUs, int status, String error, String instance, String target) {
        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    record Action(int second, String command) {}

    record Event(long atMs, String text) {}

    public static void main(String[] args) throws Exception {
        Config c = Config.parse(args);
        if (c == null) {
            return;
        }
        System.exit(run(c));
    }

    static int run(Config c) throws Exception {
        ConcurrentLinkedQueue<Rec> records = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Event> events = new ConcurrentLinkedQueue<>();
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger dropped = new AtomicInteger();
        long[] maxLagNanos = new long[1];

        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(c.timeoutMs))
                .executor(pool).build();

        long total = (long) c.rate * c.seconds;
        long startNanos = System.nanoTime() + 200_000_000L; // small head start so the first request is on time
        long startWall = System.currentTimeMillis() + 200;

        Thread actions = new Thread(() -> runActions(c.actions, startWall, events), "actions");
        actions.setDaemon(true);
        actions.start();

        System.out.printf("sending %d requests at %d/s for %d s to %s%n", total, c.rate, c.seconds, c.urls);
        for (long i = 0; i < total; i++) {
            long intended = startNanos + i * 1_000_000_000L / c.rate;
            long wait;
            while ((wait = intended - System.nanoTime()) > 0) {
                LockSupport.parkNanos(wait);
            }
            long lag = System.nanoTime() - intended;
            if (lag > maxLagNanos[0]) {
                maxLagNanos[0] = lag;
            }
            if (inFlight.get() >= c.maxInFlight) {
                dropped.incrementAndGet();
                continue;
            }
            final long index = i;
            inFlight.incrementAndGet();
            pool.submit(() -> {
                try {
                    records.add(send(http, c, index, intended, startNanos));
                } finally {
                    inFlight.decrementAndGet();
                }
            });
        }
        // let the stragglers finish (they time out at the latest after timeoutMs)
        long deadline = System.nanoTime() + (c.timeoutMs + 2000L) * 1_000_000L;
        while (inFlight.get() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        actions.join(TimeUnit.SECONDS.toMillis(30));
        pool.shutdownNow();

        List<Rec> all = new ArrayList<>(records);
        List<Event> evs = new ArrayList<>(events);
        String report = Report.build(c, all, evs, dropped.get(), maxLagNanos[0] / 1_000_000.0, total);
        System.out.println(report);
        if (c.out != null) {
            Files.writeString(Path.of(c.out), report, StandardCharsets.UTF_8);
            System.out.println("report written to " + c.out);
        }
        if (c.csv != null) {
            Files.writeString(Path.of(c.csv), Report.csv(c, all), StandardCharsets.UTF_8);
            System.out.println("timeline written to " + c.csv);
        }
        double errorPct = Report.errorPct(all, dropped.get(), total);
        if (c.maxErrorPct >= 0 && errorPct > c.maxErrorPct) {
            System.out.printf(Locale.ROOT, "FAILED: %.2f%% of requests failed, limit is %.2f%%%n", errorPct, c.maxErrorPct);
            return 1;
        }
        return 0;
    }

    static Rec send(HttpClient http, Config c, long index, long intendedNanos, long startNanos) {
        int second = (int) ((intendedNanos - startNanos) / 1_000_000_000L);
        String target = c.urls.get((int) (index % c.urls.size()));
        String prompt = c.prompts > 0 ? "load prompt " + (index % c.prompts) : "load prompt unique " + index;
        String body = "{\"prompt\":\"" + prompt + "\",\"clientId\":\"load-" + (index % c.clients) + "\"}";
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofMillis(c.timeoutMs))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (c.apiKey != null) {
            request.header("Authorization", "Bearer " + c.apiKey);
        }
        for (String[] h : c.headers) {
            request.header(h[0], h[1]);
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            long us = (System.nanoTime() - intendedNanos) / 1000;
            String instance = response.headers().firstValue("X-Served-By").orElse("(none)");
            return new Rec(second, us, response.statusCode(), null, instance, target);
        } catch (HttpTimeoutException e) {
            return new Rec(second, (System.nanoTime() - intendedNanos) / 1000, 0, "timeout", null, target);
        } catch (ConnectException e) {
            return new Rec(second, (System.nanoTime() - intendedNanos) / 1000, 0, "connect_error", null, target);
        } catch (IOException e) {
            return new Rec(second, (System.nanoTime() - intendedNanos) / 1000, 0, "io_error", null, target);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Rec(second, (System.nanoTime() - intendedNanos) / 1000, 0, "interrupted", null, target);
        }
    }

    static void runActions(List<Action> actions, long startWall, ConcurrentLinkedQueue<Event> events) {
        List<Action> sorted = new ArrayList<>(actions);
        sorted.sort((a, b) -> Integer.compare(a.second(), b.second()));
        for (Action a : sorted) {
            long wait = startWall + a.second() * 1000L - System.currentTimeMillis();
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    return;
                }
            }
            long at = System.currentTimeMillis() - startWall;
            System.out.printf("[t=%ds] running: %s%n", a.second(), a.command());
            try {
                boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
                ProcessBuilder pb = windows ? new ProcessBuilder("cmd", "/c", a.command())
                        : new ProcessBuilder("sh", "-c", a.command());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                int code = p.waitFor();
                long took = System.currentTimeMillis() - startWall - at;
                events.add(new Event(at, "`" + a.command() + "` exit " + code + " (" + took + " ms)"));
                if (!out.isEmpty()) {
                    System.out.println("    " + out.replace("\n", "\n    "));
                }
            } catch (Exception e) {
                events.add(new Event(at, "`" + a.command() + "` could not run: " + e.getMessage()));
            }
        }
    }

    // ---- options -----------------------------------------------------------------------------

    static final class Config {
        List<String> urls = new ArrayList<>(List.of("http://localhost:8080/v1/chat"));
        int rate = 50;
        int seconds = 30;
        int prompts = 0;
        int clients = 64;
        long timeoutMs = 5000;
        int maxInFlight = 5000;
        String apiKey;
        List<String[]> headers = new ArrayList<>();
        List<Action> actions = new ArrayList<>();
        String out;
        String csv;
        double maxErrorPct = -1;

        static Config parse(String[] args) {
            Config c = new Config();
            if (args.length == 0) {
                System.out.println("usage: java loadgen/LoadGen.java --url=http://localhost:8080/v1/chat --rate=100 --seconds=60 [options]");
                System.out.println("see the comment at the top of loadgen/LoadGen.java for every option");
                return null;
            }
            for (String a : args) {
                if (!a.startsWith("--") || !a.contains("=")) {
                    throw new IllegalArgumentException("options look like --name=value, got: " + a);
                }
                String name = a.substring(2, a.indexOf('='));
                String value = a.substring(a.indexOf('=') + 1);
                switch (name) {
                    case "url" -> {
                        c.urls = new ArrayList<>();
                        for (String u : value.split(",")) {
                            if (!u.isBlank()) {
                                c.urls.add(u.trim());
                            }
                        }
                        if (c.urls.isEmpty()) {
                            throw new IllegalArgumentException("--url needs at least one URL");
                        }
                    }
                    case "rate" -> c.rate = positive(name, value);
                    case "seconds" -> c.seconds = positive(name, value);
                    case "prompts" -> c.prompts = nonNegative(name, value);
                    case "clients" -> c.clients = positive(name, value);
                    case "timeout-ms" -> c.timeoutMs = positive(name, value);
                    case "max-in-flight" -> c.maxInFlight = positive(name, value);
                    case "api-key" -> c.apiKey = value;
                    case "header" -> {
                        int colon = value.indexOf(':');
                        if (colon <= 0) {
                            throw new IllegalArgumentException("--header looks like Name:Value, got: " + value);
                        }
                        c.headers.add(new String[] {value.substring(0, colon).trim(), value.substring(colon + 1).trim()});
                    }
                    case "at" -> {
                        int eq = value.indexOf('=');
                        if (eq <= 0) {
                            throw new IllegalArgumentException("--at looks like --at=20=COMMAND, got: " + value);
                        }
                        c.actions.add(new Action(nonNegative("at", value.substring(0, eq)), value.substring(eq + 1)));
                    }
                    case "out" -> c.out = value;
                    case "csv" -> c.csv = value;
                    case "max-error-pct" -> c.maxErrorPct = Double.parseDouble(value);
                    default -> throw new IllegalArgumentException("unknown option --" + name);
                }
            }
            return c;
        }

        static int positive(String name, String value) {
            int n = Integer.parseInt(value.trim());
            if (n <= 0) {
                throw new IllegalArgumentException("--" + name + " must be above zero");
            }
            return n;
        }

        static int nonNegative(String name, String value) {
            int n = Integer.parseInt(value.trim());
            if (n < 0) {
                throw new IllegalArgumentException("--" + name + " must not be negative");
            }
            return n;
        }
    }

    // ---- report ------------------------------------------------------------------------------

    static final class Report {

        static boolean isFailure(Rec r) {
            return !r.ok() && r.status != 429;
        }

        static double errorPct(List<Rec> all, int dropped, long total) {
            if (total == 0) {
                return 0;
            }
            long failed = dropped;
            for (Rec r : all) {
                if (isFailure(r)) {
                    failed++;
                }
            }
            return failed * 100.0 / total;
        }

        static double percentileMs(long[] sortedUs, double p) {
            if (sortedUs.length == 0) {
                return Double.NaN;
            }
            int idx = (int) Math.ceil(p / 100.0 * sortedUs.length) - 1;
            return sortedUs[Math.max(0, Math.min(sortedUs.length - 1, idx))] / 1000.0;
        }

        static String ms(double v) {
            return Double.isNaN(v) ? "-" : String.format(Locale.ROOT, "%.1f", v);
        }

        static String build(Config c, List<Rec> all, List<Event> events, int dropped, double maxLagMs, long total) {
            StringBuilder out = new StringBuilder();
            long ok = all.stream().filter(Rec::ok).count();
            long limited = all.stream().filter(r -> r.status == 429).count();
            Map<String, Long> statuses = new TreeMap<>();
            for (Rec r : all) {
                String key = r.error != null ? r.error : String.valueOf(r.status);
                statuses.merge(key, 1L, Long::sum);
            }
            long[] okLat = all.stream().filter(Rec::ok).mapToLong(Rec::latencyUs).sorted().toArray();

            out.append("# LoadGen report\n\n");
            out.append(String.format(Locale.ROOT, "Open loop, %d requests/s for %d s to %s. Prompts: %s. Extra headers: %s.%n%n",
                    c.rate, c.seconds, c.urls, c.prompts == 0 ? "unique each time" : c.prompts + " distinct",
                    c.headers.isEmpty() ? "none" : headerNames(c)));
            out.append("| | |\n|---|---|\n");
            out.append("| Requests planned | ").append(total).append(" |\n");
            out.append("| Completed with 2xx | ").append(ok).append(" |\n");
            out.append("| Rate limited (429) | ").append(limited).append(" |\n");
            out.append("| Failed (everything else, incl. network errors) | ").append(all.size() - ok - limited).append(" |\n");
            out.append("| Dropped by the generator (too many in flight) | ").append(dropped).append(" |\n");
            out.append(String.format(Locale.ROOT, "| Failure rate | %.2f%% |%n", errorPct(all, dropped, total)));
            out.append("| Result codes | ").append(statuses).append(" |\n");
            out.append(String.format(Locale.ROOT, "| Latency of 2xx p50 / p90 / p99 / p99.9 / max (ms) | %s / %s / %s / %s / %s |%n",
                    ms(percentileMs(okLat, 50)), ms(percentileMs(okLat, 90)), ms(percentileMs(okLat, 99)),
                    ms(percentileMs(okLat, 99.9)), ms(percentileMs(okLat, 100))));
            out.append(String.format(Locale.ROOT, "| Generator lag, worst (ms) | %.1f |%n%n", maxLagMs));
            out.append("Latency is measured from the scheduled send time, so a slow generator shows up as latency, not as silence. "
                    + "If the worst generator lag is large compared with the latencies, the load generator itself was the bottleneck.\n\n");

            // who answered
            Map<String, long[]> byInstance = new TreeMap<>();
            for (Rec r : all) {
                if (r.instance == null) {
                    continue;
                }
                long[] s = byInstance.computeIfAbsent(r.instance, k -> new long[] {0, Long.MAX_VALUE, -1});
                s[0]++;
                s[1] = Math.min(s[1], r.second);
                s[2] = Math.max(s[2], r.second);
            }
            if (!byInstance.isEmpty()) {
                out.append("## Who answered (X-Served-By)\n\n| Instance | Responses | First second | Last second |\n|---|---|---|---|\n");
                byInstance.forEach((k, v) -> out.append("| ").append(k).append(" | ").append(v[0]).append(" | ")
                        .append(v[1]).append(" | ").append(v[2]).append(" |\n"));
                out.append("\n");
            }
            if (c.urls.size() > 1) {
                Map<String, long[]> byTarget = new TreeMap<>();
                for (Rec r : all) {
                    long[] s = byTarget.computeIfAbsent(r.target, k -> new long[2]);
                    s[0]++;
                    if (isFailure(r)) {
                        s[1]++;
                    }
                }
                out.append("## Per target URL\n\n| URL | Requests | Failed |\n|---|---|---|\n");
                byTarget.forEach((k, v) -> out.append("| ").append(k).append(" | ").append(v[0]).append(" | ").append(v[1]).append(" |\n"));
                out.append("\n");
            }
            if (!events.isEmpty()) {
                out.append("## Events\n\n");
                events.stream().sorted((a, b) -> Long.compare(a.atMs(), b.atMs()))
                        .forEach(e -> out.append(String.format(Locale.ROOT, "- t=%.1f s: %s%n", e.atMs() / 1000.0, e.text())));
                out.append("\n");
            }
            out.append("## Timeline (per scheduled second)\n\n| t (s) | Sent | 2xx | 429 | Failed | p99 of 2xx (ms) |\n|---|---|---|---|---|---|\n");
            out.append(rows(c, all, false));
            return out.toString();
        }

        static String headerNames(Config c) {
            List<String> names = new ArrayList<>();
            for (String[] h : c.headers) {
                names.add(h[0]);
            }
            return String.join(", ", names);
        }

        static String csv(Config c, List<Rec> all) {
            return "second,sent,ok,rate_limited,failed,p99_ms\n" + rows(c, all, true);
        }

        static String rows(Config c, List<Rec> all, boolean csv) {
            int seconds = c.seconds;
            int[] sent = new int[seconds + 1];
            int[] ok = new int[seconds + 1];
            int[] lim = new int[seconds + 1];
            int[] fail = new int[seconds + 1];
            List<List<Long>> lat = new ArrayList<>();
            for (int i = 0; i <= seconds; i++) {
                lat.add(new ArrayList<>());
            }
            for (Rec r : all) {
                int s = Math.max(0, Math.min(seconds, r.second));
                sent[s]++;
                if (r.ok()) {
                    ok[s]++;
                    lat.get(s).add(r.latencyUs);
                } else if (r.status == 429) {
                    lim[s]++;
                } else {
                    fail[s]++;
                }
            }
            StringBuilder b = new StringBuilder();
            for (int s = 0; s < seconds; s++) {
                long[] sorted = lat.get(s).stream().mapToLong(Long::longValue).sorted().toArray();
                String p99 = ms(percentileMs(sorted, 99));
                if (csv) {
                    b.append(s).append(',').append(sent[s]).append(',').append(ok[s]).append(',').append(lim[s])
                            .append(',').append(fail[s]).append(',').append(p99.equals("-") ? "" : p99).append('\n');
                } else {
                    b.append("| ").append(s).append(" | ").append(sent[s]).append(" | ").append(ok[s]).append(" | ")
                            .append(lim[s]).append(" | ").append(fail[s]).append(" | ").append(p99).append(" |\n");
                }
            }
            return b.toString();
        }
    }
}
