package com.jyoka.modelmesh.jobs;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.security.Caller;
import jakarta.validation.Valid;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.context.annotation.Conditional;
import org.springframework.web.bind.annotation.RestController;

/**
 * Asynchronous chat. POST /v1/jobs takes the same body and headers as /v1/chat, answers 202 at once with a job id,
 * and a worker runs the request later. GET /v1/jobs/{id} shows its state: queued, running, succeeded (with the
 * same answer /v1/chat would have given) or failed (with the error code and status /v1/chat would have given).
 * Send Idempotency-Key to make a retry of the POST safe: it returns the same job id and queues nothing new.
 */
@RestController
@Conditional(JobsEnabledCondition.class)
@RequestMapping("/v1/jobs")
public class JobController {
    private final JobService jobs;

    public JobController(JobService jobs) {
        this.jobs = jobs;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> submit(
            @Valid @RequestBody ChatRequest request,
            @RequestHeader(value = "X-Route-By", required = false) String routeBy,
            @RequestHeader(value = "Cache-Control", required = false) String cacheControl,
            @RequestHeader(value = "X-Require", required = false) String require,
            @RequestHeader(value = "X-Max-Cost-Usd", required = false) String maxCostUsd,
            @RequestHeader(value = "X-Timeout-Ms", required = false) String timeoutMs,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestAttribute(name = Caller.ATTRIBUTE, required = false) Caller caller) {
        boolean bypassCache = cacheControl != null && cacheControl.toLowerCase(Locale.ROOT).contains("no-cache");
        String tenant = caller == null ? null : caller.tenant();
        JobRequest job = new JobRequest(request.prompt(), request.clientId(), blankToNull(routeBy),
                blankToNull(require), blankToNull(maxCostUsd), blankToNull(timeoutMs), bypassCache);
        JobService.Submitted submitted = jobs.submit(job, tenant, idempotencyKey);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", submitted.id());
        body.put("status", "queued");
        ResponseEntity.BodyBuilder response = ResponseEntity.accepted().header("Location", "/v1/jobs/" + submitted.id());
        if (submitted.replay()) {
            response = response.header("Idempotent-Replay", "true");
        }
        return response.body(body);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable("id") String id,
                                   @RequestAttribute(name = Caller.ATTRIBUTE, required = false) Caller caller) {
        return JobService.view(jobs.get(caller == null ? null : caller.tenant(), id));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
