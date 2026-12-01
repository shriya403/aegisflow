package dev.aegisflow.persistence;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@Component
public class Db {
    public final JdbcTemplate sql;
    public final ObjectMapper json;
    public Db(JdbcTemplate sql,ObjectMapper json){this.sql=sql;this.json=json;}
    public String encode(Object o){try{return json.writeValueAsString(o);}catch(Exception e){throw new IllegalArgumentException("Invalid JSON value",e);}}
    public <T> T decode(String s,Class<T> c){try{return json.readValue(s,c);}catch(Exception e){throw new IllegalStateException("Invalid persisted data",e);}}
    public List<Map<String,Object>> rows(String q,Object... params){
        return sql.query(q,(rs,n)->{var m=new LinkedHashMap<String,Object>();var meta=rs.getMetaData();
            for(int i=1;i<=meta.getColumnCount();i++){Object v=rs.getObject(i);String type=meta.getColumnTypeName(i);
                if(v!=null && type.equals("jsonb"))v=decode(v.toString(),Object.class);
                if(v instanceof Timestamp t)v=t.toInstant().toString();
                m.put(meta.getColumnLabel(i),v);
            }return m;},params);
    }
    public Map<String,Object> one(String q,Object... args){return rows(q,args).stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Resource not found"));}
    public void event(UUID tenant,UUID run,String node,String kind,String detail){sql.queryForList("select pg_advisory_xact_lock(hashtextextended(?::text,50445))",tenant);sql.update("insert into execution_events(tenant_id,run_id,node_id,kind,detail) values(?,?,?,?,?)",tenant,run,node,kind,detail);}
    public void audit(UUID t,String actor,String action,String subject){sql.update("insert into audit_logs(tenant_id,actor,action,subject) values(?,?,?,?)",t,actor,action,subject);}
}
