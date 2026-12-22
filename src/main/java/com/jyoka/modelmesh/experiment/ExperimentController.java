package com.jyoka.modelmesh.experiment;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Change the canary and the shadow while the gateway runs. Needs an admin key when authentication is on.
 * Like the other admin endpoints this changes the instance you call; set the properties for a whole cluster.
 */
@RestController
@RequestMapping("/admin/experiments")
public class ExperimentController {
    private final Experiments experiments;

    public ExperimentController(Experiments experiments) {
        this.experiments = experiments;
    }

    @GetMapping
    public Map<String, Object> show() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("canary", describe(experiments.canary()));
        m.put("shadow", describe(experiments.shadow()));
        return m;
    }

    /** percent=0 turns the canary off. */
    @PostMapping("/canary")
    public Map<String, Object> canary(@RequestParam("provider") String provider, @RequestParam("percent") double percent) {
        try {
            experiments.setCanary(provider, percent);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        return show();
    }

    /** percent=0 turns the shadow off. */
    @PostMapping("/shadow")
    public Map<String, Object> shadow(@RequestParam("provider") String provider, @RequestParam("percent") double percent) {
        try {
            experiments.setShadow(provider, percent);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        return show();
    }

    private static Map<String, Object> describe(Experiments.Setting s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("active", s.active());
        if (s.active()) {
            m.put("provider", s.provider());
            m.put("percent", s.percent());
        }
        return m;
    }
}
