package io.github.papilion.musedive.phone;

import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Test;

/**
 * Plan time caps. The registered node timeout is 120 s; v0.3.8 hit it
 * (node_invoke_timeout, gadget then offline) because the plan limit was
 * 110 s and a step could overshoot inside blocking calls. The caps must
 * leave the watchdog (limit + 5 s) and the final settle inside 120 s.
 */
public class PlanExecutorTests {

    @Test
    public void planCapLeavesWatchdogMarginInsideNodeTimeout() {
        assertTrue(PlanExecutor.DEFAULT_LIMIT_MS + 5000 + 5000 < 120_000);
        assertTrue(PlanExecutor.STEP_LIMIT_MS < PlanExecutor.DEFAULT_LIMIT_MS);
        assertTrue(PlanExecutor.STEP_LIMIT_MS >= PlanExecutor.SEE_TIMEOUT_MS);
    }

    @Test
    public void diagnosticsAlwaysAnswer() {
        Map<String, Object> d = PlanExecutor.diagnostics();
        assertTrue(d.containsKey("running"));
        assertTrue(d.containsKey("phase"));
    }
}
