package dev.aegisflow.security;
import java.util.*;
import java.security.SecureRandom;
import java.time.Duration;
import dev.aegisflow.persistence.Db;
import dev.aegisflow.workflow.Definitions;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
@RestController @RequestMapping("/api/v1/auth")
public class Accounts {
    private static final Set<String> ROLES=Set.of("TENANT_ADMIN","WORKFLOW_DESIGNER","OPERATOR","APPROVER","VIEWER");
    private final Db db;private final Definitions defs;private final BCryptPasswordEncoder encoder;
    private final boolean demo,secure; private final SecureRandom random=new SecureRandom(); private final String dummy;
    Accounts(Db db,Definitions defs,BCryptPasswordEncoder encoder,@Value("${aegis.demo}")boolean demo,@Value("${aegis.secure-cookie}")boolean secure){
        this.db=db;this.defs=defs;this.encoder=encoder;this.demo=demo;this.secure=secure;dummy=encoder.encode(UUID.randomUUID().toString());
    }
    @Bean ApplicationRunner bootstrap(@Value("${ADMIN_USERNAME:}")String username,@Value("${ADMIN_PASSWORD:}")String password,org.springframework.transaction.support.TransactionTemplate tx){
        return args->{if(username.isBlank()&&password.isBlank())return;valid(username,password);
            tx.executeWithoutResult(s->{db.sql.queryForList("select pg_advisory_xact_lock(50442)");if(!db.rows("select id from users where username=?",username).isEmpty())return;
                UUID tenant=tenant("Operations",false);Identity me=user(tenant,username,password,"PLATFORM_ADMIN",false);defs.seed(me);});};
    }
    UUID tenant(String name,boolean demo){var id=UUID.randomUUID();db.sql.update("insert into tenants(id,name,demo) values(?,?,?)",id,name,demo);return id;}
    Identity user(UUID t,String name,String password,String role,boolean demoWorkspace){var id=UUID.randomUUID();
        db.sql.update("insert into users values(?,?,?,?)",id,name,password==null?null:encoder.encode(password),name);db.sql.update("insert into tenant_memberships values(?,?,?)",t,id,role);return new Identity(t,id,name,role,demoWorkspace);}
    void valid(String name,String pass){if(name==null||!name.matches("[A-Za-z0-9_.@-]{3,64}")||pass==null||pass.length()<12||pass.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)throw new IllegalArgumentException("Use a valid username and a password of 12–72 bytes");}
    Identity session(Identity me,HttpServletResponse res){byte[] bytes=new byte[32];random.nextBytes(bytes);String token=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.sql.update("insert into sessions values(?,?,?,now()+interval '30 minutes')",Security.digest(token),me.tenant(),me.user());cookie(res,token,1800);db.audit(me.tenant(),me.username(),"SESSION_CREATED","Workspace access");return me;}
    void cookie(HttpServletResponse res,String token,int seconds){res.addHeader("Set-Cookie",ResponseCookie.from("aegis_session",token).httpOnly(true).sameSite("Strict").secure(secure).path("/").maxAge(Duration.ofSeconds(seconds)).build().toString());}
    @PostMapping("/demo") @Transactional public Identity demo(HttpServletResponse res){if(!demo)throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Demo workspaces disabled");UUID t=tenant("Demo workspace",true);
        var me=user(t,"demo-"+t.toString().substring(0,12),null,"TENANT_ADMIN",true);defs.seed(me);return session(me,res);}
    public record Login(String username,String password) {}
    @PostMapping("/login") @Transactional public Identity login(@RequestBody Login request,HttpServletResponse res){
        if(request.password()==null||request.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid credentials");
        var rows=db.rows("select u.id,u.password_hash,m.role,m.tenant_id,t.demo from users u join tenant_memberships m on m.user_id=u.id join tenants t on t.id=m.tenant_id where u.username=?",request.username());
        String hash=rows.isEmpty()?null:(String)rows.getFirst().get("password_hash");boolean ok=encoder.matches(request.password(),hash==null?dummy:hash);
        if(!ok||hash==null)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid credentials");var r=rows.getFirst();
        return session(new Identity((UUID)r.get("tenant_id"),(UUID)r.get("id"),request.username(),(String)r.get("role"),(boolean)r.get("demo")),res);
    }
    @GetMapping("/me") public Identity me(@AuthenticationPrincipal Identity me){return me;}
    @PostMapping("/logout") public void logout(@CookieValue("aegis_session")String token,HttpServletResponse res){db.sql.update("delete from sessions where digest=?",Security.digest(token));cookie(res,"",0);}
    public record Member(String username,String password,String role) {}
    @PostMapping("/members") @Transactional public Map<String,Object> member(@AuthenticationPrincipal Identity me,@RequestBody Member member){me.allow();valid(member.username(),member.password());if(member.role()==null||!ROLES.contains(member.role()))throw new IllegalArgumentException("Unsupported role");
        if(!db.rows("select id from users where username=?",member.username()).isEmpty())throw new ResponseStatusException(HttpStatus.CONFLICT,"Username unavailable");
        var created=user(me.tenant(),member.username(),member.password(),member.role(),me.demo());db.audit(me.tenant(),me.username(),"MEMBER_CREATED",member.username());return Map.of("user",created.user(),"role",created.role());}
}
