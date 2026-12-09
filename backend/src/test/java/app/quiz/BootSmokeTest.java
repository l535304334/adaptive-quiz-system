package app.quiz;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BootSmokeTest {
    @Autowired
    private TestRestTemplate client;

    @Test
    void healthReturnsOnlyThePublicContract() {
        ResponseEntity<JsonNode> response = client.getForEntity("/api/v1/health", JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.isObject()).isTrue();
        assertThat(body.size()).isEqualTo(2);
        assertThat(body.path("requestId").isTextual()).isTrue();
        assertThat(body.path("requestId").textValue()).isNotBlank();
        JsonNode data = body.path("data");
        assertThat(data.isObject()).isTrue();
        assertThat(data.size()).isEqualTo(1);
        assertThat(data.path("status").textValue()).isEqualTo("UP");
    }

    @Test
    void anonymousCsrfSetsAnHttpOnlySameSiteSessionCookie() {
        ResponseEntity<JsonNode> response = client.getForEntity("/api/v1/auth/csrf", JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().path("data").path("token").asText()).isNotBlank();
        assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE)).anySatisfy(cookie -> {
            assertThat(cookie).startsWith("JSESSIONID=").contains("HttpOnly", "SameSite=Lax");
        });
    }
}
