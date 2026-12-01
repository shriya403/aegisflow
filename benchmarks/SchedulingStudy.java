import dev.aegisflow.scheduler.Scheduling;
import dev.aegisflow.scheduler.Simulator;
import java.util.*;

/** Standalone experiment driver, compiled against the same scheduler sources as the backend. */
public class SchedulingStudy {
    private static final List<Long> SEEDS = List.of(2L, 3L, 5L, 7L, 11L, 13L, 17L, 19L, 23L, 29L,
            31L, 37L, 41L, 43L, 47L, 53L, 59L, 61L, 67L, 71L);
    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        if (Arrays.asList(args).contains("--selector")) {
            selector();
            return;
        }
        System.out.println("profile,seed,policy,tasks,attempts,makespan_ms,average_completion_ms,p95_wait_ms,"
                + "throughput_tasks_s,slot_utilization,retry_rate,weighted_jain,deadline_violations");
        for (var profile : Simulator.Profile.values()) {
            for (long seed : SEEDS) {
                var c = new Simulator.Config(seed, profile, 72, 3, 3, 6, 2048, 1, 10);
                for (var row : Simulator.compare(c))
                    System.out.printf("%s,%d,%s,%d,%d,%d,%.3f,%d,%.6f,%.6f,%.6f,%.6f,%d%n",
                            profile, seed, row.policy(), row.tasks(), row.attempts(), row.makespanMs(),
                            row.averageCompletionMs(), row.p95WaitMs(), row.throughputPerSecond(), row.utilization(),
                            row.retryRate(), row.fairness(), row.deadlineViolations());
            }
        }
    }

    // Real process time, excluding generation, database transactions and task execution.
    private static void selector() {
        var random = new SplittableRandom(42);
        var ready = new ArrayList<Scheduling.Candidate>();
        for (int i = 0; i < 128; i++) {
            ready.add(new Scheduling.Candidate("job-" + i, "tenant-" + i % 3, random.nextLong(10_000),
                    random.nextInt(20), random.nextLong(1, 2_000), random.nextLong(2_000, 8_000),
                    random.nextInt(1, 5), 128 * random.nextInt(1, 10), "local"));
        }
        var capacity = new Scheduling.Capacity(2, 3, 1024, Set.of("local"));
        var usage = Map.of("tenant-0", new Scheduling.TenantUsage(200, 1, 1, 4),
                "tenant-1", new Scheduling.TenantUsage(210, 2, 2, 4),
                "tenant-2", new Scheduling.TenantUsage(360, 1, 0, 4));
        System.out.println("policy,candidates,iterations,p50_ns,p95_ns,p99_ns,selections_per_second,checksum");
        for (var policy : Scheduling.Policy.values()) {
            long checksum = 0;
            for (int i = 0; i < 5000; i++)
                checksum += Scheduling.select(policy, ready, capacity, usage, 5_000L + i % 5_000)
                        .orElseThrow().id().hashCode();
            long[] ns = new long[20000];
            long start = System.nanoTime();
            for (int i = 0; i < ns.length; i++) {
                long before = System.nanoTime();
                var choice = Scheduling.select(policy, ready, capacity, usage, 5_000L + i % 5_000);
                ns[i] = System.nanoTime() - before;
                checksum += choice.orElseThrow().id().hashCode();
            }
            long elapsed = System.nanoTime() - start;
            Arrays.sort(ns);
            System.out.printf("%s,%d,%d,%d,%d,%d,%.2f,%d%n", policy, ready.size(), ns.length,
                    ns[9999], ns[18999], ns[19799], ns.length * 1e9 / elapsed, checksum);
        }
    }
}
