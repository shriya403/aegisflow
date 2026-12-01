package dev.aegisflow.execution;
import dev.aegisflow.persistence.Db;
import java.util.UUID;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
@Component public class Maintenance {
    final Db db;final Engine engine;
    Maintenance(Db db,Engine engine){this.db=db;this.engine=engine;}
    @Scheduled(fixedDelay=300) public void recover(){
        var due=db.rows("""
            select e.id from workflow_executions e where e.status in ('RUNNING','PAUSED','QUEUED') and
             (e.deadline<=now() or (e.status='QUEUED' and e.scheduled_at<=now()) or exists (
               select 1 from task_executions q where q.run_id=e.id and
               ((q.status in ('LEASED','RUNNING') and (q.lease_until<=now() or q.timeout_at<=now())) or (q.status='RETRY_WAIT' and q.ready_at<=now()))))
             order by e.deadline limit 100
            """);for(var m:due)engine.sweep((UUID)m.get("id"));
    }
    @Scheduled(fixedDelay=3600000) public void expireSessions(){db.sql.update("delete from sessions where expires_at<now()");}
}
