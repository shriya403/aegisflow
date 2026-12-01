package dev.aegisflow.security;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
public record Identity(UUID tenant,UUID user,String username,String role,boolean demo){
    public void allow(String... roles){if(!role.equals("PLATFORM_ADMIN")&&!role.equals("TENANT_ADMIN")&&!List.of(roles).contains(role))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Insufficient workspace role");}
}
