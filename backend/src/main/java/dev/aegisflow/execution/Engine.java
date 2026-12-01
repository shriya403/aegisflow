package dev.aegisflow.execution;
import dev.aegisflow.persistence.Db;
import dev.aegisflow.workflow.*;
import dev.aegisflow.security.Identity;
import java.time.*;
import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Engine {
    public final Db db;final Definitions defs;
    static final Set<String> TERMINAL=Set.of("SUCCEEDED","FAILED","CANCELLED");
    static final Set<String> TASK_END=Set.of("SUCCEEDED","SKIPPED","FAILED","DEAD_LETTERED","CANCELLED");
    public Engine(Db db,Definitions defs){this.db=db;this.defs=defs;}
    public record Launch(Instant scheduledAt,Integer deadlineSeconds,Integer version,List<Integer> input) {
        public Launch(Instant scheduledAt,Integer deadlineSeconds,Integer version){this(scheduledAt,deadlineSeconds,version,null);}
        List<Integer> records(){return input==null?List.of(4,7,12):input;}
    }
    public static ResponseStatusException conflict(String s){return new ResponseStatusException(HttpStatus.CONFLICT,s);}
    public Map<String,Object> lock(UUID r){return db.one("select * from workflow_executions where id=? for update",r);}
    public Map<String,Object> tenantRun(UUID t,UUID r){return db.one("select e.*,v.definition->>'name' as name from workflow_executions e join workflow_versions v on v.workflow_id=e.workflow_id and v.version=e.version where e.id=? and e.tenant_id=?",r,t);}
    @Transactional public Map<String,Object> launch(Identity me,UUID w,Launch cmd,String key){
        me.allow("OPERATOR","WORKFLOW_DESIGNER");if(key!=null && (key.length()>128||key.isBlank()))throw new IllegalArgumentException("Invalid idempotency key");
        if(cmd.records().size()>64||cmd.records().stream().anyMatch(x->x==null||x<0||x>100000))throw new IllegalArgumentException("Input accepts up to 64 integers in [0,100000]");
        String signature=dev.aegisflow.security.Security.digest(w+"|"+cmd.scheduledAt()+"|"+cmd.deadlineSeconds()+"|"+cmd.version()+"|"+cmd.records());
        var info=db.one("select current_version from workflows where id=? and tenant_id=?",w,me.tenant());int v=cmd.version()==null?(int)info.get("current_version"):cmd.version();
        if(v<1||v>(int)info.get("current_version"))throw new IllegalArgumentException("Unknown version");
        Instant now=Instant.now(),start=cmd.scheduledAt()==null?now:cmd.scheduledAt();int seconds=cmd.deadlineSeconds()==null?3600:cmd.deadlineSeconds();
        if(seconds<1||seconds>604800||start.isAfter(now.plusSeconds(604800)))throw new IllegalArgumentException("Schedule or deadline outside seven-day window");
        db.one("select id from tenants where id=? for no key update",me.tenant());
        if(key!=null){var existing=db.rows("select * from workflow_executions where tenant_id=? and request_key=?",me.tenant(),key);if(!existing.isEmpty()){
            var row=existing.getFirst();if(!w.equals(row.get("workflow_id"))||(row.get("request_hash")!=null?!signature.equals(row.get("request_hash")):cmd.version()!=null&&v!=(int)row.get("version")))throw conflict("Idempotency key belongs to another definition");return row;}}
        if(db.sql.queryForObject("select count(*) from workflow_executions where tenant_id=? and status in ('QUEUED','RUNNING','PAUSED')",Integer.class,me.tenant())>=64)throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Workspace execution queue is full");
        var d=defs.definition(w,v);var graph=Graph.analyze(d);var r=UUID.randomUUID();
        db.sql.update("insert into workflow_executions(id,tenant_id,workflow_id,version,status,request_key,scheduled_at,deadline,input,request_hash) values(?,?,?,?,'QUEUED',?,?,?,?::jsonb,?)",r,me.tenant(),w,v,key,Timestamp.from(start),Timestamp.from(start.plusSeconds(seconds)),db.encode(cmd.records()),signature);
        for(var n:d.nodes())db.sql.update("insert into task_executions(run_id,node_id,type,status,priority,duration_ms,timeout_ms,max_attempts,cpu,memory_mb,critical_ms) values(?,?,?,'PENDING',?,?,?,?,?,?,?)",r,n.id(),n.type().name(),n.rank(),n.duration(),n.timeout(),n.attempts(),n.cores(),n.memory(),graph.remainingMs().get(n.id()));
        db.event(me.tenant(),r,null,"QUEUED","Immutable workflow version "+v);db.audit(me.tenant(),me.username(),"EXECUTION_LAUNCHED",r.toString());advance(lock(r));return tenantRun(me.tenant(),r);
    }
    public void advance(Map<String,Object> run){
        var r=(UUID)run.get("id");var t=(UUID)run.get("tenant_id");String state=(String)run.get("status");
        if(TERMINAL.contains(state))return;
        if(Instant.parse((String)run.get("deadline")).isBefore(Instant.now())){finish(run,"FAILED","Execution deadline expired");return;}
        if(state.equals("PAUSED")||Instant.parse((String)run.get("scheduled_at")).isAfter(Instant.now()))return;
        if(state.equals("QUEUED")){db.sql.update("update workflow_executions set status='RUNNING',started_at=now() where id=?",r);db.event(t,r,null,"RUNNING","Execution started");}
        var d=defs.definition((UUID)run.get("workflow_id"),(int)run.get("version"));var graph=Graph.analyze(d);
        var states=new HashMap<String,String>();
        var payloads=new HashMap<String,List<?>>();var decisions=new HashMap<String,Boolean>();
        for(var task:db.rows("select node_id,status,input,output from task_executions where run_id=?",r)){
            String name=(String)task.get("node_id");states.put(name,(String)task.get("status"));
            Map<?,?> output=task.get("output") instanceof Map<?,?> m?m:Map.of();
            payloads.put(name,output.get("data") instanceof List<?> data?data:task.get("input") instanceof List<?> input?input:List.of());
            if(output.get("decision") instanceof Boolean choice)decisions.put(name,choice);
        }
        var incoming=new HashMap<String,List<Graph.Edge>>(); d.edges().forEach(e->incoming.computeIfAbsent(e.to(),k->new ArrayList<>()).add(e));var nodes=new HashMap<String,Graph.Node>();d.nodes().forEach(n->nodes.put(n.id(),n));
        for(String id:graph.order()){
            if(!states.get(id).equals("PENDING"))continue;var deps=incoming.getOrDefault(id,List.of());
            if(deps.stream().anyMatch(e->!TASK_END.contains(states.get(e.from()))))continue;
            boolean failed=deps.stream().anyMatch(e->Set.of("FAILED","DEAD_LETTERED").contains(states.get(e.from())));
            var active=deps.stream().filter(e->states.get(e.from()).equals("SUCCEEDED")&&(e.when()==null||e.when().equals(decisions.getOrDefault(e.from(),!Boolean.FALSE.equals(nodes.get(e.from()).decision()))))).toList();
            boolean eligible=nodes.get(id).type()==Graph.Type.COMPENSATION?failed:!failed&&(deps.isEmpty()||!active.isEmpty());
            Object input=active.isEmpty()?run.get("input"):active.size()==1?payloads.get(active.getFirst().from()):active.stream().flatMap(e->payloads.get(e.from()).stream()).distinct().limit(64).toList();
            String next=eligible?"READY":"SKIPPED";states.put(id,next);
            db.sql.update("update task_executions set status=?,input=?::jsonb,ready_at=now(),ended_at=case when ?='SKIPPED' then now() end where run_id=? and node_id=?",next,db.encode(input),next,r,id);
            db.event(t,r,id,next,eligible?"Dependencies satisfied":"Branch inactive");
        }
        if(states.values().stream().allMatch(TASK_END::contains))finish(run,states.containsValue("DEAD_LETTERED")||states.containsValue("FAILED")?"FAILED":"SUCCEEDED","All tasks settled");
    }
    void finish(Map<String,Object> run,String status,String reason){
        UUID r=(UUID)run.get("id");db.sql.update("update task_attempts set outcome='CANCELLED',ended_at=now() where run_id=? and ended_at is null",r);
        db.sql.update("update task_executions set status='CANCELLED',ended_at=now(),fence=null,lease_until=null where run_id=? and status not in ('FAILED','SUCCEEDED','CANCELLED','SKIPPED','DEAD_LETTERED')",r);
        db.sql.update("update workflow_executions set status=?,ended_at=now() where id=?",status,r);db.event((UUID)run.get("tenant_id"),r,null,status,reason);
    }
    public void fail(Map<String,Object> run,Map<String,Object> task,String reason){
        var r=(UUID)run.get("id");var t=(UUID)run.get("tenant_id");String node=(String)task.get("node_id");int attempt=(int)task.get("attempt");
        db.sql.update("update task_attempts set outcome=?,ended_at=now() where run_id=? and node_id=? and attempt=?",reason,r,node,attempt);
        boolean exhausted=attempt>=(int)task.get("max_attempts");String next=exhausted?"DEAD_LETTERED":"RETRY_WAIT";
        long delay=(250L<<Math.min(attempt,7))+ThreadLocalRandom.current().nextLong(250);
        db.sql.update("update task_executions set status=?,ready_at=now()+?*interval '1 millisecond',ended_at=case when ? then now() end,lease_until=null,fence=null,abandoned=false where run_id=? and node_id=?",next,delay,exhausted,r,node);
        db.event(t,r,node,reason,"Attempt "+attempt+" on "+task.get("worker_id"));db.event(t,r,node,next,exhausted?"Retry budget exhausted":"Backoff "+delay+" ms");
        if(exhausted)db.sql.update("insert into dead_letter_tasks(run_id,node_id,reason) values(?,?,?)",r,node,reason);
    }
    @Transactional public void sweep(UUID r){var run=lock(r);if(TERMINAL.contains(run.get("status")))return;
        for(var task:db.rows("select *, timeout_at<=now() as timed_out from task_executions where run_id=? and status in ('RUNNING','LEASED') and (lease_until<=now() or timeout_at<=now())",r))
            fail(run,task,(boolean)task.get("timed_out")?"TIMEOUT":"LEASE_EXPIRED");
        for(var task:db.rows("update task_executions set status='READY',ready_at=now() where run_id=? and status='RETRY_WAIT' and ready_at<=now() returning node_id",r))
            db.event((UUID)run.get("tenant_id"),r,(String)task.get("node_id"),"READY","Retry eligible");
        advance(run);
    }
    @Transactional public Map<String,Object> command(Identity me,UUID r,String op,String node){
        tenantRun(me.tenant(),r);var run=lock(r);String s=(String)run.get("status");if(TERMINAL.contains(s))throw conflict("Execution is terminal");
        if(op.equals("approve"))me.allow("APPROVER");else me.allow("OPERATOR");
        switch(op){
            case "pause","resume"->{if(op.equals("pause")&&!s.equals("RUNNING")||op.equals("resume")&&!s.equals("PAUSED"))throw conflict("Invalid execution transition");String next=op.equals("pause")?"PAUSED":"RUNNING";
                db.sql.update("update workflow_executions set status=? where id=?",next,r);db.event(me.tenant(),r,null,next,me.username());}
            case "cancel"->finish(run,"CANCELLED","Cancelled by "+me.username());
            case "approve"->{if(!s.equals("RUNNING")||db.sql.update("update task_executions set status='SUCCEEDED',output=jsonb_build_object('data',input,'approved',true),started_at=now(),ended_at=now() where run_id=? and node_id=? and type='APPROVAL' and status='READY'",r,node)!=1)throw conflict("Approval task is not ready");db.event(me.tenant(),r,node,"APPROVED",me.username());}
            case "inject"->{if(!me.demo())throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Lab requires an isolated demo tenant");
                if(db.sql.update("update task_executions set abandoned=true where run_id=? and node_id=? and status='RUNNING' and not abandoned",r,node)!=1)throw conflict("Choose a running task");db.event(me.tenant(),r,node,"WORKER_LOSS_INJECTED","Lease renewal and completion fenced for this attempt");}
            default->throw new IllegalArgumentException("Unknown command");
        }
        db.audit(me.tenant(),me.username(),op.toUpperCase(Locale.ROOT),r.toString());advance(lock(r));return tenantRun(me.tenant(),r);
    }
}
