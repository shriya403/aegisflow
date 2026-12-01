package dev.aegisflow.workflow;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import dev.aegisflow.persistence.*;
import dev.aegisflow.security.Identity;

@Service
public class Definitions {
    final Db db;final VersionRepository versions;
    public Definitions(Db db,VersionRepository versions){this.db=db;this.versions=versions;}
    public List<Map<String,Object>> list(UUID t){return db.rows("select id,name,current_version as version,created_at from workflows where tenant_id=? order by created_at,id limit 300",t);}
    private WorkflowVersion stored(UUID w,int version){
        return versions.findById(new WorkflowVersion.Key(w,version)).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Workflow version unavailable"));
    }
    public Graph.Definition definition(UUID w,int v){return stored(w,v).definition();}
    public Map<String,Object> view(UUID t,UUID w,Integer wanted){
        var row=db.one("select id,name,current_version as version from workflows where tenant_id=? and id=?",t,w);
        int v=wanted==null?(int)row.get("version"):wanted;
        var snapshot=stored(w,v);row.put("definition",snapshot.definition());row.put("name",snapshot.definition().name());
        row.put("created_at",snapshot.createdAt());row.put("version",v);row.put("analysis",Graph.analyze(snapshot.definition()));return row;
    }
    @Transactional public Map<String,Object> save(Identity me,UUID id,Integer base,Graph.Definition d){
        me.allow("WORKFLOW_DESIGNER");return persist(me,id,base,d);
    }
    @Transactional public Map<String,Object> saveLabTemplate(Identity me,Graph.Definition d){
        me.allow("OPERATOR");if(!me.demo())throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Demo workspace required");return persist(me,null,null,d);
    }
    private Map<String,Object> persist(Identity me,UUID id,Integer base,Graph.Definition d){
        Graph.analyze(d);int version=1;
        if(id==null){id=UUID.randomUUID();db.sql.update("insert into workflows(id,tenant_id,name,current_version) values(?,?,?,1)",id,me.tenant(),d.name());}
        else{var row=db.one("select current_version from workflows where tenant_id=? and id=? for update",me.tenant(),id);int current=(int)row.get("current_version");
            if(base==null||base!=current)throw new ResponseStatusException(HttpStatus.CONFLICT,"Refresh the workflow before saving a new version");
            version=current+1;db.sql.update("update workflows set name=?,current_version=? where id=?",d.name(),version,id);}
        db.sql.update("insert into workflow_versions(workflow_id,version,definition) values(?,?,?::jsonb)",id,version,db.encode(d));
        db.audit(me.tenant(),me.username(),"WORKFLOW_VERSION_SAVED",id+" / v"+version);return Map.of("id",id,"version",version,"name",d.name());
    }
    public void seed(Identity me){
        template(me,"Data engineering ETL",List.of("ingest:START","extract:TRANSFORM","validate:VALIDATION","enrich:TRANSFORM","merge:JOIN","publish:END"),"ingest>extract extract>validate extract>enrich validate>merge enrich>merge merge>publish");
        template(me,"Order fulfillment",List.of("order:START","payment:VALIDATION","inventory:TRANSFORM","pack:JOIN","dispatch:END"),"order>payment order>inventory payment>pack inventory>pack pack>dispatch");
        template(me,"Transaction review",List.of("intake:START","risk:DECISION","review:APPROVAL","clear:TRANSFORM","settle:END"),"intake>risk risk>review:T risk>clear:F review>settle clear>settle");
        template(me,"Release pipeline",List.of("checkout:START","build:TRANSFORM","test:FLAKY","approve:APPROVAL","release:END"),"checkout>build build>test test>approve approve>release");
        template(me,"Disaster response mapping",List.of("receive:START","imagery:DELAY","reports:TRANSFORM","combine:JOIN","deliver:END"),"receive>imagery receive>reports imagery>combine reports>combine combine>deliver");
    }
    void template(Identity me,String name,List<String> tasks,String edges){
        var nodes=tasks.stream().map(s->s.split(":")).map(p->new Graph.Node(p[0],Graph.Type.valueOf(p[1]),p[1].equals("DELAY")?9000:900,5,3,30000,1,64,true,null,null)).toList();
        var links=Arrays.stream(edges.split(" ")).map(s->{var p=s.split("[>:]");return new Graph.Edge(p[0],p[1],p.length==2?null:p[2].equals("T"));}).toList();
        save(me,null,null,new Graph.Definition(name,nodes,links));
    }
}
