package com.tip.ledger.controller;

import com.tip.ledger.outbox.OutboxRelay;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test-only control over the outbox relay, for chaos experiment CE-07.
 *
 * <p>Guarded by a profile so it cannot be reached in a normal deployment. Pausing the relay is a
 * deliberately destructive act — it is how the dual-write failure is made visible on a dashboard,
 * as pending rows climb while commits continue — and an endpoint that does that should not exist
 * unless someone explicitly asked for it.
 */
@RestController
@RequestMapping("/control/relay")
@Profile("chaos")
public class RelayControlController {

    private final OutboxRelay relay;

    public RelayControlController(OutboxRelay relay) {
        this.relay = relay;
    }

    @PostMapping("/pause")
    public Map<String, Object> pause() {
        relay.pause();
        return Map.of("enabled", relay.isEnabled(), "pendingRows", relay.pendingRows());
    }

    @PostMapping("/resume")
    public Map<String, Object> resume() {
        relay.resume();
        return Map.of("enabled", relay.isEnabled(), "pendingRows", relay.pendingRows());
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return Map.of("enabled", relay.isEnabled(), "pendingRows", relay.pendingRows());
    }
}
