package dev.aegisflow.workflow;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class GraphTest {
    Graph.Node node(String id,int ms){return new Graph.Node(id,Graph.Type.DELAY,ms,null,null,null,null,null,null,null,null);}
    Graph.Edge edge(String source,String target){return new Graph.Edge(source,target,null);}
    Graph.Definition graph(List<Graph.Node> nodes,Graph.Edge... edges){return new Graph.Definition("Research DAG",nodes,List.of(edges));}
    @Test void reportsParallelLayersAndLongestRemainingPath(){
        var d=graph(List.of(node("start",2),node("shorter",3),node("longer",7),node("finish",1)),edge("start","shorter"),edge("start","longer"),edge("shorter","finish"),edge("longer","finish"));
        var a=Graph.analyze(d);
        assertEquals(List.of(List.of("start"),List.of("shorter","longer"),List.of("finish")),a.layers());
        assertEquals(10L,a.estimatedMs());assertEquals(List.of("start","longer","finish"),a.criticalPath());
        assertEquals(Set.of("shorter","longer","finish"),Graph.reachable(d,"start"));
    }
    @Test void acceptsDisconnectedComponents(){var a=Graph.analyze(graph(List.of(node("left",2),node("right",4))));assertEquals(1,a.layers().size());assertEquals(List.of("right"),a.criticalPath());}
    @Test void reportsSelfCycle(){assertTrue(assertThrows(IllegalArgumentException.class,()->Graph.analyze(graph(List.of(node("x",1)),edge("x","x")))).getMessage().contains("x → x"));}
    @Test void reportsACyclePathWhenMultipleCyclesExist(){
        var d=graph(List.of(node("a",1),node("b",1),node("c",1),node("d",1)),edge("a","b"),edge("b","a"),edge("c","d"),edge("d","c"));
        assertTrue(assertThrows(IllegalArgumentException.class,()->Graph.analyze(d)).getMessage().contains("a → b → a"));}
    @Test void rejectsDanglingEdges(){assertThrows(IllegalArgumentException.class,()->Graph.analyze(graph(List.of(node("a",2)),edge("a","missing"))));}
    @Test void rejectsDuplicateTasksAndEdges(){assertThrows(IllegalArgumentException.class,()->Graph.analyze(graph(List.of(node("a",1),node("a",2)))));
        assertThrows(IllegalArgumentException.class,()->Graph.analyze(graph(List.of(node("a",1),node("b",1)),edge("a","b"),edge("a","b"))));}
    @Test void conditionalRoutesMustStartAtDecisions(){assertThrows(IllegalArgumentException.class,()->Graph.analyze(graph(List.of(node("a",1),node("b",1)),new Graph.Edge("a","b",true))));}
    @Test void enforcesLimits(){assertThrows(IllegalArgumentException.class,()->Graph.analyze(graph(List.of(node("tooSlow",120001)))));
        var large=java.util.stream.IntStream.range(0,129).mapToObj(i->node("task"+i,1)).toList();assertThrows(IllegalArgumentException.class,()->Graph.analyze(graph(large)));}
}
