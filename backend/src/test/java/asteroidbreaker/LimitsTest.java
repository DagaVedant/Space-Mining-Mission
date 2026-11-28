package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Rate limits and socket caps. The server runs with one proxy in front (TRUSTED_PROXIES=1) and small socket caps,
 * and keeps the default 12 attempts a minute per client. Each test uses its own client addresses in X-Forwarded-For.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "ALLOWED_ORIGINS=http://localhost:5173", "BREACH_CHECK=off", "TRUSTED_PROXIES=1",
        "WS_MAX_SOCKETS=9", "WS_MAX_SOCKETS_PER_CLIENT=6", "WS_MAX_SOCKETS_PER_ACCOUNT=3"})
class LimitsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String PASSWORD = "space-rocks-safe-2026";
    private static final AtomicInteger NEXT = new AtomicInteger(1);
    // distinct for every run, so a second run against the same server process never meets old counters
    private static final int RUN = 1 + (int) Math.floorMod(System.nanoTime(), 200L);

    @LocalServerPort
    int port;

    @Autowired
    Store store;

    record Reply(int status, String text) {
        JsonNode json() throws Exception {
            return JSON.readTree(text);
        }

        String code() throws Exception {
            return json().path("code").asText(null);
        }
    }

    /** A fresh client address. */
    private static String address() {
        int n = NEXT.getAndIncrement();
        return "198.51." + RUN + "." + n;
    }

    private Reply call(String method, String path, Object body, String forwardedFor) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json");
        if (forwardedFor != null) request.header("X-Forwarded-For", forwardedFor);
        request.method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), response.body());
    }

    private Reply login(String username, String password, String from) throws Exception {
        return call("POST", "/api/auth/login", Map.of("username", username, "password", password), from);
    }

    private String register(String prefix) throws Exception {
        String name = prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Reply reply = call("POST", "/api/auth/register", Map.of("username", name, "password", PASSWORD, "accepted", true), address());
        assertEquals(200, reply.status(), reply.text());
        return name;
    }

    // item 19: per client

    @Test
    void aClientIsLimitedByTheEntryTheProxyAddedNotByWhatItSent() throws Exception {
        String client = address();
        String other = address();
        String via = "10.0.0.1, " + client;
        for (int i = 0; i < 12; i++) assertEquals(401, login("nobody_" + i, "wrong-password-xyz", via).status());
        Reply limited = login("nobody_x", "wrong-password-xyz", via);
        assertEquals(429, limited.status());
        assertEquals("rate_limited", limited.code());

        // changing the part the client controls does not help; another client is not affected
        assertEquals(429, login("nobody_y", "wrong-password-xyz", "203.0.113.77, " + client).status());
        assertEquals(429, login("nobody_y", "wrong-password-xyz", "1.2.3.4, 5.6.7.8, " + client).status());
        assertEquals(401, login("nobody_y", "wrong-password-xyz", other).status());
        assertEquals(401, login("nobody_y", "wrong-password-xyz", "9.9.9.9, " + other).status());
        // a request that did not come through the proxy has no entry to trust and falls back to the socket address
        assertEquals(401, login("nobody_y", "wrong-password-xyz", null).status());
    }

    @Test
    void registrationsAndPasswordChecksShareTheClientLimit() throws Exception {
        String client = address();
        for (int i = 0; i < 12; i++) {
            String name = "burst_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            assertEquals(200, call("POST", "/api/auth/register", Map.of("username", name, "password", PASSWORD + i, "accepted", true), client).status());
        }
        assertEquals(429, call("POST", "/api/auth/register",
            Map.of("username", "burst_late", "password", PASSWORD, "accepted", true), client).status());
        assertEquals(429, call("POST", "/api/auth/recover",
            Map.of("username", "x", "recoveryCode", "y", "newPassword", PASSWORD), client).status());
    }

    // item 19: per account

    @Test
    void anAccountIsLockedAfterTenFailedLoginsWhateverTheClient() throws Exception {
        String name = register("lock_");
        for (int i = 0; i < 10; i++) assertEquals(401, login(name, "wrong-password-" + i, address()).status());
        Reply locked = login(name, PASSWORD, address());
        assertEquals(429, locked.status(), "even the right password, from a client that never failed");
        assertEquals("rate_limited", locked.code());

        // a username that does not exist answers the same way after the same number of failures
        String ghost = "ghost_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        for (int i = 0; i < 10; i++) assertEquals(401, login(ghost, "wrong-password-" + i, address()).status());
        Reply ghostLocked = login(ghost, PASSWORD, address());
        assertEquals(429, ghostLocked.status());
        assertEquals(locked.text(), ghostLocked.text());
    }

    @Test
    void onlyFailuresCountAndASuccessStartsOver() throws Exception {
        String name = register("reset_");
        for (int i = 0; i < 9; i++) assertEquals(401, login(name, "wrong-password-" + i, address()).status());
        assertEquals(200, login(name, PASSWORD, address()).status());
        for (int i = 0; i < 9; i++) assertEquals(401, login(name, "wrong-password-" + i, address()).status());
        assertEquals(200, login(name, PASSWORD, address()).status());
    }

    @Test
    void recoveryIsLimitedHarderPerAccountAndPerClient() throws Exception {
        String name = register("recoverlimit_");
        for (int i = 0; i < 5; i++) {
            Reply wrong = call("POST", "/api/auth/recover", Map.of("username", name, "recoveryCode", "AAAAA-AAAAA-AAAAA-AAAA" + i, "newPassword", PASSWORD), address());
            assertEquals(401, wrong.status());
        }
        Reply locked = call("POST", "/api/auth/recover", Map.of("username", name, "recoveryCode", "AAAAA-AAAAA-AAAAA-AAAAA", "newPassword", PASSWORD), address());
        assertEquals(429, locked.status());

        // one client: 10 an hour, over different accounts
        String client = address();
        for (int i = 0; i < 10; i++) {
            Reply wrong = call("POST", "/api/auth/recover", Map.of("username", "nobody_" + i, "recoveryCode", "AAAAA-AAAAA-AAAAA-AAAAA", "newPassword", PASSWORD), client);
            assertEquals(401, wrong.status(), "attempt " + i);
        }
        Reply limited = call("POST", "/api/auth/recover", Map.of("username", "nobody_late", "recoveryCode", "AAAAA-AAAAA-AAAAA-AAAAA", "newPassword", PASSWORD), client);
        assertEquals(429, limited.status());
    }

    // item 19: sockets per account, per client and in total

    private ServerTest.Socket authenticated(String token, String from) throws Exception {
        ServerTest.Socket socket = ServerTest.Socket.connect(port, null, from);
        socket.authenticate(token);
        return socket;
    }

    private String seededToken(String prefix) {
        Store.User user = new Store.User(Crypto.randomHex(16), prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        store.register(user, "", "unused", null);
        return store.createSession(user);
    }

    @Test
    void socketsAreCappedPerAccountPerClientAndInTotal() throws Exception {
        String a = address();
        String b = address();
        List<ServerTest.Socket> open = new ArrayList<>();
        try {
            // per account: three sockets are fine, the fourth is refused after it authenticates
            String x = seededToken("capx_");
            for (int i = 0; i < 3; i++) open.add(authenticated(x, a));
            ServerTest.Socket fourth = ServerTest.Socket.connect(port, null, a);
            open.add(fourth);
            fourth.send(Map.of("type", "authenticate", "token", x));
            JsonNode error = fourth.await("error");
            assertEquals("too_many_connections", error.get("code").asText());
            assertEquals(1008, fourth.closeCode.get(10, TimeUnit.SECONDS));
            // the server notices the closed socket a moment after the client does
            Thread.sleep(700);

            // per client: a is at 3 open sockets; three more accounts' sockets make 6, the seventh is closed at once
            String y = seededToken("capy_");
            for (int i = 0; i < 3; i++) open.add(authenticated(y, a));
            ServerTest.Socket seventh = ServerTest.Socket.connect(port, null, a);
            open.add(seventh);
            assertEquals(1013, seventh.closeCode.get(10, TimeUnit.SECONDS));

            // in total: 6 from a, 3 from b make 9; b's fourth is refused although b alone is far below its own limit
            String z = seededToken("capz_");
            for (int i = 0; i < 3; i++) open.add(authenticated(z, b));
            ServerTest.Socket over = ServerTest.Socket.connect(port, null, b);
            open.add(over);
            assertEquals(1013, over.closeCode.get(10, TimeUnit.SECONDS));
        } finally {
            for (ServerTest.Socket socket : open) socket.close(1000, "done");
        }

        // closing frees the room again
        Thread.sleep(1000);
        ServerTest.Socket again = authenticated(seededToken("capagain_"), a);
        again.close(1000, "done");
    }
}
