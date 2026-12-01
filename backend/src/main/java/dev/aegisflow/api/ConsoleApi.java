package dev.aegisflow.api;
import dev.aegisflow.persistence.*;
import dev.aegisflow.workflow.*;
import dev.aegisflow.execution.*;
import dev.aegisflow.security.Identity;
import dev.aegisflow.scheduler.*;
import java.util.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import jakarta.validation.Valid;

@RestController @RequestMapping("/api/v1")
public class ConsoleApi {
    final Db db;final Engine engine;final Definitions defs;
    ConsoleApi(Db db,Engine engine,Definitions defs){this.db=db;this.engine=engine;this.defs=defs;}
    @GetMapping("/workflows") public Object workflows(@AuthenticationPrincipal Identity me){return defs.list(me.tenant());}
    @GetMapping("/workflows/{id}") public Object workflow(@AuthenticationPrincipal Identity me,@PathVariable UUID id,@RequestParam(required=false)Integer version){return defs.view(me.tenant(),id,version);}
    @PostMapping("/workflows/validate") public Object validate(@AuthenticationPrincipal Identity me,@Valid @RequestBody Graph.Definition d){return Graph.analyze(d);}
    @PostMapping("/workflows") public Object create(@AuthenticationPrincipal Identity me,@Valid @RequestBody Graph.Definition d){return defs.save(me,null,null,d);}
    @PutMapping("/workflows/{id}") public Object save(@AuthenticationPrincipal Identity me,@PathVariable UUID id,@RequestParam int baseVersion,@Valid @RequestBody Graph.Definition d){return defs.save(me,id,baseVersion,d);}
    @PostMapping("/workflows/{id}/run") public Object launch(@AuthenticationPrincipal Identity me,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false)String key,@RequestBody Engine.Launch request){return engine.launch(me,id,request,key);}
    @GetMapping("/executions") public Object executions(@AuthenticationPrincipal Identity me,@RequestParam(defaultValue="50")int limit,@RequestParam(defaultValue="0")int offset,@RequestParam(required=false)String status){
        return db.rows("select e.id,e.status,e.version,e.workflow_id,e.created_at,e.started_at,e.ended_at,v.definition->>'name' as name from workflow_executions e join workflow_versions v on v.workflow_id=e.workflow_id and v.version=e.version where e.tenant_id=? and (?::text is null or e.status=?) order by e.created_at desc limit ? offset ?",me.tenant(),status,status,Math.clamp(limit,1,200),Math.max(0,offset));}
    @GetMapping("/executions/{id}") @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ) public Object execution(@AuthenticationPrincipal Identity me,@PathVariable UUID id){
        var run=engine.tenantRun(me.tenant(),id);run.remove("request_key");run.remove("request_hash");var def=defs.definition((UUID)run.get("workflow_id"),(int)run.get("version"));run.put("definition",def);run.put("analysis",Graph.analyze(def));
        run.put("tasks",db.rows("select node_id,type,status,duration_ms,critical_ms,priority,attempt,max_attempts,worker_id,lease_until,input,ready_at,started_at,ended_at,output from task_executions where run_id=? order by node_id",id));
        run.put("attempts",db.rows("select node_id,attempt,worker_id,started_at,ended_at,outcome,trace_id from task_attempts where run_id=? order by started_at",id));
        run.put("events",db.rows("select id,kind,node_id,detail,created_at from execution_events where run_id=? order by id",id));return run;
    }
    @PostMapping("/executions/{id}/{op:pause|resume|cancel}") public Object control(@AuthenticationPrincipal Identity me,@PathVariable UUID id,@PathVariable String op){return engine.command(me,id,op,null);}
    @PostMapping("/executions/{id}/{op:inject|approve}/{node}") public Object node(@AuthenticationPrincipal Identity me,@PathVariable UUID id,@PathVariable String node,@PathVariable String op){return engine.command(me,id,op,node);}
    @PostMapping("/executions/{id}/replay") public Object replay(@AuthenticationPrincipal Identity me,@PathVariable UUID id,@RequestHeader(value="Idempotency-Key",required=false)String key){var old=engine.tenantRun(me.tenant(),id);return engine.launch(me,(UUID)old.get("workflow_id"),new Engine.Launch(null,null,(int)old.get("version"),db.json.convertValue(old.get("input"),new com.fasterxml.jackson.core.type.TypeReference<List<Integer>>(){})),key);}
    @GetMapping("/workers") public Object workers(@AuthenticationPrincipal Identity me){
        return db.rows("""
            select w.id,w.slots,w.cpu,w.memory_mb,w.capabilities,w.heartbeat,w.draining,w.heartbeat>now()-interval '15 seconds' as online,
            coalesce(v.active,0) as active,coalesce(v.completed,0) as completed from worker_instances w
            left join (select q.worker_id,count(*) filter(where q.status in ('LEASED','RUNNING')) as active,count(*) filter(where q.status='SUCCEEDED') as completed
              from task_executions q join workflow_executions e on e.id=q.run_id where e.tenant_id=? group by q.worker_id) v on v.worker_id=w.id order by w.id limit 200
            """,me.tenant());
    }
    @GetMapping("/events") public Object events(@AuthenticationPrincipal Identity me,@RequestParam(defaultValue="0")long before,@RequestParam(defaultValue="100")int limit){
        return db.rows("select id,run_id,node_id,kind,detail,created_at from execution_events where tenant_id=? and (?=0 or id<?) order by id desc limit ?",me.tenant(),before,before,Math.clamp(limit,1,500));}
    @GetMapping("/audit") public Object audit(@AuthenticationPrincipal Identity me,@RequestParam(defaultValue="0")long before){me.allow();return db.rows("select id,actor,action,subject,created_at from audit_logs where tenant_id=? and (?=0 or id<?) order by id desc limit 100",me.tenant(),before,before);}
    @GetMapping("/metrics") public Object metrics(@AuthenticationPrincipal Identity me){
        var t=me.tenant();var m=db.one("""
          select count(*) as executions,count(*) filter(where status in ('QUEUED','RUNNING','PAUSED')) as active,
          count(*) filter(where status='FAILED') as failed,count(*) filter(where status='SUCCEEDED') as succeeded,
          round(avg(extract(epoch from ended_at-started_at)*1000)) as avg_duration_ms
          from workflow_executions where tenant_id=?
          """,t);
        m.putAll(db.one("""
          select count(*) filter(where q.status='READY') as queue,count(*) filter(where q.status in ('RUNNING','LEASED')) as running,
          coalesce(sum(greatest(q.attempt-1,0)),0) as retries,coalesce(sum(q.attempt),0) as attempts,
          percentile_cont(0.95) within group(order by extract(epoch from q.ended_at-q.started_at)*1000) filter(where q.status='SUCCEEDED') as p95_ms
          from task_executions q join workflow_executions e on e.id=q.run_id where e.tenant_id=?
          """,t));
        m.putAll(db.one("select count(*) as workers,coalesce(sum(slots),0) as slots from worker_instances where heartbeat>now()-interval '15 seconds' and not draining"));
        m.put("states",db.rows("select q.status,count(*) as total from task_executions q join workflow_executions e on e.id=q.run_id where e.tenant_id=? group by q.status",t));
        m.put("timeline",db.rows("""
          with buckets as (select generate_series(date_trunc('minute',now())-interval '14 minutes',date_trunc('minute',now()),interval '1 minute') as bucket)
          select b.bucket,count(e.id) as total from buckets b left join workflow_executions e on e.tenant_id=? and e.ended_at>=b.bucket and e.ended_at<b.bucket+interval '1 minute' group by b.bucket order by b.bucket
          """,t));return m;
    }
    @GetMapping("/insights") public Object insights(@AuthenticationPrincipal Identity me){return Insights.analyze(db,me.tenant());}
    @PostMapping("/scheduler/compare") public Object compare(@RequestBody Simulator.Config cfg){return Simulator.compare(cfg);}
    @GetMapping("/scheduler/config") public Object config(){return Simulator.Config.defaults();}
}
