package dev.aegisflow.workflow;

import java.util.*;
import jakarta.validation.constraints.*;

public final class Graph {
    private Graph() {}
    public enum Type { START, TRANSFORM, VALIDATION, DECISION, DELAY, PARALLEL, JOIN, APPROVAL, COMPENSATION, END, FLAKY }
    public record Node(String id, Type type, Integer durationMs, Integer priority, Integer maxAttempts, Integer timeoutMs, Integer cpu, Integer memoryMb, Boolean decision, Double x, Double y) {
        public int duration(){return durationMs==null?450:durationMs;}
        public int rank(){return priority==null?5:priority;}
        public int attempts(){return maxAttempts==null?3:maxAttempts;}
        public int timeout(){return timeoutMs==null?30000:timeoutMs;}
        public int cores(){return cpu==null?1:cpu;}
        public int memory(){return memoryMb==null?64:memoryMb;}
    }
    public record Edge(String from,String to,Boolean when) {}
    public record Definition(@NotBlank @Size(max=96) String name,@NotNull @Size(min=1,max=128) List<Node> nodes,@NotNull @Size(max=512) List<Edge> edges) {}
    public record Analysis(List<String> order,List<List<String>> layers,Map<String,Long> remainingMs,List<String> criticalPath,long estimatedMs) {}
    public static Analysis analyze(Definition d) {
        require(d!=null && d.name()!=null && !d.name().isBlank() && d.name().length()<=96,"A workflow needs a name of up to 96 characters");
        require(d.nodes()!=null && !d.nodes().isEmpty() && d.nodes().size()<=128 && d.edges()!=null && d.edges().size()<=512,"Use 1–128 tasks and at most 512 edges");
        Map<String,Node> nodes=new LinkedHashMap<>();
        Map<String,List<String>> out=new LinkedHashMap<>();
        Map<String,Integer> indegree=new LinkedHashMap<>();
        for(Node n:d.nodes()) {
            require(n!=null && n.type()!=null && n.id()!=null && n.id().matches("[A-Za-z][A-Za-z0-9_-]{0,47}"),"Invalid node identifier or handler");
            require(nodes.put(n.id(),n)==null,"Duplicate node "+n.id());
            require(n.duration()>=0 && n.duration()<=120000 && n.timeout()>=100 && n.timeout()<=180000 && n.rank()>=0 && n.rank()<=100 && n.attempts()>=1 && n.attempts()<=8 && n.cores()>=1 && n.cores()<=16 && n.memory()>=1 && n.memory()<=16384,"Resource, duration, priority or retry bound exceeded on "+n.id());
            out.put(n.id(),new ArrayList<>()); indegree.put(n.id(),0);
        }
        Set<Edge> unique=new HashSet<>(); Set<List<String>> pairs=new HashSet<>();
        for(Edge e:d.edges()) {
            require(e!=null && nodes.containsKey(e.from()) && nodes.containsKey(e.to()),"Edge references an unknown node");
            require(unique.add(e) && pairs.add(List.of(e.from(),e.to())),"Duplicate edge");
            require(e.when()==null || nodes.get(e.from()).type()==Type.DECISION,"Conditional edges require a decision source");
            out.get(e.from()).add(e.to()); indegree.merge(e.to(),1,Integer::sum);
        }
        Set<String> visited=new HashSet<>(); LinkedHashSet<String> path=new LinkedHashSet<>();
        for(String id:nodes.keySet()) visit(id,out,visited,path);
        var ready=new ArrayDeque<String>(); indegree.forEach((id,n)->{if(n==0) ready.add(id);});
        var order=new ArrayList<String>(); var layers=new ArrayList<List<String>>();
        while(!ready.isEmpty()){
            var layer=new ArrayList<String>();
            for(int i=ready.size();i>0;i--){String id=ready.remove(); order.add(id);layer.add(id);
                for(String dest:out.get(id)) if(indegree.merge(dest,-1,Integer::sum)==0) ready.add(dest);}
            layers.add(layer);
        }
        Map<String,Long> remaining=new LinkedHashMap<>(); Map<String,String> next=new HashMap<>();
        for(String id:order.reversed()){
            long best=0; for(String dest:out.get(id)) if(!next.containsKey(id)||remaining.get(dest)>best){best=remaining.get(dest);next.put(id,dest);}
            remaining.put(id,nodes.get(id).duration()+best);
        }
        String start=order.stream().max(Comparator.comparingLong(remaining::get)).orElseThrow();
        var critical=new ArrayList<String>(); for(String cur=start;cur!=null;cur=next.get(cur))critical.add(cur);
        return new Analysis(order,layers,remaining,critical,remaining.get(start));
    }
    public static Set<String> reachable(Definition d,String source) {
        var out=new HashMap<String,List<String>>(); d.nodes().forEach(n->out.put(n.id(),new ArrayList<>()));d.edges().forEach(e->out.get(e.from()).add(e.to()));
        require(out.containsKey(source),"Unknown source");var seen=new LinkedHashSet<String>();var queue=new ArrayDeque<String>();queue.add(source);
        while(!queue.isEmpty()){String cur=queue.remove();for(String next:out.get(cur)) if(seen.add(next)) queue.add(next);}return seen;
    }
    private static void visit(String id,Map<String,List<String>> out,Set<String> visited,LinkedHashSet<String> path){
        if(path.contains(id)){var cycle=new ArrayList<>(path);cycle=new ArrayList<>(cycle.subList(cycle.indexOf(id),cycle.size()));cycle.add(id);throw new IllegalArgumentException("Cycle: "+String.join(" → ",cycle));}
        if(!visited.add(id))return;
        path.add(id);for(String dest:out.get(id))visit(dest,out,visited,path);path.remove(id);
    }
    private static void require(boolean ok,String message){if(!ok)throw new IllegalArgumentException(message);}
}
