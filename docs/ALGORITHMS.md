# Graph analysis and scheduling

## Workflow graph

Each immutable workflow version carries node identifiers, durations and directed edges. Graph analysis builds successor adjacency lists and indegree counters. Depth-first search keeps both a visited set and the ordered active recursion path. An edge back to the active path returns a concrete cycle, including the repeated terminal identifier. Disconnected components are visited independently. The input cap of 128 nodes bounds recursion depth.

Kahn's algorithm places zero-indegree vertices in a deque. Each pass consumes exactly the current deque size, so vertices released during a pass enter the next parallel layer. The concatenation of layers is a valid topological ordering. A separate breadth-first traversal returns descendants reachable from a specified node.

In reverse topological order, the remaining critical duration at node `v` is its own estimated duration plus the maximum remaining duration at a successor. Sinks contribute only their own duration. Following maximizing successors from the highest-valued vertex recovers one critical path. This is a dependency lower bound under unlimited capacity and the estimated durations. Conditional branches, approval time, retries, worker queues and actual handler durations can change elapsed wall time.

For V vertices and E edges, construction, validation, layering, reachability and critical-path analysis each take O(V + E) expected time with hash maps and sets. The adjacency representation takes O(V + E) space. Task state and lease ownership belong to the execution engine. Graph validation runs before storing a new definition.

## Selecting work

`Scheduling.select` accepts an ordered or unordered bounded candidate snapshot, a worker's residual slots, cores, memory and capabilities, a tenant usage snapshot, and the current time in milliseconds. A task qualifies when its ready time has passed, its resource vector fits, the worker accepts its handler and the tenant has capacity under its quota. A zero-slot worker admits no work. The claim transaction must recheck state and reserve resources atomically.

| Policy | First ranking criterion | Intended use |
| --- | --- | --- |
| FIFO | Earliest ready time | Arrival-ordered baseline |
| Priority | Largest declared priority | User-specified urgency |
| Critical path | Largest remaining critical duration | Advance work constraining graph completion |
| Weighted fair | Smallest assigned estimated service divided by tenant weight | Allocate a larger service share to higher-weight tenants |
| Resource aware | Largest sum of requested CPU and memory fractions of this worker's remaining capacity | Fill scarce capacity in a heterogeneous fleet |

Resource-aware ties prefer higher priority, then shorter expected duration. All policies break residual ties by ready time and task identifier. Once an eligible task has waited 30 seconds, aged tasks precede younger work and are ordered by ready time. A task still needs a feasible worker, spare tenant quota and admission to the candidate snapshot. This aging rule alone gives no wall-clock latency bound.

The policy makes one pass over Q candidates in O(Q) time and O(1) extra selection space, excluding the input snapshot. Worker fit changes from one claim to the next, so a single global priority queue would not directly encode eligibility. The simulated clock uses a min-heap for completion events, costing O(log A) per event for A active tasks.

## Simulation cost and bounds

The simulator caps requests at 192 tasks, 16 workers, 8 slots per worker and 5 policies. It stores adjacency lists, reverse critical durations, dependency counters, ready times and an event timeline. Its generated DAGs have at most two attempts per task. With N attempts, E edges, W workers and Q maximum ready tasks, each event epoch takes at most O((W + successful dispatches) × Q) for candidate selection plus event-heap operations. Across the run this is O(E + N × (W + 1) × Q + N log N), excluding the output's copied predecessor lists. Input and recorded results use O(V + E + N) space for these bounded retry profiles.

The simulation releases successor indegrees only after successful completion. At a timestamp, all completions release resources before workers choose further tasks. Retry delays are future events. The model advances to the next completion or retry release without sleeping. A recorded dispatch includes the decision criterion, queue eligibility time, predecessors, resource request, critical duration, attempt and worker.
