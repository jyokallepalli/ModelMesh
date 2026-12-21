package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Demo and test controls. Needs an admin API key when authentication is on
 * (mesh.auth.enabled=true). With authentication off it is open: local use only.
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    public record ProviderStatus(String provider, String circuit, double latencyEwmaMs,
                                 Double mockFailureRate) {}

    private final Router router;
    private final CircuitBreakers breakers;

    public AdminController(Router router, CircuitBreakers breakers) {
        this.router = router;
        this.breakers = breakers;
    }

    /** Take a mock provider "down" (value=1.0) or bring it back (value=0.0). */
    @PostMapping("/providers/{name}/failure-rate")
    public ProviderStatus setFailureRate(@PathVariable("name") String name,
                                         @RequestParam("value") double value) {
        if (value < 0.0 || value > 1.0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "value must be between 0 and 1");
        }
        MockProvider mock = router.providers().stream()
                .filter(p -> p.name().equals(name) && p instanceof MockProvider)
                .map(p -> (MockProvider) p)
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "no mock provider named " + name));
        mock.setFailureRate(value);
        return statusOf(mock);
    }

    @GetMapping("/status")
    public List<ProviderStatus> status() {
        return router.providers().stream().map(this::statusOf).toList();
    }

    private ProviderStatus statusOf(Provider provider) {
        Double failureRate = provider instanceof MockProvider mock ? mock.failureRate() : null;
        return new ProviderStatus(provider.name(), breakers.stateOf(provider.name()).name(),
                router.latencyEwma(provider.name()), failureRate);
    }
}
