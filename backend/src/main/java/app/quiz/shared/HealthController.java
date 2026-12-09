package app.quiz.shared;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    @GetMapping("/api/v1/health")
    public HealthResponse health() {
        return new HealthResponse(new HealthData("UP"), UUID.randomUUID().toString());
    }

    public record HealthResponse(HealthData data, String requestId) {}

    public record HealthData(String status) {}
}
