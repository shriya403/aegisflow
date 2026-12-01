package dev.aegisflow.scheduler;

import org.junit.jupiter.api.Test;
import java.util.*;
import static dev.aegisflow.scheduler.Scheduling.*;
import static org.junit.jupiter.api.Assertions.*;

class SchedulingTest {
    private static final Capacity WORKER = new Capacity(2, 4, 512, Set.of("local"));
    private static Candidate task(String id, String tenant, long queued, int priority, long path, int cpu) {
        return new Candidate(id, tenant, queued, priority, 10, path, cpu, 128, "local");
    }

    @Test void ranksTheSameReadySetByEachPolicy() {
        var queue = List.of(task("first", "a", 0, 0, 20, 1), task("urgent", "a", 1, 10, 10, 1),
                task("upstream", "a", 1, 2, 200, 2), task("tenant", "b", 5, 1, 10, 1),
                task("large", "a", 1, 0, 20, 4));
        var usage = Map.of("a", new TenantUsage(50, 1, 0, 4), "b", new TenantUsage(55, 2, 0, 2));
        var expected = Map.of(Policy.FIFO, "first", Policy.PRIORITY, "urgent", Policy.CRITICAL_PATH, "upstream",
                Policy.WEIGHTED_FAIR, "tenant", Policy.RESOURCE_AWARE, "large");
        expected.forEach((policy, id) ->
                assertEquals(id, select(policy, queue, WORKER, usage, 10).orElseThrow().id()));
    }

    @Test void oldEligibleTasksWinBeforeHighPriorityNewTasks() {
        var queue = List.of(task("old", "a", 1, 0, 1, 1), task("new", "b", 29_999, 10, 200, 4));
        for (var policy : Policy.values())
            assertEquals("old", select(policy, queue, WORKER, Map.of(), 30_001).orElseThrow().id());
    }

    @Test void noPolicyCanDispatchBeyondResourceOrTenantLimits() {
        var queue = List.of(task("cpu", "a", 0, 99, 1, 5), task("quota", "b", 0, 99, 100, 1),
                new Candidate("other", "a", 0, 99, 10, 200, 1, 128, "remote"),
                new Candidate("ram", "a", 0, 99, 10, 200, 1, 1024, "local"),
                task("pending", "a", 1, 99, 20, 1));
        var usage = Map.of("b", new TenantUsage(0, 10, 2, 2));
        for (var policy : Policy.values())
            assertTrue(select(policy, queue, WORKER, usage, 0).isEmpty());
        assertTrue(select(Policy.FIFO, queue, new Capacity(0, 16, 4096, Set.of("*")), Map.of(), 10).isEmpty());
    }

    @Test void tiesIgnoreInputIterationOrderAndWorkersCanAdvertiseWildcard() {
        var a = task("a", "a", 0, 1, 1, 1);
        var b = task("b", "a", 0, 1, 1, 1);
        for (var policy : Policy.values())
            assertEquals(a, select(policy, List.of(b, a), new Capacity(1, 1, 128, Set.of("*")), Map.of(), 0).orElseThrow());
    }
}
