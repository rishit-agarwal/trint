package com.tip.audit.controller;

import com.tip.audit.service.ReconciliationService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes reconciliation. This endpoint is what produces the accuracy figure quoted in the README,
 * so it recomputes on every call rather than serving a cached result -- a stale "100%" is worse
 * than no number at all.
 */
@RestController
public class ReconcileController {

    private final ReconciliationService reconciliation;

    public ReconcileController(ReconciliationService reconciliation) {
        this.reconciliation = reconciliation;
    }

    @GetMapping("/reconcile")
    public Map<String, Object> reconcile() {
        return reconciliation.reconcile();
    }
}
