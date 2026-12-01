package dev.aegisflow.execution;
import java.util.*;
import dev.aegisflow.persistence.Db;
import dev.aegisflow.workflow.*;
import dev.aegisflow.security.Identity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@RestController @RequestMapping("/api/v1/lab")
public class ReliabilityLab {
    public enum Scenario { WORKER_LOSS,TIMEOUT,TRANSIENT_FAILURE,DUPLICATE_DISPATCH,SLOW_TASK,REDUCED_CAPACITY }
    public record Trial(Scenario scenario){}
    final Definitions definitions;final Engine engine;final Db db;
    public ReliabilityLab(Definitions definitions,Engine engine,Db db){this.definitions=definitions;this.engine=engine;this.db=db;}
    static Graph.Node task(String id,Graph.Type type,int duration,int timeout,int attempts){return new Graph.Node(id,type,duration,5,attempts,timeout,1,64,null,null,null);}
    static Graph.Definition template(Scenario scenario){
        var nodes=new ArrayList<Graph.Node>();var edges=new ArrayList<Graph.Edge>();nodes.add(task("receive",Graph.Type.START,250,10000,1));
        var middle=switch(scenario){
            case TIMEOUT->List.of(task("deadline",Graph.Type.DELAY,1800,500,2));
            case TRANSIENT_FAILURE->List.of(task("service",Graph.Type.FLAKY,400,10000,3));
            case DUPLICATE_DISPATCH->List.of(task("dispatch",Graph.Type.TRANSFORM,300,10000,2));
            case SLOW_TASK->List.of(task("slow",Graph.Type.DELAY,5500,15000,2));
            case REDUCED_CAPACITY->List.of("north","south","east","west","central","coast").stream().map(id->task(id,Graph.Type.DELAY,1200,15000,2)).toList();
            case WORKER_LOSS->List.of(task("imagery",Graph.Type.DELAY,9000,30000,3),task("reports",Graph.Type.TRANSFORM,600,10000,2));
        };
        nodes.addAll(middle);nodes.add(task("publish",Graph.Type.END,250,10000,2));
        for(var n:middle){edges.add(new Graph.Edge("receive",n.id(),null));edges.add(new Graph.Edge(n.id(),"publish",null));}
        return new Graph.Definition("Lab · "+scenario.name().toLowerCase(Locale.ROOT).replace('_',' '),nodes,edges);
    }
    @Transactional @PostMapping("/experiments") public Map<String,Object> launch(@AuthenticationPrincipal Identity me,@RequestBody Trial trial){
        me.allow("OPERATOR");if(!me.demo())throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Experiments require an isolated demo workspace");
        if(trial.scenario()==null)throw new IllegalArgumentException("Select a failure scenario");
        // The lab owns these fixed, safe templates. Operators cannot supply their own definition to this path.
        db.one("select id from tenants where id=? for no key update",me.tenant());
        UUID workflow;var found=db.rows("select workflow_id from lab_templates where tenant_id=? and scenario=?",me.tenant(),trial.scenario().name());
        if(found.isEmpty()){workflow=(UUID)definitions.saveLabTemplate(me,template(trial.scenario())).get("id");db.sql.update("insert into lab_templates(tenant_id,scenario,workflow_id) values(?,?,?)",me.tenant(),trial.scenario().name(),workflow);}else workflow=(UUID)found.getFirst().get("workflow_id");
        var run=engine.launch(me,workflow,new Engine.Launch(null,90,1),null);var id=(UUID)run.get("id");
        db.sql.update("update workflow_executions set lab_scenario=?,worker_slot_limit=? where id=?",trial.scenario().name(),trial.scenario()==Scenario.REDUCED_CAPACITY?1:null,id);
        db.event(me.tenant(),id,null,"EXPERIMENT_STARTED",trial.scenario()==Scenario.REDUCED_CAPACITY?"Capacity limited to one slot per worker for this execution":trial.scenario().name().replace('_',' '));
        db.audit(me.tenant(),me.username(),"LAB_EXPERIMENT",id.toString());return run;
    }
}
