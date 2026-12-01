package dev.aegisflow.api;
import dev.aegisflow.persistence.Db;
import dev.aegisflow.security.Identity;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.http.*;
import org.springframework.web.server.ResponseStatusException;

@RestController public class EventStream {
    final Db db;final Map<SseEmitter,Cursor> streams=new ConcurrentHashMap<>();
    record Cursor(UUID tenant,String session,long after){}
    EventStream(Db db){this.db=db;}
    @GetMapping(value="/api/v1/events/stream",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public synchronized SseEmitter stream(@AuthenticationPrincipal Identity me,@CookieValue("aegis_session")String token,@RequestHeader(value="Last-Event-ID",required=false)Long last,@RequestParam(defaultValue="0")long after){
        if(streams.size()>=200||streams.values().stream().filter(c->c.tenant().equals(me.tenant())).count()>=8)throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Too many streams");
        var emitter=new SseEmitter(120000L);streams.put(emitter,new Cursor(me.tenant(),dev.aegisflow.security.Security.digest(token),last==null?after:last));emitter.onCompletion(()->streams.remove(emitter));emitter.onTimeout(()->streams.remove(emitter));emitter.onError(e->streams.remove(emitter));return emitter;
    }
    @Scheduled(fixedDelay=800) public void publish(){streams.forEach((em,c)->{
        try{
            if(db.rows("select 1 from sessions where digest=? and expires_at>now()",c.session()).isEmpty()){streams.remove(em);em.complete();return;}
            var rows=db.rows("select id,run_id,node_id,kind,detail,created_at from execution_events where tenant_id=? and id>? order by id limit 100",c.tenant(),c.after());
            long cursor=c.after();for(var row:rows){cursor=(long)row.get("id");em.send(SseEmitter.event().id(Long.toString(cursor)).name("execution").data(row));}
            if(rows.isEmpty())em.send(SseEmitter.event().comment("heartbeat"));
            streams.replace(em,c,new Cursor(c.tenant(),c.session(),cursor));
        }catch(Exception e){streams.remove(em);try{em.completeWithError(e);}catch(IllegalStateException alreadyClosed){/* Container completed this emitter concurrently. */}}
    });}
}
