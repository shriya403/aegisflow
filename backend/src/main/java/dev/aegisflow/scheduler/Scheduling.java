package dev.aegisflow.scheduler;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Pure selection over a bounded snapshot of READY work. The caller serializes reservation. */
public final class Scheduling {
    public static final long STARVATION_MS = 30_000;
    private static final TenantUsage UNMETERED = new TenantUsage(0, 1, 0, Integer.MAX_VALUE);
    private static final Comparator<Candidate> FIFO_ORDER =
            Comparator.comparingLong(Candidate::readyAtMs).thenComparing(Candidate::id);

    private Scheduling() {}

    public enum Policy { FIFO, PRIORITY, CRITICAL_PATH, WEIGHTED_FAIR, RESOURCE_AWARE }

    public record Candidate(String id, String tenant, long readyAtMs, int priority,
                            long durationMs, long criticalPathMs, int cpu, int memoryMb, String capability) {
        public Candidate {
            Objects.requireNonNull(id);
            Objects.requireNonNull(tenant);
            Objects.requireNonNull(capability);
            if (durationMs < 0 || criticalPathMs < 0 || cpu < 1 || memoryMb < 1)
                throw new IllegalArgumentException("Task durations and resource requests must be valid");
        }
    }

    /** Residual resources on the worker issuing the claim. */
    public record Capacity(int slots, int cpu, int memoryMb, Set<String> capabilities) {
        public Capacity {
            if (slots < 0 || cpu < 0 || memoryMb < 0)
                throw new IllegalArgumentException("Available resources cannot be negative");
            capabilities = Set.copyOf(capabilities);
        }
    }

    /** Estimated service reserved over the comparison window, including completed dispatches. */
    public record TenantUsage(long assignedWorkMs, int weight, int active, int quota) {
        public TenantUsage {
            if (assignedWorkMs < 0 || weight < 1 || active < 0 || quota < 0)
                throw new IllegalArgumentException("Invalid tenant usage");
        }
    }

    public static Optional<Candidate> select(Policy policy, List<Candidate> ready, Capacity worker,
                                             Map<String, TenantUsage> usage, long nowMs) {
        if (worker.slots() == 0) return Optional.empty();
        Comparator<Candidate> ranking = switch (policy) {
            case FIFO -> FIFO_ORDER;
            case PRIORITY -> Comparator.comparingInt(Candidate::priority).reversed();
            case CRITICAL_PATH -> Comparator.comparingLong(Candidate::criticalPathMs).reversed();
            case WEIGHTED_FAIR -> Comparator.comparingDouble(task -> {
                var tenant = usage.getOrDefault(task.tenant(), UNMETERED);
                return (double) tenant.assignedWorkMs() / tenant.weight();
            });
            case RESOURCE_AWARE -> Comparator.<Candidate>comparingDouble(task ->
                    (double) task.cpu() / Math.max(1, worker.cpu()) +
                    (double) task.memoryMb() / Math.max(1, worker.memoryMb())).reversed()
                    .thenComparing(Comparator.comparingInt(Candidate::priority).reversed())
                    .thenComparingLong(Candidate::durationMs);
        };
        Comparator<Candidate> normalOrder = ranking.thenComparing(FIFO_ORDER);
        Comparator<Candidate> withAging = (a, b) -> {
            boolean agedA = nowMs - a.readyAtMs() >= STARVATION_MS;
            boolean agedB = nowMs - b.readyAtMs() >= STARVATION_MS;
            if (agedA != agedB) return agedA ? -1 : 1;
            return agedA ? FIFO_ORDER.compare(a, b) : normalOrder.compare(a, b);
        };
        return ready.stream().filter(task -> {
            var tenant = usage.getOrDefault(task.tenant(), UNMETERED);
            return task.readyAtMs() <= nowMs && task.cpu() <= worker.cpu()
                    && task.memoryMb() <= worker.memoryMb() && tenant.active() < tenant.quota()
                    && (worker.capabilities().contains("*") || worker.capabilities().contains(task.capability()));
        }).min(withAging);
    }
}
