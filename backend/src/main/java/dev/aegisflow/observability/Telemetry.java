package dev.aegisflow.observability;
import dev.aegisflow.persistence.Db;
import io.micrometer.core.instrument.*;
import org.springframework.stereotype.Component;
import java.util.concurrent.TimeUnit;

@Component public class Telemetry {
    final Db db;final MeterRegistry registry;
    public Telemetry(Db db,MeterRegistry registry){
        this.db=db;this.registry=registry;
        gauge("aegis.tasks.ready","select count(*) from task_executions where status='READY'");
        gauge("aegis.workers.online","select count(*) from worker_instances where heartbeat>now()-interval '15 seconds' and not draining");
        gauge("aegis.events.retry","select count(*) from execution_events where kind='RETRY_WAIT'");
        gauge("aegis.events.expired","select count(*) from execution_events where kind='LEASE_EXPIRED'");
        gauge("aegis.executions.succeeded","select count(*) from workflow_executions where status='SUCCEEDED'");
        gauge("aegis.executions.failed","select count(*) from workflow_executions where status='FAILED'");
    }
    void gauge(String name,String query){Gauge.builder(name,db,d->d.sql.queryForObject(query,Double.class)).register(registry);}
    public void duration(String type,long milliseconds){Timer.builder("aegis.task.duration").tag("handler",type).publishPercentileHistogram().register(registry).record(milliseconds,TimeUnit.MILLISECONDS);}
}
