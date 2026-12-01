package dev.aegisflow.worker;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.core.type.TypeReference;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.net.*;
import java.net.http.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class Worker {
    final ObjectMapper json=new ObjectMapper();
    final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    final String endpoint=env("CONTROL_URL","http://localhost:8090")+"/internal/workers/";
    final String id=env("WORKER_ID","node-"+UUID.randomUUID().toString().substring(0,8));
    final WorkerTracing tracing=new WorkerTracing(id);
    final String secret;
    final int slots=bounded("WORKER_SLOTS",4,32),cpu=bounded("WORKER_CPU",4,128),memory=bounded("WORKER_MEMORY_MB",2048,131072);
    final Semaphore permits=new Semaphore(slots);
    final AtomicBoolean stopping=new AtomicBoolean();
    final ExecutorService handlers=Executors.newVirtualThreadPerTaskExecutor();
    final List<String> capabilities=List.of("START","TRANSFORM","VALIDATION","DECISION","DELAY","PARALLEL","JOIN","COMPENSATION","END","FLAKY");
    final Path health=Path.of(env("WORKER_HEALTH_FILE",System.getProperty("java.io.tmpdir")+"/aegis-"+id+".health"));
    Worker()throws Exception{
        var fromEnv=System.getenv("WORKER_SECRET");secret=fromEnv==null?Files.readString(Path.of(env("WORKER_SECRET_FILE","/run/aegis/worker.secret"))).strip():fromEnv;
        if(secret.length()<32)throw new IllegalArgumentException("Worker credential is too short");
    }
    static String env(String key,String fallback){return System.getenv().getOrDefault(key,fallback);}
    static int bounded(String key,int fallback,int max){int n=Integer.parseInt(env(key,""+fallback));if(n<1||n>max)throw new IllegalArgumentException(key+" out of range");return n;}
    static class LostLease extends Exception {}
    Map<String,Object> post(String route,Object payload)throws Exception{
        var builder=HttpRequest.newBuilder(URI.create(endpoint+route));
        var context=io.opentelemetry.api.trace.Span.current().getSpanContext();
        if(context.isValid())builder.header("traceparent","00-"+context.getTraceId()+"-"+context.getSpanId()+"-"+context.getTraceFlags().asHex());
        var request=builder.timeout(Duration.ofSeconds(4)).header("Content-Type","application/json")
            .header("Authorization","Bearer "+secret).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
        var r=http.send(request,HttpResponse.BodyHandlers.ofString());if(r.statusCode()==409)throw new LostLease();
        if(r.statusCode()/100!=2)throw new java.io.IOException("Control API "+route+" returned "+r.statusCode());
        return r.body().isBlank()?Map.of():json.readValue(r.body(),new TypeReference<>(){});
    }
    void heartbeat(boolean draining)throws Exception{post("heartbeat",Map.of("worker",id,"slots",slots,"cpu",cpu,"memoryMb",memory,"capabilities",capabilities,"draining",draining));Files.writeString(health,Instant.now().toString());}
    void execute(Map<String,Object> claim){
        var report=new LinkedHashMap<String,Object>();for(String k:List.of("run","node","worker","fence"))report.put(k,claim.get(k));
        var span=tracing.start(claim);
        try(var scope=span.makeCurrent()){post("start",report);
            if(Boolean.TRUE.equals(claim.get("duplicateStart"))){try{post("start",report);throw new IllegalStateException("Duplicate start was accepted");}catch(LostLease expected){/* The original start owns this attempt. */}}
            long duration=((Number)claim.get("durationMs")).longValue();
            long renewEvery=Math.max(250,((Number)claim.get("leaseSeconds")).longValue()*1000/3);
            long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(duration);
            while(System.nanoTime()<end){long remaining=TimeUnit.NANOSECONDS.toMillis(end-System.nanoTime());Thread.sleep(Math.min(renewEvery,Math.max(1,remaining)));
                if(System.nanoTime()<end)post("renew",report);}
            var output=handle(claim);report.put("output",output);report.put("success",!(claim.get("type").equals("FLAKY")&&((Number)claim.get("attempt")).intValue()==1));post("complete",report);
        }catch(LostLease lost){System.out.println("Lease released by control plane for "+claim.get("node"));}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        catch(Exception e){System.err.println("Attempt interrupted: "+e.getClass().getSimpleName()+"; lease recovery will reconcile");}
        finally{span.end();permits.release();}
    }
    Map<String,Object> handle(Map<String,Object> task)throws Exception{
        String type=(String)task.get("type");
        var data=json.convertValue(task.getOrDefault("input",List.of(4,7,12)),new TypeReference<List<Integer>>(){});
        var output=new LinkedHashMap<String,Object>();
        switch(type){
            case "TRANSFORM"->{data=data.stream().distinct().sorted().toList();output.put("sum",data.stream().mapToLong(Integer::longValue).sum());
                output.put("checksum",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(data))));}
            case "VALIDATION"->output.put("valid",data.stream().allMatch(i->i>=0&&i<=100000));
            case "DECISION"->output.put("decision",task.get("decision") instanceof Boolean choice?choice:data.stream().anyMatch(i->i>=10));
            case "COMPENSATION"->output.put("compensated",true);
            case "START","END","DELAY","PARALLEL","JOIN","FLAKY"->output.put("processedMs",task.get("durationMs"));
            default->throw new IllegalArgumentException("Handler unavailable");
        }
        output.put("records",data.size());output.put("data",data);return output;
    }
    void run()throws Exception{
        Runtime.getRuntime().addShutdownHook(new Thread(()->{stopping.set(true);try{heartbeat(true);}catch(Exception e){System.err.println("Drain heartbeat unavailable");}handlers.shutdown();
            try{if(!handlers.awaitTermination(5,TimeUnit.SECONDS))handlers.shutdownNow();Files.deleteIfExists(health);tracing.close();}catch(Exception e){handlers.shutdownNow();}}));
        long nextHeartbeat=0;int failures=0;
        while(!stopping.get()){
            try{if(System.nanoTime()>=nextHeartbeat){heartbeat(false);nextHeartbeat=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);}
                boolean assigned=false;
                if(permits.tryAcquire()){
                    try{var claim=post("claim",Map.of("worker",id));
                        if(!claim.isEmpty()){handlers.submit(()->execute(claim));assigned=true;}
                    }finally{if(!assigned)permits.release();}
                }
                failures=0;if(!assigned)Thread.sleep(200);
            }catch(Exception e){if(stopping.get())break;failures=Math.min(failures+1,5);System.err.println("Control plane unavailable: "+e.getMessage());Thread.sleep(Math.min(5000,200L<<failures));nextHeartbeat=0;}
        }
    }
    public static void main(String[] args)throws Exception{new Worker().run();}
}
