package com.jyoka.modelmesh.budget;

import com.jyoka.modelmesh.security.Caller;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** GET /v1/usage: what the calling tenant has spent in the current budget window. */
@RestController
@RequestMapping("/v1/usage")
public class UsageController {
    private final BudgetService budget;

    public UsageController(BudgetService budget) {
        this.budget = budget;
    }

    @GetMapping
    public Map<String, Object> usage(@RequestAttribute(name = Caller.ATTRIBUTE, required = false) Caller caller) {
        return budget.usage(caller == null ? null : caller.tenant()).toMap();
    }
}
