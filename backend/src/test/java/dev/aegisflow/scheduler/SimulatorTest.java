package dev.aegisflow.scheduler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.util.*;
import static dev.aegisflow.scheduler.Simulator.*;
import static org.junit.jupiter.api.Assertions.*;

class SimulatorTest {
    @Test void seededExperimentsAreRepeatableAndRejectExcessiveRequests() {
        assertEquals(compare(Config.defaults()), compare(Config.defaults()));
        assertThrows(IllegalArgumentException.class, () -> new Config(0, Profile.WIDE, 193, 1, 1, 1, 64, 1, 1));
    }

    @ParameterizedTest @EnumSource(Profile.class)
    void everyGraphFinishesWithinResourceAndDependencyConstraints(Profile profile) {
        var c = new Config(91, profile, 39, 3, 2, 4, 1024, 1, 10);
        var results = compare(c);
        assertEquals(5, results.size());
        var baseline = completed(results.getFirst());
        for (var run : results) {
            var rows = run.timeline();
            var successful = completed(run);
            assertEquals(39, successful.size());
            assertEquals(rows.size(), run.attempts());
            for (var task : rows) {
                var reference = baseline.get(task.task());
                assertEquals(reference.dependencies(), task.dependencies());
                assertEquals(reference.endMs() - reference.startMs(), task.endMs() - task.startMs());
                var running = rows.stream().filter(s -> s.startMs() <= task.startMs() && s.endMs() > task.startMs()).toList();
                var local = running.stream().filter(s -> s.worker() == task.worker()).toList();
                assertTrue(running.stream().filter(s -> s.tenant().equals(task.tenant())).count() <= 5);
                assertTrue(local.size() <= 2);
                assertTrue(local.stream().mapToInt(Slice::cpu).sum() <= (task.worker() == 2 ? 3 : 4));
                assertTrue(local.stream().mapToInt(Slice::memoryMb).sum() <= (task.worker() == 2 ? 768 : 1024));
                for (String dep : task.dependencies())
                    assertTrue(successful.get(dep).endMs() <= task.readyAtMs());
                long suffix = successful.values().stream().filter(s -> s.dependencies().contains(task.task()))
                        .mapToLong(Slice::criticalPathMs).max().orElse(0);
                assertEquals(task.endMs() - task.startMs() + suffix, task.criticalPathMs());
            }
            assertTrue(run.fairness() >= 1.0 / 3 && run.fairness() <= 1 + 1e-12);
            assertTrue(run.utilization() > 0 && run.utilization() <= 1);
            assertEquals(39, run.waitsMs().size());
            assertTrue(run.deadlineViolations() >= 0 && run.deadlineViolations() <= 3);
            assertEquals(run.waitsMs().get(37).longValue(), run.p95WaitMs());
            if (profile == Profile.FAILURE) {
                assertTrue(run.retryRate() > 0);
                rows.stream().filter(s -> s.outcome().equals("RETRY")).forEach(first -> {
                    var second = successful.get(first.task());
                    assertEquals(2, second.attempt());
                    assertTrue(second.readyAtMs() >= first.endMs() + 250);
                });
            } else assertEquals(0, run.retryRate());
        }
    }

    @Test void trivialCapacityBoundsStillAllowProgress() {
        var c = new Config(0, Profile.FAILURE, 6, 1, 1, 1, 64, 10, 1);
        for (var run : compare(c)) assertEquals(6, completed(run).size());
    }

    private static Map<String, Slice> completed(Result result) {
        var completed = new HashMap<String, Slice>();
        result.timeline().stream().filter(s -> s.outcome().equals("SUCCEEDED"))
                .forEach(s -> assertNull(completed.put(s.task(), s)));
        return completed;
    }
}
