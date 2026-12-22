package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.provider.ProviderProfile;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.routing.Router;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * GET  /admin/providers                       every provider with its policy, state and load
 * POST /admin/providers/{name}/enabled?value=false   switch a provider off (or back on) without a restart
 *
 * Switching a provider off only stops new requests being routed to it: calls already in flight finish.
 * Like all of /admin, this needs an admin key when authentication is on.
 */
@RestController
@RequestMapping("/admin")
public class PolicyController {
    private final Router router;
    private final CircuitBreakers breakers;
    private final Gateway gateway;

    public PolicyController(Router router, CircuitBreakers breakers, Gateway gateway) {
        this.router = router;
        this.breakers = breakers;
        this.gateway = gateway;
    }

    @GetMapping("/providers")
    public Map<String, Object> providers() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Provider provider : router.providers()) {
            ProviderProfile profile = provider.profile();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", provider.name());
            entry.put("model", provider.model());
            entry.put("enabled", router.isEnabled(provider.name()));
            entry.put("circuit", breakers.stateOf(provider.name()).name());
            entry.put("inFlight", gateway.inFlight(provider.name()));
            entry.put("capabilities", profile.capabilities());
            entry.put("maxInputTokens", profile.maxInputTokens());
            entry.put("inputUsdPerMtok", profile.inputUsdPerMtok());
            entry.put("outputUsdPerMtok", profile.outputUsdPerMtok());
            entry.put("priority", profile.priority());
            entry.put("tenants", profile.tenants());
            entry.put("maxConcurrent", profile.maxConcurrent());
            var limiter = gateway.adaptiveLimiter(provider.name());
            entry.put("adaptiveLimit", limiter == null ? null : Math.round(limiter.limit() * 10) / 10.0);
            entry.put("shed", limiter == null ? null : limiter.rejected());
            entry.put("baselineMs", limiter == null || limiter.baselineMs() < 0 ? null : limiter.baselineMs());
            list.add(entry);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("providers", list);
        out.put("assumedOutputTokens", router.assumedOutputTokens());
        return out;
    }

    @PostMapping("/providers/{name}/enabled")
    public Map<String, Object> setEnabled(@PathVariable("name") String name,
                                          @RequestParam(value = "value", defaultValue = "true") boolean value) {
        if (!router.setEnabled(name, value)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no provider named " + name);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", name);
        out.put("enabled", value);
        return out;
    }
}
