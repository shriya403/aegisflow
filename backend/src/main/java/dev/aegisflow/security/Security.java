package dev.aegisflow.security;
import dev.aegisflow.persistence.Db;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.security.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.http.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
public class Security {
    public static String digest(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
    @Bean BCryptPasswordEncoder passwords(){return new BCryptPasswordEncoder(12);}
    @Bean SecurityFilterChain chain(HttpSecurity http,Db db,@Value("${worker.secret}") String secret,@Value("${prometheus.token:}") String monitor) throws Exception {
        if(secret.length()<32)throw new IllegalStateException("A 32-character worker secret is required");
        var filter=new OncePerRequestFilter(){
            private final Map<String,int[]> limits=new HashMap<>();
            synchronized boolean limited(String key,int max){
                int minute=(int)(System.currentTimeMillis()/60000);
                if(limits.size()>4096)limits.entrySet().removeIf(e->e.getValue()[0]!=minute);
                if(limits.size()>8192&&!limits.containsKey(key))return true;
                var count=limits.computeIfAbsent(key,k->new int[]{minute,0});if(count[0]!=minute){count[0]=minute;count[1]=0;}return ++count[1]>max;
            }
            protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)throws IOException,ServletException{
                var path=req.getRequestURI();res.setHeader("X-Request-Id",UUID.randomUUID().toString());
                if(!Set.of("GET","HEAD","OPTIONS").contains(req.getMethod()) && (req.getContentType()==null || !req.getContentType().toLowerCase(Locale.ROOT).startsWith("application/json"))){error(res,415,"JSON required");return;}
                if(path.startsWith("/internal/")||path.equals("/actuator/prometheus")){
                    String value=req.getHeader("Authorization");
                    if(path.equals("/actuator/prometheus")&&monitor.length()>=32&&value!=null&&MessageDigest.isEqual(("Bearer "+monitor).getBytes(StandardCharsets.UTF_8),value.getBytes(StandardCharsets.UTF_8)))auth("monitor","MONITOR");
                    if(value!=null&&MessageDigest.isEqual(("Bearer "+secret).getBytes(StandardCharsets.UTF_8),value.getBytes(StandardCharsets.UTF_8)))auth("worker","WORKER");
                } else {
                    boolean guest=path.equals("/api/v1/auth/demo")||path.equals("/api/v1/auth/login");
                    if(limited(req.getRemoteAddr()+(guest?"/entry":"/api"),guest?40:2400)){res.setHeader("Retry-After","60");error(res,429,"Rate limit exceeded");return;}
                    if(req.getCookies()!=null)for(Cookie c:req.getCookies())if(c.getName().equals("aegis_session")){
                        var ids=db.rows("select s.tenant_id,s.user_id,u.username,m.role,t.demo from sessions s join users u on u.id=s.user_id join tenants t on t.id=s.tenant_id join tenant_memberships m on m.user_id=s.user_id and m.tenant_id=s.tenant_id where s.digest=? and s.expires_at>now()",digest(c.getValue()));
                        if(!ids.isEmpty()){var m=ids.getFirst();auth(new Identity((UUID)m.get("tenant_id"),(UUID)m.get("user_id"),(String)m.get("username"),(String)m.get("role"),(boolean)m.get("demo")),"USER");}break;
                    }
                }chain.doFilter(req,res);
            }
            private void auth(Object principal,String role){SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal,null,List.of(new SimpleGrantedAuthority("ROLE_"+role))));}
        };
        return http.csrf(c->c.disable()).cors(c->c.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .requestCache(c->c.disable()).exceptionHandling(e->e.authenticationEntryPoint((a,b,c)->error(b,401,"Sign in required")).accessDeniedHandler((a,b,c)->error(b,403,"Access denied")))
            .authorizeHttpRequests(a->a.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ASYNC,jakarta.servlet.DispatcherType.ERROR).permitAll().requestMatchers("/actuator/health","/actuator/health/**","/api/v1/auth/demo","/api/v1/auth/login","/swagger-ui/**","/swagger-ui.html","/v3/api-docs/**","/error").permitAll()
                .requestMatchers("/actuator/prometheus").hasAnyRole("MONITOR","WORKER").requestMatchers("/internal/**").hasRole("WORKER").requestMatchers("/api/**").hasRole("USER").anyRequest().denyAll())
            .addFilterBefore(filter,UsernamePasswordAuthenticationFilter.class).build();
    }
    static void error(HttpServletResponse res,int status,String message)throws IOException{res.setStatus(status);res.setContentType("application/json");res.getWriter().write("{\"error\":\""+message+"\"}");}
}
