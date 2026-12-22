package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.routing.Router;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Demo and test controls for tail latency and hedging. Needs an admin API key when
 * authentication is on (mesh.auth.enabled=true); open when it is off, so local use only.
 */
@RestController
@RequestMapping("/admin")
public class ChaosController {
    private final Router router;
    private final Gateway gateway;

    public ChaosController(Router router, Gateway gateway) {
        this.router = router;
        this.gateway = gateway;
    }

    /** Make a mock provider slow for a share of its calls: rate=0.05&ms=800 means 5% take 800 ms. */
    @PostMapping("/providers/{name}/slow")
    public Map<String, Object> slow(@PathVariable("name") String name,
                                    @RequestParam("rate") double rate,
                                    @RequestParam("ms") long ms) {
        if (rate < 0.0 || rate > 1.0 || ms < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "rate must be 0..1 and ms must be >= 0");
        }
        MockProvider mock = mock(name);
        mock.setSlowTail(rate, ms);
        return Map.of("provider", name, "slowRate", mock.slowRate(), "slowMs", mock.slowMs());
    }

    /**
     * Controls for streamed answers from a mock provider: cutAfter=3 makes its streams fail after 3
     * pieces (-1 turns that off), chunkDelayMs is the pause between pieces.
     */
    @PostMapping("/providers/{name}/stream")
    public Map<String, Object> stream(@PathVariable("name") String name,
                                      @RequestParam(value = "cutAfter", defaultValue = "-1") int cutAfter,
                                      @RequestParam(value = "chunkDelayMs", defaultValue = "15") long chunkDelayMs) {
        if (chunkDelayMs < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "chunkDelayMs must be >= 0");
        }
        MockProvider mock = mock(name);
        mock.setCutStreamAfter(cutAfter);
        mock.setChunkDelayMs(chunkDelayMs);
        return Map.of("provider", name, "cutAfter", mock.cutStreamAfter(), "chunkDelayMs", mock.chunkDelayMs());
    }

    /**
     * Gives a mock provider a limited capacity: capacity=10 means 10 concurrent calls run at full speed and
     * more than that slow everything down proportionally (0 = unlimited). Used to demonstrate overload and
     * adaptive concurrency limits.
     */
    @PostMapping("/providers/{name}/capacity")
    public Map<String, Object> capacity(@PathVariable("name") String name, @RequestParam("value") int value) {
        if (value < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "value must be >= 0");
        }
        MockProvider mock = mock(name);
        mock.setCapacity(value);
        return Map.of("provider", name, "capacity", mock.capacity());
    }

    private MockProvider mock(String name) {
        return router.providers().stream()
                .filter(p -> p.name().equals(name) && p instanceof MockProvider)
                .map(p -> (MockProvider) p)
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no mock provider named " + name));
    }

    /** Set the hedge delay in ms; 0 turns hedging off. */
    @PostMapping("/hedge")
    public Map<String, Object> hedge(@RequestParam("delayMs") long delayMs) {
        if (delayMs < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "delayMs must be >= 0");
        }
        gateway.setHedgeDelayMs(delayMs);
        return Map.of("hedgeDelayMs", gateway.hedgeDelayMs());
    }
}
