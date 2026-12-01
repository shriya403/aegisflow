package dev.aegisflow.execution;
import dev.aegisflow.persistence.Db;
import dev.aegisflow.workflow.*;
import dev.aegisflow.scheduler.Scheduling;
import dev.aegisflow.scheduler.Scheduling.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/internal/workers")
public class Dispatch {
    final dev.aegisflow.observability.Telemetry telemetry;final io.micrometer.tracing.Tracer tracer;final Db db;final Definitions definitions;final Engine engine;final Policy policy;final int lease;
    public Dispatch(io.micrometer.tracing.Tracer tracer,dev.aegisflow.observability.Telemetry telemetry,Db db,Definitions definitions,Engine engine,@Value("${aegis.policy}")Policy policy,@Value("${aegis.lease-seconds}")int lease){this.tracer=tracer;this.telemetry=telemetry;this.db=db;this.definitions=definitions;this.engine=engine;this.policy=policy;this.lease=Math.clamp(lease,3,120);}
    public record Registration(String worker,int slots,int cpu,int memoryMb,Set<Graph.Type> capabilities,boolean draining) {}
    @PostMapping("/heartbeat") public void heartbeat(@RequestBody Registration reg){
        if(reg.worker()==null||!reg.worker().matches("[A-Za-z0-9_-]{1,80}")||reg.slots()<1||reg.slots()>32||reg.cpu()<1||reg.cpu()>128||reg.memoryMb()<64||reg.memoryMb()>131072||reg.capabilities()==null||reg.capabilities().isEmpty())throw new IllegalArgumentException("Invalid worker advertisement");
        String caps=String.join(",",reg.capabilities().stream().map(Enum::name).sorted().toList());
        db.sql.update("insert into worker_instances(id,slots,cpu,memory_mb,capabilities,heartbeat,draining) values(?,?,?,?,?,now(),?) on conflict(id) do update set slots=excluded.slots,cpu=excluded.cpu,memory_mb=excluded.memory_mb,capabilities=excluded.capabilities,heartbeat=now(),draining=excluded.draining",reg.worker(),reg.slots(),reg.cpu(),reg.memoryMb(),caps,reg.draining());
    }
    public record Agent(String worker) {}
    @PostMapping("/claim") @Transactional public Map<String,Object> claim(@RequestBody Agent agent){
        if(!db.sql.queryForObject("select pg_try_advisory_xact_lock(50443)",Boolean.class))return Map.of();
        var worker=db.one("select * from worker_instances where id=? and heartbeat>now()-interval '15 seconds'",agent.worker());if((boolean)worker.get("draining"))return Map.of();
        var used=db.one("select count(*)::int as slots,coalesce(sum(cpu),0)::int as cpu,coalesce(sum(memory_mb),0)::int as memory from task_executions where worker_id=? and status in ('LEASED','RUNNING')",agent.worker());
        var cap=new Capacity(Math.max(0,(int)worker.get("slots")-(int)used.get("slots")),Math.max(0,(int)worker.get("cpu")-(int)used.get("cpu")),Math.max(0,(int)worker.get("memory_mb")-(int)used.get("memory")),Set.of(((String)worker.get("capabilities")).split(",")));
        if(cap.slots()==0)return Map.of();
        var ready=db.rows("""
            select q.*,e.tenant_id from task_executions q join workflow_executions e on e.id=q.run_id
            where e.status='RUNNING' and e.deadline>now() and q.status='READY' and q.type<>'APPROVAL'
            and q.cpu<=? and q.memory_mb<=? and q.type=any(string_to_array(?,','))
            and (e.worker_slot_limit is null or (select count(*) from task_executions a where a.run_id=e.id and a.worker_id=? and a.status in ('LEASED','RUNNING'))<e.worker_slot_limit)
            and (select count(*) from task_executions a join workflow_executions x on x.id=a.run_id where x.tenant_id=e.tenant_id and a.status in ('LEASED','RUNNING')) < (select quota from tenants where id=e.tenant_id)
            order by q.ready_at,q.run_id,q.node_id limit 256
            """,cap.cpu(),cap.memoryMb(),worker.get("capabilities"),agent.worker());
        if(ready.isEmpty())return Map.of();var candidates=new ArrayList<Candidate>();var lookup=new HashMap<String,Map<String,Object>>();
        for(var m:ready){String key=m.get("run_id")+"/"+m.get("node_id");lookup.put(key,m);candidates.add(new Candidate(key,m.get("tenant_id").toString(),Instant.parse((String)m.get("ready_at")).toEpochMilli(),(int)m.get("priority"),(int)m.get("duration_ms"),(long)m.get("critical_ms"),(int)m.get("cpu"),(int)m.get("memory_mb"),(String)m.get("type")));}
        var usage=new HashMap<String,TenantUsage>();
        if(policy==Policy.WEIGHTED_FAIR)for(var m:db.rows("""
            select e.tenant_id,t.weight,t.quota,sum(q.duration_ms::bigint) as cost
            from task_attempts a join task_executions q using(run_id,node_id) join workflow_executions e on e.id=a.run_id
            join tenants t on t.id=e.tenant_id where a.started_at>now()-interval '10 minutes' group by e.tenant_id,t.weight,t.quota
            """))usage.put(m.get("tenant_id").toString(),new TenantUsage(((Number)m.get("cost")).longValue(),(int)m.get("weight"),0,(int)m.get("quota")));
        var selected=Scheduling.select(policy,candidates,cap,usage,System.currentTimeMillis());if(selected.isEmpty())return Map.of();
        var task=lookup.get(selected.get().id());UUID r=(UUID)task.get("run_id");var run=engine.lock(r);if(!"RUNNING".equals(run.get("status")))return Map.of();
        String node=(String)task.get("node_id");UUID fence=UUID.randomUUID();int count=db.sql.update("""
            update task_executions set status='LEASED',worker_id=?,fence=?,attempt=attempt+1,abandoned=false,
            lease_until=now()+?*interval '1 second',timeout_at=now()+timeout_ms*interval '1 millisecond', started_at=coalesce(started_at,now())
            where run_id=? and node_id=? and status='READY'
            """,agent.worker(),fence,lease,r,node);if(count!=1)return Map.of();
        var span=tracer.currentSpan();String traceId=span==null?null:span.context().traceId();
        int attempt=(int)task.get("attempt")+1;db.sql.update("insert into task_attempts(run_id,node_id,attempt,worker_id,trace_id) values(?,?,?,?,?)",r,node,attempt,agent.worker(),traceId);
        db.event((UUID)run.get("tenant_id"),r,node,"LEASED","Attempt "+attempt+" assigned to "+agent.worker()+" by "+policy);
        var definition=definitions.definition((UUID)run.get("workflow_id"),(int)run.get("version"));var spec=definition.nodes().stream().filter(n->n.id().equals(node)).findFirst().orElseThrow();
        var claim=new LinkedHashMap<String,Object>();
        claim.put("run",r);claim.put("node",node);claim.put("worker",agent.worker());claim.put("fence",fence);claim.put("attempt",attempt);
        claim.put("type",task.get("type"));claim.put("durationMs",task.get("duration_ms"));claim.put("decision",spec.decision());
        claim.put("input",task.get("input")==null?run.get("input"):task.get("input"));claim.put("leaseSeconds",lease);
        claim.put("duplicateStart","DUPLICATE_DISPATCH".equals(run.get("lab_scenario"))&&node.equals("dispatch"));
        if(span!=null)claim.put("traceparent","00-"+traceId+"-"+span.context().spanId()+"-"+(Boolean.TRUE.equals(span.context().sampled())?"01":"00"));return claim;
    }
    public record Report(UUID run,String node,String worker,UUID fence,Boolean success,Map<String,Object> output) {}
    @PostMapping("/{op:start|renew|complete}") @Transactional public org.springframework.http.ResponseEntity<Void> report(@PathVariable String op,@RequestBody Report req){
        var run=engine.lock(req.run());var rows=db.rows("select * from task_executions where run_id=? and node_id=? and worker_id=? and fence=? and not abandoned and status in ('LEASED','RUNNING') and lease_until>clock_timestamp() and timeout_at>clock_timestamp()",req.run(),req.node(),req.worker(),req.fence());
        if(rows.isEmpty()||Engine.TERMINAL.contains(run.get("status")))throw Engine.conflict("Lease no longer current");
        var task=rows.getFirst();UUID t=(UUID)run.get("tenant_id");
        if(op.equals("start")){if(!"LEASED".equals(task.get("status"))){
                if("DUPLICATE_DISPATCH".equals(run.get("lab_scenario")))db.event(t,req.run(),req.node(),"DUPLICATE_DISPATCH_REJECTED","Current attempt already started");
                return org.springframework.http.ResponseEntity.status(409).build();}
            db.sql.update("update task_executions set status='RUNNING' where run_id=? and node_id=?",req.run(),req.node());db.event(t,req.run(),req.node(),"RUNNING","Handler started on "+req.worker());return org.springframework.http.ResponseEntity.noContent().build();}
        if(!"RUNNING".equals(task.get("status")))throw Engine.conflict("Attempt has not started");
        if(op.equals("renew")){db.sql.update("update task_executions set lease_until=now()+?*interval '1 second' where run_id=? and node_id=?",lease,req.run(),req.node());return org.springframework.http.ResponseEntity.noContent().build();}
        if(Boolean.TRUE.equals(req.success())){
            var safe=new LinkedHashMap<String,Object>();if(req.output()!=null)for(String k:List.of("records","checksum","decision","valid","compensated","processedMs","sum")){
                Object v=req.output().get(k);if(v instanceof Number||v instanceof Boolean||v instanceof String s&&s.matches("[a-f0-9]{64}"))safe.put(k,v);}
            if(req.output()!=null&&req.output().get("data") instanceof List<?> data&&data.size()<=64&&data.stream().allMatch(v->v instanceof Integer i&&i>=0&&i<=100000))safe.put("data",data);
            db.sql.update("update task_executions set status='SUCCEEDED',output=?::jsonb,ended_at=now(),lease_until=null,fence=null where run_id=? and node_id=?",db.encode(safe),req.run(),req.node());
            db.sql.update("update task_attempts set outcome='SUCCEEDED',ended_at=now() where run_id=? and node_id=? and attempt=?",req.run(),req.node(),task.get("attempt"));db.event(t,req.run(),req.node(),"SUCCEEDED","Handler output committed");
        }else engine.fail(run,task,"HANDLER_FAILURE");
        var measured=db.sql.queryForObject("select (extract(epoch from ended_at-started_at)*1000)::bigint from task_attempts where run_id=? and node_id=? and attempt=?",Long.class,req.run(),req.node(),task.get("attempt"));
        if(measured!=null)telemetry.duration((String)task.get("type"),measured);
        engine.advance(run);return org.springframework.http.ResponseEntity.noContent().build();
    }
}
