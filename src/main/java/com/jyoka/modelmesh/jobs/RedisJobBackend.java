package com.jyoka.modelmesh.jobs;

import com.jyoka.modelmesh.redis.RedisClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Jobs in Redis, shared by every gateway instance.
 *
 * Layout: a hash {@code mm:job:<id>} per job (expires after the retention time), a list {@code mm:jobs:queue}
 * (new jobs are pushed on the left, workers take from the right: first in, first out) and a list
 * {@code mm:jobs:processing} of the jobs a worker holds. A worker takes a job with RPOPLPUSH, which moves it from
 * the queue to the processing list in one step, so a job is never in neither. Every change to a job runs as one
 * Lua script, so several instances can work and recover jobs at the same time without double handling.
 * A job whose lease runs out stays in the processing list until {@link #recoverExpired} puts it back.
 *
 * Workers poll (there is no blocking read: the Redis client has a short read timeout).
 */
public class RedisJobBackend implements JobBackend {
    private static final String SUBMIT = """
            local fields = {}
            for i = 4, #ARGV do fields[#fields + 1] = ARGV[i] end
            redis.call('HSET', ARGV[1], unpack(fields))
            redis.call('EXPIRE', ARGV[1], ARGV[2])
            redis.call('LPUSH', KEYS[1], ARGV[3])
            return 1
            """;

    private static final String CLAIM = """
            local id = redis.call('RPOPLPUSH', KEYS[1], KEYS[2])
            if not id then return false end
            local k = ARGV[3] .. id
            if redis.call('HGET', k, 'status') ~= 'QUEUED' then
              redis.call('LREM', KEYS[2], 1, id)
              return {'skip', id}
            end
            local lease = tonumber(ARGV[1]) + tonumber(ARGV[2])
            redis.call('HSET', k, 'status', 'RUNNING', 'started', ARGV[1], 'lease', string.format('%d', lease))
            redis.call('HINCRBY', k, 'attempts', 1)
            local all = redis.call('HGETALL', k)
            all[#all + 1] = 'id'
            all[#all + 1] = id
            return all
            """;

    private static final String OWNED = """
            if redis.call('HGET', ARGV[1], 'status') ~= 'RUNNING' then return 0 end
            if tonumber(redis.call('HGET', ARGV[1], 'attempts')) ~= tonumber(ARGV[3]) then return 0 end
            """;

    private static final String COMPLETE = OWNED + """
            redis.call('HSET', ARGV[1], 'status', 'SUCCEEDED', 'finished', ARGV[4], 'result', ARGV[5])
            redis.call('HDEL', ARGV[1], 'lease')
            redis.call('LREM', KEYS[1], 1, ARGV[2])
            redis.call('EXPIRE', ARGV[1], ARGV[6])
            return 1
            """;

    private static final String FAIL = OWNED + """
            redis.call('HSET', ARGV[1], 'status', 'FAILED', 'finished', ARGV[4], 'ecode', ARGV[5], 'emsg', ARGV[6],
                       'estatus', ARGV[7])
            redis.call('HDEL', ARGV[1], 'lease')
            redis.call('LREM', KEYS[1], 1, ARGV[2])
            redis.call('EXPIRE', ARGV[1], ARGV[8])
            return 1
            """;

    private static final String RETRY = OWNED + """
            redis.call('HSET', ARGV[1], 'status', 'QUEUED')
            redis.call('HDEL', ARGV[1], 'lease')
            redis.call('LREM', KEYS[1], 1, ARGV[2])
            redis.call('LPUSH', KEYS[2], ARGV[2])
            return 1
            """;

    private static final String RECOVER = """
            local ids = redis.call('LRANGE', KEYS[1], 0, -1)
            local n = 0
            for _, id in ipairs(ids) do
              local k = ARGV[1] .. id
              if redis.call('HGET', k, 'status') ~= 'RUNNING' then
                redis.call('LREM', KEYS[1], 1, id)
              else
                local lease = tonumber(redis.call('HGET', k, 'lease'))
                if lease and lease < tonumber(ARGV[2]) then
                  redis.call('LREM', KEYS[1], 1, id)
                  if tonumber(redis.call('HGET', k, 'attempts')) >= tonumber(ARGV[3]) then
                    redis.call('HSET', k, 'status', 'FAILED', 'finished', ARGV[2], 'ecode', 'job_lost',
                      'emsg', 'the worker running this job stopped answering and the attempts are used up',
                      'estatus', '502')
                    redis.call('HDEL', k, 'lease')
                    redis.call('EXPIRE', k, ARGV[4])
                  else
                    redis.call('HSET', k, 'status', 'QUEUED')
                    redis.call('HDEL', k, 'lease')
                    redis.call('LPUSH', KEYS[2], id)
                  end
                  n = n + 1
                end
              end
            end
            return n
            """;

    private final RedisClient redis;
    private final long retentionSeconds;
    private final LongSupplier clockMs;
    private final String queue;
    private final String processing;
    private final String prefix;

    public RedisJobBackend(RedisClient redis, long retentionMs) {
        this(redis, retentionMs, System::currentTimeMillis, "mm:");
    }

    /** namespace: prepended to every key, so independent queues (and tests) can share one Redis. */
    public RedisJobBackend(RedisClient redis, long retentionMs, LongSupplier clockMs, String namespace) {
        this.redis = redis;
        this.retentionSeconds = Math.max(1, retentionMs / 1000);
        this.clockMs = clockMs;
        this.queue = namespace + "jobs:queue";
        this.processing = namespace + "jobs:processing";
        this.prefix = namespace + "job:";
    }

    @Override
    public void submit(Job job) {
        List<String> args = new ArrayList<>(List.of("EVAL", SUBMIT, "1", queue, prefix + job.id(),
                Long.toString(retentionSeconds), job.id(),
                "tenant", job.tenant(), "status", "QUEUED", "req", job.request().toJson(),
                "attempts", "0", "created", Long.toString(job.createdAtMs())));
        if (job.traceparent() != null) {
            args.add("tp");
            args.add(job.traceparent());
        }
        redis.command(args.toArray(new String[0]));
    }

    @Override
    public Optional<Job> get(String id) {
        return Optional.ofNullable(read(prefix + id, id));
    }

    @Override
    public Optional<Job> claim(long leaseMs) {
        // jobs that vanished or were already finished are skipped, not reported: look at the next one
        for (int i = 0; i < 20; i++) {
            Object reply = redis.command("EVAL", CLAIM, "2", queue, processing, Long.toString(clockMs.getAsLong()),
                    Long.toString(leaseMs), prefix);
            if (reply == null) {
                return Optional.empty();
            }
            List<?> fields = (List<?>) reply;
            if (fields.size() == 2 && "skip".equals(text(fields.get(0)))) {
                continue;
            }
            Map<String, String> hash = toMap(fields);
            return Optional.of(toJob(hash.get("id"), hash));
        }
        return Optional.empty();
    }

    @Override
    public boolean complete(String id, int attempt, String resultJson) {
        return one(redis.command("EVAL", COMPLETE, "1", processing, prefix + id, id, Integer.toString(attempt),
                Long.toString(clockMs.getAsLong()), resultJson, Long.toString(retentionSeconds)));
    }

    @Override
    public boolean fail(String id, int attempt, String errorCode, String errorMessage, int errorStatus) {
        return one(redis.command("EVAL", FAIL, "1", processing, prefix + id, id, Integer.toString(attempt),
                Long.toString(clockMs.getAsLong()), errorCode, errorMessage == null ? "" : errorMessage,
                Integer.toString(errorStatus), Long.toString(retentionSeconds)));
    }

    @Override
    public boolean retryLater(String id, int attempt) {
        return one(redis.command("EVAL", RETRY, "2", processing, queue, prefix + id, id, Integer.toString(attempt)));
    }

    @Override
    public int recoverExpired(int maxAttempts) {
        Object n = redis.command("EVAL", RECOVER, "2", processing, queue, prefix,
                Long.toString(clockMs.getAsLong()), Integer.toString(maxAttempts), Long.toString(retentionSeconds));
        return n instanceof Long l ? l.intValue() : 0;
    }

    @Override
    public long queued() {
        Object n = redis.command("LLEN", queue);
        return n instanceof Long l ? l : 0;
    }

    @Override
    public long running() {
        Object n = redis.command("LLEN", processing);
        return n instanceof Long l ? l : 0;
    }

    // ---- reading a job ----

    private Job read(String key, String id) {
        Object reply = redis.command("HGETALL", key);
        if (!(reply instanceof List<?> fields) || fields.isEmpty()) {
            return null;
        }
        return toJob(id, toMap(fields));
    }

    private static Map<String, String> toMap(List<?> fields) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < fields.size(); i += 2) {
            m.put(text(fields.get(i)), text(fields.get(i + 1)));
        }
        return m;
    }

    private static String text(Object o) {
        return o == null ? "" : o instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : o.toString();
    }

    private static boolean one(Object reply) {
        return reply instanceof Long l && l == 1L;
    }

    private static long num(Map<String, String> h, String key) {
        String v = h.get(key);
        if (v == null || v.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Job toJob(String id, Map<String, String> h) {
        String result = h.get("result");
        String code = h.get("ecode");
        return new Job(id, h.getOrDefault("tenant", ""), JobStatus.valueOf(h.getOrDefault("status", "QUEUED")),
                JobRequest.fromJson(h.getOrDefault("req", "{\"prompt\":\"\"}")), h.get("tp"),
                (int) num(h, "attempts"), num(h, "created"), num(h, "started"), num(h, "finished"),
                num(h, "lease"), result, code, h.get("emsg"), (int) num(h, "estatus"));
    }
}
