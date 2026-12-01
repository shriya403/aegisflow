package dev.aegisflow;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
@SpringBootApplication @EnableScheduling
public class ControlPlane {
    public static void main(String[] args) { SpringApplication.run(ControlPlane.class, args); }
}
