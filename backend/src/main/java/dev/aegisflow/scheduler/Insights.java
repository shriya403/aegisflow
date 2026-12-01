package dev.aegisflow.scheduler;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.aegisflow.persistence.Db;
import dev.aegisflow.workflow.Graph;
import java.time.Instant;
import java.util.*;

/** Read-only tenant analysis. All aggregates and active definitions come from one PostgreSQL snapshot. */
public final class Insights {
    private Insights() {}

    private record Duration(String type, int samples, double medianMs, double p95Ms, double meanDeviationMs) {}
    private record State(String node, String status, long elapsedMs, long backoffMs) {}
    private record Run(UUID id, String workflow, String status, long delayMs,
                       Graph.Definition definition, List<State> tasks) {}
    public record Estimate(UUID runId, String workflow, Long estimatedRemainingMs, Instant estimatedCompletionAt,
                           String criticalNode, boolean awaitingApproval, String status) {}
    public record Recommendation(String title, String reason) {}

    private static final String QUERY = """
        with recent as materialized (
          select id,workflow_id,version,status,started_at,ended_at,scheduled_at
          from workflow_executions where tenant_id=? and created_at>=now()-interval '7 days'
          order by created_at desc,id desc limit 200
        ), tasks as materialized (
          select t.*,r.status as run_status from recent r join task_executions t on t.run_id=r.id
        ), history as materialized (
          select t.type,t.duration_ms,a.attempt,a.outcome,
            greatest(0,extract(epoch from (a.ended_at-a.started_at))*1000)::double precision as elapsed
          from recent r join task_attempts a on a.run_id=r.id
          join tasks t on (t.run_id,t.node_id)=(a.run_id,a.node_id)
          where a.ended_at is not null and a.outcome is not null
        ), durations as (
          select type,count(*) as samples,percentile_cont(.5) within group(order by elapsed) as median,
            percentile_cont(.95) within group(order by elapsed) as p95,avg(elapsed-duration_ms) as deviation
          from history where outcome='SUCCEEDED' group by type
        ), failures as (
          select outcome as category,count(*) as frequency from history
          where outcome not in ('SUCCEEDED','CANCELLED') group by outcome
        ), calibration as (
          select extract(epoch from (r.ended_at-r.started_at))*1000 - max(t.critical_ms) as overrun
          from recent r join tasks t on t.run_id=r.id
          where r.status='SUCCEEDED' and r.started_at is not null and r.ended_at is not null
          group by r.id,r.ended_at,r.started_at
        ), ready as (
          select greatest(0,extract(epoch from (now()-ready_at))*1000)::bigint as age
          from tasks where status='READY' and run_status='RUNNING' and type<>'APPROVAL' and ready_at<=now()
        ), active as (
          select r.* from recent r where r.status in ('RUNNING','PAUSED','QUEUED')
          order by r.scheduled_at,r.id limit 20
        ), models as (
          select r.id,w.name as workflow,r.status,
            greatest(0,extract(epoch from (r.scheduled_at-now()))*1000)::bigint as delay_ms,
            v.definition, jsonb_agg(jsonb_build_object('node',t.node_id,'status',t.status,
              'elapsedMs',case when t.status in ('LEASED','RUNNING') then
                greatest(0,extract(epoch from (now()-a.started_at))*1000)::bigint else 0 end,
              'backoffMs',case when t.status='RETRY_WAIT' then
                greatest(0,extract(epoch from (t.ready_at-now()))*1000)::bigint else 0 end)) as states
          from active r join workflows w on w.id=r.workflow_id
          join workflow_versions v on (v.workflow_id,v.version)=(r.workflow_id,r.version)
          join tasks t on t.run_id=r.id
          left join task_attempts a on (a.run_id,a.node_id,a.attempt)=(t.run_id,t.node_id,t.attempt)
          group by r.id,r.status,w.name,r.scheduled_at,v.definition
        )
        select now() as "asOf",
          jsonb_build_object('windowDays',7,'maxRuns',200,'sampledRuns',(select count(*) from recent)) as scope,
          (select jsonb_build_object('ready',count(*),'oldestWaitMs',max(age),
             'p95WaitMs',percentile_cont(.95) within group(order by age),
             'retryWaiting',(select count(*) from tasks where status='RETRY_WAIT'),
             'awaitingApproval',(select count(*) from tasks where type='APPROVAL' and status='READY'))
             from ready) as queue,
          (select jsonb_build_object('completed',count(*),
             'failed',count(*) filter(where outcome not in ('SUCCEEDED','CANCELLED')),
             'retries',count(*) filter(where attempt>1),
             'retryCostMs',coalesce(round(sum(elapsed) filter(where attempt>1))::bigint,0),
             'failureRate',(count(*) filter(where outcome not in ('SUCCEEDED','CANCELLED')))::double precision
                  /nullif(count(*) filter(where outcome<>'CANCELLED'),0)) from history) as attempts,
          (select jsonb_build_object('samples',count(*),'medianOverrunMs',percentile_cont(.5) within group(order by overrun),
             'p95OverrunMs',percentile_cont(.95) within group(order by overrun)) from calibration) as calibration,
          coalesce((select jsonb_agg(jsonb_build_object('type',type,'samples',samples,'medianMs',median,
             'p95Ms',p95,'meanDeviationMs',deviation) order by type) from durations),'[]'::jsonb) as durations,
          coalesce((select jsonb_agg(jsonb_build_object('category',category,'count',frequency)
             order by frequency desc,category) from failures),'[]'::jsonb) as failures,
          coalesce((select jsonb_agg(jsonb_build_object('id',id,'workflow',workflow,'status',status,
             'delayMs',delay_ms,'definition',definition,'tasks',states) order by id) from models),'[]'::jsonb) as models
        """;

    public static Map<String,Object> analyze(Db db, UUID tenant) {
        var response = db.one(QUERY, Objects.requireNonNull(tenant));
        var durations = db.json.convertValue(response.get("durations"), new TypeReference<List<Duration>>() {});
        var estimates = new HashMap<String,Long>();
        for (var row : durations) if (row.samples() >= 5) estimates.put(row.type(), Math.round(row.medianMs()));
        Instant at = Instant.parse((String) response.get("asOf"));
        var runs = db.json.convertValue(response.remove("models"), new TypeReference<List<Run>>() {});
        response.put("executions", runs.stream().map(r -> estimate(r, estimates, at)).toList());
        var queue = (Map<?,?>) response.get("queue");
        var attempts = (Map<?,?>) response.get("attempts");
        response.put("recommendations", recommend(queue, attempts, durations));
        return response;
    }

    private static Estimate estimate(Run run, Map<String,Long> durations, Instant at) {
        var analysis = Graph.analyze(run.definition());
        var states = new HashMap<String,State>();
        run.tasks().forEach(s -> states.put(s.node(),s));
        var nodes = new HashMap<String,Graph.Node>();
        run.definition().nodes().forEach(n -> nodes.put(n.id(),n));
        var children = new HashMap<String,List<String>>();
        for (var edge : run.definition().edges()) children.computeIfAbsent(edge.from(), k -> new ArrayList<>()).add(edge.to());
        var remaining = new HashMap<String,Long>();
        boolean approval = false;
        long longest = -1;
        String head = null;
        for (String id : analysis.order().reversed()) {
            var state = states.get(id);
            if (Set.of("SUCCEEDED","FAILED","SKIPPED","CANCELLED","DEAD_LETTERED").contains(state.status())) {
                remaining.put(id,0L);
                continue;
            }
            var node = nodes.get(id);
            if (node.type() == Graph.Type.APPROVAL) approval = true;
            long cost = durations.getOrDefault(node.type().name(),(long) node.duration());
            long path = state.backoffMs() + Math.max(0,cost-state.elapsedMs());
            long downstream = 0;
            for (String child : children.getOrDefault(id,List.of())) downstream = Math.max(downstream,remaining.get(child));
            path += downstream;
            remaining.put(id,path);
            if (path >= longest) {
                longest = path;
                head = id;
            }
        }
        Long eta = approval || run.status().equals("PAUSED") ? null : run.delayMs() + Math.max(0,longest);
        return new Estimate(run.id(),run.workflow(),eta,eta == null ? null : at.plusMillis(eta),head,approval,run.status());
    }

    private static List<Recommendation> recommend(Map<?,?> queue, Map<?,?> attempts, List<Duration> durations) {
        var result = new ArrayList<Recommendation>();
        if (queue.get("p95WaitMs") instanceof Number wait && wait.doubleValue() >= 5000) {
            result.add(new Recommendation("Review ready-task capacity",
                    "The p95 age of currently eligible tasks is at least five seconds. Check worker capabilities, resources and tenant quota."));
        }
        if (((Number)queue.get("awaitingApproval")).longValue() > 0)
            result.add(new Recommendation("Resolve approval gates","One or more ready tasks require an authorized human decision."));
        if (((Number)attempts.get("failed")).longValue() > 0)
            result.add(new Recommendation("Inspect failed attempts","Group attempts by failure category and review the affected execution before adjusting retry limits."));
        durations.stream().filter(d -> d.samples() >= 5 && d.meanDeviationMs() > 500)
                .max(Comparator.comparingDouble(Duration::meanDeviationMs)).ifPresent(d ->
                    result.add(new Recommendation("Recalibrate " + d.type() + " duration",
                            "Across " + d.samples() + " successful attempts the mean elapsed time exceeded the declared duration by "
                                    + Math.round(d.meanDeviationMs()) + " ms. Update duration estimates used for critical-path ranking.")));
        return List.copyOf(result);
    }
}
