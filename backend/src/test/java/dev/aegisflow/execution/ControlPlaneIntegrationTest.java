package dev.aegisflow.execution;

import com.fasterxml.jackson.databind.*;
import dev.aegisflow.persistence.Db;
import jakarta.servlet.http.Cookie;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties={"aegis.demo=true","aegis.secure-cookie=false"})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker=true)
class ControlPlaneIntegrationTest {
    @Container static final PostgreSQLContainer<?> dbContainer=new PostgreSQLContainer<>("postgres:16-alpine");
    static final String fleet=UUID.randomUUID().toString();
    @DynamicPropertySource static void dbProperties(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",dbContainer::getJdbcUrl);r.add("spring.datasource.username",dbContainer::getUsername);
        r.add("spring.datasource.password",dbContainer::getPassword);r.add("worker.secret",()->fleet);
    }
    @Autowired MockMvc mvc;@Autowired ObjectMapper json;@Autowired Db db;
    Cookie session;
    @BeforeEach void demo() throws Exception{
        var response=mvc.perform(post("/api/v1/auth/demo").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isOk()).andReturn().getResponse();
        String value=response.getHeader("Set-Cookie").split(";")[0].substring("aegis_session=".length());session=new Cookie("aegis_session",value);
    }
    JsonNode call(MockHttpServletRequestBuilder request,Object body,int expected)throws Exception{
        request.contentType(MediaType.APPLICATION_JSON).cookie(session);if(body!=null)request.content(json.writeValueAsBytes(body));
        var response=mvc.perform(request).andExpect(status().is(expected)).andReturn().getResponse();return response.getContentAsString().isBlank()?json.nullNode():json.readTree(response.getContentAsString());
    }
    Map<String,Object> transform(){return Map.of("name","Batch processing","nodes",List.of(Map.of("id","sort","type","TRANSFORM","durationMs",0)),"edges",List.of());}
    JsonNode worker(String action,Object body,int expected)throws Exception{return call(post("/internal/workers/"+action).header("Authorization","Bearer "+fleet),body,expected);}
    @Test void retriesOfUnversionedCommandsKeepOriginalSnapshotAfterEdit()throws Exception{
        var w=call(post("/api/v1/workflows"),transform(),200).get("id").asText();String uri="/api/v1/workflows/"+w+"/run";
        var input=Map.of("input",List.of(5,1,5));var run=call(post(uri).header("Idempotency-Key","submission"),input,200);
        call(put("/api/v1/workflows/"+w+"?baseVersion=1"),transform(),200);
        var retry=call(post(uri).header("Idempotency-Key","submission"),input,200);assertEquals(run.get("id"),retry.get("id"));assertEquals(1,retry.get("version").asInt());
        call(post(uri).header("Idempotency-Key","submission"),Map.of("input",List.of(2)),409);
        assertEquals(2,db.sql.queryForObject("select count(*) from workflow_nodes where workflow_id=?",Integer.class,UUID.fromString(w)));
        call(post("/api/v1/executions/"+run.get("id").asText()+"/cancel"),Map.of(),200);
    }
    @Test void claimPublishesTenantScopedOutputAndRejectsStaleFence()throws Exception{
        var w=call(post("/api/v1/workflows"),transform(),200).get("id").asText();var run=call(post("/api/v1/workflows/"+w+"/run"),Map.of("input",List.of(9,3,9)),200);
        worker("heartbeat",Map.of("worker","test-agent","slots",1,"cpu",1,"memoryMb",256,"capabilities",List.of("TRANSFORM")),200);
        var claim=worker("claim",Map.of("worker","test-agent"),200);assertEquals(run.get("id"),claim.get("run"));assertEquals("[9,3,9]",claim.get("input").toString());
        var report=new LinkedHashMap<String,Object>();for(String k:List.of("run","node","worker","fence"))report.put(k,claim.get(k).asText());
        worker("start",report,204);worker("start",report,409);
        report.put("success",true);report.put("output",Map.of("data",List.of(3,9),"sum",12,"ignored","private-field"));
        worker("complete",report,204);worker("complete",report,409);
        var snapshot=call(get("/api/v1/executions/"+run.get("id").asText()),null,200);assertEquals("SUCCEEDED",snapshot.get("status").asText());
        assertEquals("[3,9]",snapshot.at("/tasks/0/output/data").toString());assertFalse(snapshot.toString().contains("private-field"));
        assertEquals(1,snapshot.get("attempts").size());
    }
    @Test void workspaceSwitchRotatesCookieAndScopesQueries()throws Exception{
        var org=call(post("/api/v1/auth/workspaces"),Map.of("name","Research"),200);
        var response=mvc.perform(post("/api/v1/auth/switch").cookie(session).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("tenant",org.get("id").asText())))).andExpect(status().isOk()).andReturn().getResponse();
        assertNotNull(response.getHeader("Set-Cookie"));call(get("/api/v1/auth/me"),null,401);
    }
}
