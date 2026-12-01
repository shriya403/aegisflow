# Historical execution intelligence

The insights query reads a single PostgreSQL snapshot for the authenticated tenant. It selects up to the newest 200 runs created in the last seven days. It returns the observation timestamp and sample size so the UI can distinguish a new workspace from a quiet queue. No history crosses the tenant boundary. All calculations use persisted execution, task and attempt records.

## Queue and failure signals

Ready depth counts eligible worker tasks in running workflows. Queue p95 and oldest wait measure how long open tasks have been ready **at the instant of observation**. Current queue ages can overrepresent slow items. Empty queues yield null wait times. Approval gates and retry backoff have separate counts.

Completed attempts include cancellations. Failure frequency excludes successes and cancellations, and its rate uses only non-cancelled finished attempts as the denominator. With zero eligible observations the rate is null. Failure categories use the outcome recorded by the control plane. Extra attempts have an attempt number greater than one. Retry cost sums elapsed slot-milliseconds for those finished extra attempts, including an eventual successful retry. Worker disconnection can leave a lease outstanding, so wall time to recorded expiry can exceed CPU time actually consumed.

## Duration and completion estimates

Per-handler samples come from successful finished attempts. The API returns their median, p95 and mean signed deviation from the task's declared duration. Completion calibration compares each succeeded run's observed start-to-finish time with its original longest declared dependency path. Positive overrun can reflect queueing, concurrency, retries, human decisions or inaccurate estimates. It does not identify the cause by itself.

For up to 20 active sampled runs, the estimator evaluates the immutable DAG in reverse topological order. It substitutes the tenant median for a handler when at least five successful observations exist. Smaller samples fall back to each node's declaration. Terminal tasks contribute zero. An active attempt contributes the positive remainder of estimated duration minus elapsed attempt time. Retry backoff and scheduled release add their observed outstanding delays. The maximum outstanding path produces a critical node and estimated completion time. Results include the current status and gate flag.

Paused runs and runs with unresolved approvals return null completion estimates because human wait time is unknown. Conditional edges remain feasible until the engine settles them. Median substitution pools work of the same type even when individual nodes have different sizes. A worker that runs longer than the median may show no predicted handling time left. Resource contention, new arrivals and future failures can delay completion. The estimate is suitable for investigation and demo comparisons and has no calibrated prediction interval.

## Recommendations

A currently eligible p95 wait of at least five seconds triggers a capacity and tenant quota review. Outstanding ready approvals trigger a gate review. Observed failed attempts lead to the failure-category view. With five or more successful samples, the handler whose average elapsed duration exceeds its declaration by the most receives a recalibration suggestion when the gap exceeds 500 ms. Recommendations include their triggering evidence and never change the scheduling policy or task configuration automatically.

The seven-day and 200-run limits, five-sample threshold, and recommendation thresholds are explicit design choices. The checkpoint ER data supports within-workspace operational context and synthetic-workload research. It cannot establish causal effects or provide long-term population trends.
