import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Submits many background jobs through the load balancer, kills something while they run (a command you give), then
 * checks that every accepted job finished with the right answer.
 *
 * Run from the repo folder (Java 21, no build needed):
 *   java loadgen\JobKillTest.java "--kill=docker kill compose-gateway2-1"
 *
 * Options (all optional):
 *   --url=http://localhost:8080   the load balancer
 *   --jobs=300                    how many jobs to submit
 *   --kill-after-ms=700           run the --kill command this long after the first submit (0 = after all are submitted)
 *   --kill=COMMAND                the command that breaks something; leave it out to run without a failure
 *   --timeout-s=90                how long to wait for the jobs to finish
 *   --api-key=KEY                 send this API key (when authentication is on)
 *
 * Exit code 0 only if every accepted job succeeded with its own answer.
 * A job with attempts above 1 was taken over after its first worker died, which is what this test is for.
 */
public class JobKillTest {
    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"(job_[A-Za-z0-9]+)\"");
    private static final Pattern STATUS = Pattern.compile("\"status\"\\s*:\\s*\"([a-z]+)\"");
    private static final Pattern ATTEMPTS = Pattern.compile("\"attempts\"\\s*:\\s*([0-9]+)");
    private static final Pattern TEXT = Pattern.compile("\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = new TreeMap<>();
        for (String a : args) {
            if (a.startsWith("--") && a.contains("=")) {
                opt.put(a.substring(2, a.indexOf('=')), a.substring(a.indexOf('=') + 1));
            } else {
                System.err.println("unknown argument: " + a);
                System.exit(2);
            }
        }
        String url = opt.getOrDefault("url", "http://localhost:8080").replaceAll("/+$", "");
        int jobs = Integer.parseInt(opt.getOrDefault("jobs", "300"));
        long killAfterMs = Long.parseLong(opt.getOrDefault("kill-after-ms", "700"));
        String killCommand = opt.get("kill");
        long timeoutMs = Long.parseLong(opt.getOrDefault("timeout-s", "90")) * 1000;
        String apiKey = opt.get("api-key");

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        Map<String, Integer> ids = new ConcurrentHashMap<>(); // job id -> index of its prompt
        List<String> rejected = java.util.Collections.synchronizedList(new ArrayList<>());
        long start = System.currentTimeMillis();

        Thread killer = new Thread(() -> {
            try {
                Thread.sleep(killAfterMs);
                System.out.println("[" + (System.currentTimeMillis() - start) + " ms] running: " + killCommand);
                boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
                ProcessBuilder pb = windows ? new ProcessBuilder("cmd", "/c", killCommand)
                        : new ProcessBuilder("sh", "-c", killCommand);
                pb.inheritIO();
                int code = pb.start().waitFor();
                System.out.println("[" + (System.currentTimeMillis() - start) + " ms] command finished with code " + code);
            } catch (Exception e) {
                System.out.println("kill command failed: " + e);
            }
        });
        if (killCommand != null && killAfterMs > 0) {
            killer.start();
        }

        ExecutorService pool = Executors.newFixedThreadPool(16);
        for (int i = 0; i < jobs; i++) {
            final int n = i;
            pool.submit(() -> {
                String body = "{\"prompt\":\"kill test job " + n + "\",\"clientId\":\"kt-" + n + "\"}";
                String last = "no answer";
                // the load balancer may hit the dying instance once; a key it held stays "in progress" for a few seconds
                for (int attempt = 0; attempt < 40; attempt++) {
                    try {
                        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url + "/v1/jobs"))
                                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                                .header("Idempotency-Key", "kt-" + start + "-" + n) // a retry cannot create a second job
                                .header("Authorization", apiKey == null ? "Bearer none" : "Bearer " + apiKey)
                                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                                HttpResponse.BodyHandlers.ofString());
                        Matcher m = ID.matcher(r.body());
                        if (r.statusCode() == 202 && m.find()) {
                            ids.put(m.group(1), n);
                            return;
                        }
                        last = "HTTP " + r.statusCode() + " " + r.body();
                        if (r.statusCode() != 502 && r.statusCode() != 503 && r.statusCode() != 409) {
                            rejected.add("job " + n + ": HTTP " + r.statusCode() + " " + r.body());
                            return;
                        }
                    } catch (Exception e) {
                        last = e.toString();
                    }
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
                rejected.add("job " + n + ": not accepted after 40 tries, last answer: " + last);
            });
        }
        pool.shutdown();
        pool.awaitTermination(60, TimeUnit.SECONDS);
        System.out.println("[" + (System.currentTimeMillis() - start) + " ms] submitted: " + ids.size() + " accepted, "
                + rejected.size() + " not accepted");
        if (killCommand != null && killAfterMs == 0) {
            killer.start();
        }
        killer.join(30_000);

        int succeeded = 0;
        int failed = 0;
        int wrongAnswer = 0;
        int recovered = 0;
        Map<String, String> pending = new ConcurrentHashMap<>(); // id -> last status seen
        for (String id : ids.keySet()) {
            pending.put(id, "unknown");
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!pending.isEmpty() && System.currentTimeMillis() < deadline) {
            for (String id : new ArrayList<>(pending.keySet())) {
                try {
                    HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url + "/v1/jobs/" + id))
                            .timeout(Duration.ofSeconds(5)).header("Authorization",
                                    apiKey == null ? "Bearer none" : "Bearer " + apiKey).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    Matcher s = STATUS.matcher(r.body());
                    String status = s.find() ? s.group(1) : "?";
                    pending.put(id, status);
                    if (status.equals("succeeded") || status.equals("failed")) {
                        pending.remove(id);
                        Matcher a = ATTEMPTS.matcher(r.body());
                        int attempts = a.find() ? Integer.parseInt(a.group(1)) : 1;
                        if (attempts > 1) {
                            recovered++;
                        }
                        if (status.equals("succeeded")) {
                            succeeded++;
                            Matcher t = TEXT.matcher(r.body());
                            String expected = "echo: kill test job " + ids.get(id);
                            if (!t.find() || !t.group(1).endsWith(expected)) {
                                wrongAnswer++;
                            }
                        } else {
                            failed++;
                        }
                    }
                } catch (Exception e) {
                    // an instance may be down: the load balancer sends the next read elsewhere
                }
            }
            if (!pending.isEmpty()) {
                Thread.sleep(500);
            }
        }

        long seconds = (System.currentTimeMillis() - start) / 1000;
        System.out.println();
        System.out.println("Accepted jobs:            " + ids.size() + " of " + jobs);
        System.out.println("Succeeded:                " + succeeded);
        System.out.println("Failed:                   " + failed);
        System.out.println("Still unfinished:         " + pending.size());
        System.out.println("Wrong answer:             " + wrongAnswer);
        System.out.println("Taken over (attempts>1):  " + recovered);
        System.out.println("Total time:               " + seconds + " s");
        for (String r : rejected) {
            System.out.println("  not accepted: " + r);
        }
        boolean ok = failed == 0 && pending.isEmpty() && wrongAnswer == 0 && succeeded == ids.size() && !ids.isEmpty();
        System.out.println(ok ? "RESULT: PASS, every accepted job finished once with its own answer"
                : "RESULT: FAIL");
        System.exit(ok ? 0 : 1);
    }
}
