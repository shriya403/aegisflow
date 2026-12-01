package dev.aegisflow.scheduler;

import java.util.*;
import static dev.aegisflow.scheduler.Scheduling.*;

/** Finite discrete-event model. Every policy receives the same generated DAGs. */
public final class Simulator {
    private static final List<String> TENANTS = List.of("atlas", "boreal", "cirrus");
    private static final int[] WEIGHTS = {1, 2, 1};
    private static final String CAPABILITY = "local";

    private Simulator() {}
    public enum Profile { BALANCED, DEEP, WIDE, MIXED_TENANT, FAILURE }

    public record Config(long seed, Profile profile, int tasks, int workers, int slotsPerWorker,
                         int cpuPerWorker, int memoryPerWorkerMb, int durationScale, int priorityRange) {
        public Config {
            if (profile == null || tasks < 6 || tasks > 192 || workers < 1 || workers > 16
                    || slotsPerWorker < 1 || slotsPerWorker > 8 || cpuPerWorker < 1 || cpuPerWorker > 64
                    || memoryPerWorkerMb < 64 || memoryPerWorkerMb > 65536
                    || durationScale < 1 || durationScale > 10 || priorityRange < 1 || priorityRange > 100)
                throw new IllegalArgumentException("Simulation limits: 6–192 tasks, 1–16 workers, 1–8 slots, "
                        + "1–64 CPU, 64–65536 MiB, duration scale 1–10, priority range 1–100");
        }
        public static Config defaults() { return new Config(42, Profile.BALANCED, 48, 3, 3, 6, 2048, 1, 10); }
    }

    public record Slice(String task, String tenant, int worker, int attempt, long startMs,
                        long endMs, String outcome, long criticalPathMs, int priority, int cpu,
                        int memoryMb, List<String> dependencies, long readyAtMs, String decision) {}

    public record Result(Policy policy, int tasks, int attempts, long makespanMs, double averageCompletionMs,
                         long p95WaitMs, double throughputPerSecond, double utilization, double retryRate,
                         double fairness, int deadlineViolations, List<Slice> timeline, List<Long> waitsMs) {}

    private record Task(String id, int tenant, int priority, long duration, int cpu, int memory, boolean fails) {}
    private record Workload(List<Task> tasks, List<List<Integer>> children, int[] prerequisites,
                            long[] criticalPath, long[] deadlines) {}
    private record Finish(long time, int task, int worker) {}
    private static class Worker {
        int cpu, memory, slots;
        Worker(int cpu, int memory, int slots) { this.cpu = cpu; this.memory = memory; this.slots = slots; }
    }

    public static List<Result> compare(Config config) {
        var graph = generate(config);
        return Arrays.stream(Policy.values()).map(policy -> run(config, graph, policy)).toList();
    }

    private static Workload generate(Config config) {
        var random = new SplittableRandom(config.seed());
        var tasks = new ArrayList<Task>();
        var children = new ArrayList<List<Integer>>();
        var byTenant = new ArrayList<List<Integer>>();
        for (int t = 0; t < TENANTS.size(); t++) byTenant.add(new ArrayList<>());
        int[] mix = {0, 1, 2, 0, 1, 0};
        for (int i = 0; i < config.tasks(); i++) {
            int t = config.profile() == Profile.MIXED_TENANT ? mix[i % mix.length] : i % 3;
            byTenant.get(t).add(i);
            long duration = config.durationScale() * random.nextLong(120, 1_801);
            int cpu = random.nextInt(1, Math.min(4, config.cpuPerWorker()) + 1);
            int mem = 64 * random.nextInt(1, Math.min(16, config.memoryPerWorkerMb() / 64) + 1);
            int priority = random.nextInt(config.priorityRange());
            boolean fails = config.profile() == Profile.FAILURE && (i == 0 || random.nextInt(8) == 0);
            tasks.add(new Task(String.format(Locale.ROOT, "task-%03d", i), t, priority, duration, cpu, mem, fails));
            children.add(new ArrayList<>());
        }
        int[] prerequisites = new int[tasks.size()];
        for (var ids : byTenant) {
            var previous = List.of(ids.getFirst());
            int at = 1;
            while (at < ids.size()) {
                int remaining = ids.size() - at;
                int width = switch (config.profile()) {
                    case DEEP -> 1;
                    case WIDE -> Math.max(1, remaining - 1);
                    default -> Math.max(1, Math.min(random.nextInt(2, 5), remaining - 1));
                };
                var layer = ids.subList(at, at + width);
                for (int child : layer) for (int parent : previous) {
                    children.get(parent).add(child);
                    prerequisites[child]++;
                }
                previous = layer;
                at += width;
            }
        }
        long[] path = new long[tasks.size()];
        for (int i = tasks.size() - 1; i >= 0; i--) {
            long downstream = 0;
            for (int child : children.get(i)) downstream = Math.max(downstream, path[child]);
            path[i] = tasks.get(i).duration() + downstream;
        }
        long[] deadlines = byTenant.stream().mapToLong(ids -> 2L * path[ids.getFirst()]).toArray();
        return new Workload(List.copyOf(tasks), children, prerequisites, path, deadlines);
    }

    private static Result run(Config config, Workload graph, Policy policy) {
        int size = graph.tasks().size();
        var workers = new ArrayList<Worker>();
        for (int i = 0; i < config.workers(); i++) {
            // Worker zero always fits the largest request. Alternate workers have less headroom.
            int cpu = i % 2 == 0 ? config.cpuPerWorker() : Math.max(1, config.cpuPerWorker() * 3 / 4);
            int memory = i % 2 == 0 ? config.memoryPerWorkerMb() : Math.max(64, config.memoryPerWorkerMb() * 3 / 4);
            workers.add(new Worker(cpu, memory, config.slotsPerWorker()));
        }
        var finishes = new PriorityQueue<>(Comparator.comparingLong(Finish::time).thenComparingInt(Finish::task));
        var ready = new LinkedHashMap<Integer, Long>();
        var indices = new HashMap<String, Integer>();
        var dependencies = new ArrayList<List<String>>();
        for (int i = 0; i < size; i++) dependencies.add(new ArrayList<>());
        for (int i = 0; i < size; i++)
            for (int child : graph.children().get(i)) dependencies.get(child).add(graph.tasks().get(i).id());
        int[] pending = graph.prerequisites().clone();
        for (int i = 0; i < size; i++) {
            indices.put(graph.tasks().get(i).id(), i);
            if (pending[i] == 0) ready.put(i, 0L);
        }
        int[] active = new int[3], attempts = new int[size];
        long[] assigned = new long[3], tenantEnd = new long[3], waits = new long[size];
        int quota = Math.max(1, (int) Math.ceil(config.workers() * config.slotsPerWorker() * .8));
        var timeline = new ArrayList<Slice>();
        long now = 0, busyMs = 0;
        int completed = 0;
        while (completed < size) {
            while (!finishes.isEmpty() && finishes.peek().time() == now) {
                var done = finishes.remove();
                int id = done.task();
                var task = graph.tasks().get(id);
                var worker = workers.get(done.worker());
                worker.cpu += task.cpu();
                worker.memory += task.memory();
                worker.slots++;
                active[task.tenant()]--;
                if (task.fails() && attempts[id] == 1) {
                    ready.put(id, now + 250);
                } else {
                    completed++;
                    tenantEnd[task.tenant()] = now;
                    for (int child : graph.children().get(id))
                        if (--pending[child] == 0) ready.put(child, now);
                }
            }
            if (completed == size) break;
            var candidates = new ArrayList<Candidate>(ready.size());
            for (var entry : ready.entrySet()) {
                int id = entry.getKey();
                var task = graph.tasks().get(id);
                candidates.add(new Candidate(task.id(), TENANTS.get(task.tenant()), entry.getValue(), task.priority(),
                        task.duration(), graph.criticalPath()[id], task.cpu(), task.memory(), CAPABILITY));
            }
            var usage = new HashMap<String, TenantUsage>();
            for (int t = 0; t < 3; t++) usage.put(TENANTS.get(t), new TenantUsage(assigned[t], WEIGHTS[t], active[t], quota));
            for (int w = 0; w < workers.size(); w++) {
                var worker = workers.get(w);
                while (worker.slots > 0 && !candidates.isEmpty()) {
                    var capacity = new Capacity(worker.slots, worker.cpu, worker.memory, Set.of(CAPABILITY));
                    var chosen = Scheduling.select(policy, candidates, capacity, usage, now);
                    if (chosen.isEmpty()) break;
                    var candidate = chosen.get();
                    candidates.remove(candidate);
                    int id = indices.get(candidate.id());
                    int t = graph.tasks().get(id).tenant();
                    long eligibleAt = ready.remove(id);
                    String decision = explain(policy, candidate, usage.get(candidate.tenant()), capacity, now);
                    waits[id] += now - eligibleAt;
                    attempts[id]++;
                    worker.cpu -= candidate.cpu();
                    worker.memory -= candidate.memoryMb();
                    worker.slots--;
                    assigned[t] += candidate.durationMs();
                    active[t]++;
                    usage.put(candidate.tenant(), new TenantUsage(assigned[t], WEIGHTS[t], active[t], quota));
                    long end = now + candidate.durationMs();
                    finishes.add(new Finish(end, id, w));
                    busyMs += candidate.durationMs();
                    boolean failed = graph.tasks().get(id).fails() && attempts[id] == 1;
                    timeline.add(new Slice(candidate.id(), candidate.tenant(), w + 1, attempts[id], now, end,
                            failed ? "RETRY" : "SUCCEEDED", candidate.criticalPathMs(), candidate.priority(),
                            candidate.cpu(), candidate.memoryMb(), List.copyOf(dependencies.get(id)), eligibleAt, decision));
                }
            }
            long next = finishes.isEmpty() ? Long.MAX_VALUE : finishes.peek().time();
            for (long time : ready.values()) if (time > now) next = Math.min(next, time);
            if (next == Long.MAX_VALUE) throw new IllegalStateException("No feasible task or future event");
            now = next;
        }
        var orderedWaits = Arrays.stream(waits).sorted().boxed().toList();
        long p95 = orderedWaits.get((int) Math.ceil(.95 * size) - 1);
        int violations = 0;
        for (int i = 0; i < 3; i++) if (tenantEnd[i] > graph.deadlines()[i]) violations++;
        return new Result(policy, size, timeline.size(), now, Arrays.stream(tenantEnd).average().orElseThrow(), p95,
                size * 1000.0 / now, (double) busyMs / (now * config.workers() * config.slotsPerWorker()),
                (double) (timeline.size() - size) / timeline.size(), fairness(timeline, now), violations,
                List.copyOf(timeline), orderedWaits);
    }

    private static String explain(Policy policy, Candidate task, TenantUsage tenant, Capacity worker, long now) {
        if (now - task.readyAtMs() >= STARVATION_MS) return "Aged task, admitted in FIFO order";
        return switch (policy) {
            case FIFO -> "First eligible at " + task.readyAtMs() + " ms";
            case PRIORITY -> "Task priority " + task.priority();
            case CRITICAL_PATH -> "Remaining critical path " + task.criticalPathMs() + " ms";
            case WEIGHTED_FAIR -> "Previously assigned " + tenant.assignedWorkMs() + " ms at weight " + tenant.weight();
            case RESOURCE_AWARE -> "Fits " + task.cpu() + "/" + worker.cpu() + " CPU and "
                    + task.memoryMb() + "/" + worker.memoryMb() + " MiB available";
        };
    }

    private static double fairness(List<Slice> timeline, long makespan) {
        double[] service = new double[TENANTS.size()];
        for (var slice : timeline) {
            int t = TENANTS.indexOf(slice.tenant());
            double ms = Math.max(0, Math.min(slice.endMs(), makespan / 2.0) - slice.startMs());
            service[t] += ms / WEIGHTS[t];
        }
        double sum = Arrays.stream(service).sum();
        double squares = Arrays.stream(service).map(x -> x * x).sum();
        return sum * sum / (service.length * squares);
    }
}
