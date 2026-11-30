package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Runs account and cloud-save requests against a real server on a random port. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "ALLOWED_ORIGINS=http://localhost:5173",
    "BREACH_CHECK=off",
    "AUTH_LIMIT_PER_MINUTE=1000"
})
class ServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String PASSWORD = "space-rocks-safe-2026";

    @LocalServerPort
    int port;

    record Reply(int status, String text) {
        JsonNode json() throws Exception {
            return JSON.readTree(text);
        }
    }

    private Reply call(String method, String path, String token, Object body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        request.method(method, body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), response.body());
    }

    @Test
    void accountCloudSavesAndRevisionChecksWork() throws Exception {
        String username = "save_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 7);
        Reply registration = call("POST", "/api/auth/register", null,
            Map.of("username", username, "password", PASSWORD, "accepted", true));
        assertEquals(200, registration.status());
        String token = registration.json().get("token").asText();

        assertEquals(404, call("GET", "/api/save", token, null).status());
        Map<String, Object> initial = new LinkedHashMap<>();
        initial.put("v", 4);
        initial.put("money", 60);
        initial.put("lifetime", 0);
        initial.put("sector", 0);
        initial.put("sectorEarned", 0);
        initial.put("levels", Map.of("cannon", 0));
        initial.put("won", false);
        initial.put("objectiveProgress", List.of(0, 0, 0, 0, 0, 0));
        initial.put("completedObjectives", List.of());
        initial.put("selectedWeapon", "miner");
        initial.put("discoveries", List.of("kuiper-morrow-wreck"));

        Reply first = call("PUT", "/api/save", token, Map.of("save", initial, "revision", 0));
        assertEquals(200, first.status());
        assertEquals(1, first.json().get("revision").asInt());
        Reply loaded = call("GET", "/api/save", token, null);
        assertEquals(200, loaded.status());
        assertEquals("kuiper-morrow-wreck", loaded.json().get("save").get("discoveries").get(0).asText());
        assertEquals("miner", loaded.json().get("save").get("selectedWeapon").asText());

        assertEquals(400, call("PUT", "/api/save", token,
            Map.of("save", Map.of("v", 4, "discoveries", "invalid"), "revision", 1)).status());
        assertEquals(409, call("PUT", "/api/save", token, Map.of("save", initial, "revision", 0)).status());

        Map<String, Object> expedition = new LinkedHashMap<>(initial);
        expedition.put("v", 5);
        expedition.put("company", Map.of("claims", 3));
        expedition.put("run", null);
        assertEquals(200, call("PUT", "/api/save", token, Map.of("save", expedition, "revision", 1)).status());
    }

    @Test
    void multiplayerRoutesAreNoLongerAvailable() throws Exception {
        assertEquals(404, call("GET", "/api/pvp/stats", null, null).status());
        assertEquals(404, call("GET", "/api/pvp/leaderboard", null, null).status());
        assertEquals(404, call("GET", "/ws", null, null).status());
    }
}
