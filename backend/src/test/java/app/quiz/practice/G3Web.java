package app.quiz.practice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Loopback client for the G3 test application. */
final class G3Web {
    private static final String API = "/api/v1";
    private static final String CSRF_HEADER = "X-CSRF-TOKEN";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final URI origin;
    private final Duration timeout;

    G3Web(int port) {
        this(port, Duration.ofSeconds(20));
    }

    G3Web(int port, Duration timeout) {
        if (port <= 0 || port > 65535 || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Invalid G3 HTTP port or deadline");
        }
        this.origin = URI.create("http://127.0.0.1:" + port);
        this.timeout = timeout;
    }

    Client learner(String code) throws IOException {
        return learner(code, UUID.randomUUID().toString());
    }

    Client learner(String code, String password) throws IOException {
        Client client = anonymous();
        String body = credentials(code, password);
        long registered = actor(client.post("/auth/register", null, body).requireStatus(201), code);
        long loggedIn = client.login(code, body);
        if (registered != loggedIn) {
            throw new IOException("G3 registration and login returned different user IDs");
        }
        return client;
    }

    Client existing(String code, String password) throws IOException {
        Client client = anonymous();
        client.login(code, credentials(code, password));
        return client;
    }

    Client anonymous() {
        return new Client();
    }

    private static String credentials(String code, String password) {
        return JSON.createObjectNode().put("accountCode", code).put("password", password).toString();
    }

    private static long actor(JsonNode data, String code) throws IOException {
        String id = data.path("userId").textValue();
        if (!code.equals(data.path("accountCode").textValue()) || !"LEARNER".equals(data.path("role").textValue())
                || id == null || !id.matches("[1-9][0-9]{0,18}")) {
            throw new IOException("G3 authentication returned an unexpected learner identity");
        }
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException invalid) {
            throw new IOException("G3 authentication returned an out-of-range user ID");
        }
    }

    final class Client {
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER))
                .proxy(ProxySelector.of(null))
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout)
                .build();
        private volatile String csrf;
        private long userId;

        long userId() {
            if (userId == 0) {
                throw new IllegalStateException("G3 HTTP client has no authenticated learner");
            }
            return userId;
        }

        Response get(String path) throws IOException {
            return send(request(path).GET().build());
        }

        Response post(String path, String key, String json) throws IOException {
            String token = csrf;
            if (token == null) {
                token = loadCsrf();
            }
            return send(postRequest(path, key, json).header(CSRF_HEADER, token).build());
        }

        Response postWithoutCsrf(String path, String key, String json) throws IOException {
            return send(postRequest(path, key, json).build());
        }

        private long login(String code, String body) throws IOException {
            userId = actor(post("/auth/login", null, body).requireStatus(200), code);
            csrf = null;
            loadCsrf();
            return userId;
        }

        private synchronized String loadCsrf() throws IOException {
            if (csrf == null) {
                JsonNode data = get("/auth/csrf").requireStatus(200);
                String token = data.path("token").textValue();
                if (!CSRF_HEADER.equalsIgnoreCase(data.path("headerName").textValue())
                        || token == null || !token.matches("[a-zA-Z0-9_=-]+")) {
                    throw new IOException("G3 authentication returned an invalid CSRF envelope");
                }
                csrf = token;
            }
            return csrf;
        }

        private HttpRequest.Builder request(String path) {
            if (!path.matches("/[A-Za-z0-9_/-]+") || path.startsWith("//")) {
                throw new IllegalArgumentException("G3 HTTP requests require an API path");
            }
            return HttpRequest.newBuilder(origin.resolve(path.startsWith(API + "/") ? path : API + path))
                    .timeout(timeout).header("Accept", "application/json");
        }

        private HttpRequest.Builder postRequest(String path, String key, String json) {
            var request = request(path).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            return request;
        }

        private Response send(HttpRequest request) throws IOException {
            long start = System.nanoTime();
            var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
            HttpResponse<byte[]> response;
            try {
                response = pending.get(timeout.toNanos() - (System.nanoTime() - start), TimeUnit.NANOSECONDS);
            } catch (TimeoutException expired) {
                pending.cancel(true);
                throw new TransportFailure(true, since(start));
            } catch (InterruptedException interrupted) {
                pending.cancel(true);
                Thread.currentThread().interrupt();
                throw new IOException("G3 HTTP request was interrupted");
            } catch (ExecutionException failed) {
                throw new TransportFailure(failed.getCause() instanceof HttpTimeoutException, since(start));
            }
            Duration elapsed = since(start);
            if (elapsed.compareTo(timeout) >= 0) {
                throw new TransportFailure(true, elapsed);
            }
            return decode(response, elapsed);
        }
    }

    private static Duration since(long start) {
        return Duration.ofNanos(System.nanoTime() - start);
    }

    private static Response decode(HttpResponse<byte[]> response, Duration elapsed) throws IOException {
        int status = response.statusCode();
        JsonNode envelope;
        try {
            envelope = JSON.readTree(response.body());
        } catch (IOException invalid) {
            throw new IOException("G3 HTTP status " + status + " returned malformed JSON");
        }
        if (envelope == null || !envelope.isObject() || envelope.size() != 2) {
            throw new IOException("G3 HTTP status " + status + " returned an invalid response envelope");
        }
        String requestId = envelope.path("requestId").textValue();
        if (requestId == null || !requestId.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw new IOException("G3 HTTP status " + status + " returned an invalid request ID");
        }
        String code = null;
        if (status >= 200 && status < 300) {
            if (!envelope.has("data")) {
                throw new IOException("G3 HTTP success response omitted data, requestId=" + requestId);
            }
        } else {
            code = envelope.path("error").path("code").textValue();
            if (code == null || !code.matches("[A-Z][A-Z_0-9]{1,63}")) {
                throw new IOException("G3 HTTP failure response omitted a valid code, requestId=" + requestId);
            }
        }
        return new Response(status, envelope.path("data"), code, requestId, elapsed);
    }

    record Response(int status, JsonNode data, String code, String requestId, Duration elapsed) {
        JsonNode requireStatus(int expected) {
            if (status != expected || code != null) {
                throw new AssertionError("Expected G3 HTTP status " + expected + ", got " + this);
            }
            return data;
        }

        void requireError(int expectedStatus, String expectedCode) {
            if (status != expectedStatus || !expectedCode.equals(code)) {
                throw new AssertionError("Expected G3 HTTP " + expectedStatus + " " + expectedCode + ", got " + this);
            }
        }

        @Override
        public String toString() {
            return "HTTP " + status + (code == null ? "" : " " + code) + ", requestId=" + requestId;
        }
    }

    static final class TransportFailure extends IOException {
        private final boolean deadlineExceeded;
        private final Duration elapsed;

        private TransportFailure(boolean deadlineExceeded, Duration elapsed) {
            super(deadlineExceeded ? "G3 HTTP deadline exceeded" : "G3 HTTP transport failed");
            this.deadlineExceeded = deadlineExceeded;
            this.elapsed = elapsed;
        }

        boolean deadlineExceeded() {
            return deadlineExceeded;
        }

        Duration elapsed() {
            return elapsed;
        }
    }
}
