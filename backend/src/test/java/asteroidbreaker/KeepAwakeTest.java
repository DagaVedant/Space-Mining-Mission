package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class KeepAwakeTest {
    @Test
    void doesNothingWithoutARenderAddressOrWhenSwitchedOff() {
        assertNull(KeepAwake.target("", "on"));
        assertNull(KeepAwake.target("https://example.onrender.com", "off"));
        assertEquals("https://example.onrender.com/api/live",
            KeepAwake.target("https://example.onrender.com/", "on").toString());
    }

    @Test
    void requestsApiLiveAndSurvivesAFailure() throws Exception {
        List<String> seen = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        KeepAwake keepAwake = new KeepAwake(new MockEnvironment()
            .withProperty("RENDER_EXTERNAL_URL", "http://127.0.0.1:" + server.getAddress().getPort()));
        try {
            assertTrue(keepAwake.ping());
            assertEquals(List.of("GET /api/live"), seen);
        } finally {
            server.stop(0);
        }
        assertFalse(keepAwake.ping(), "a refused connection is reported, not thrown");
    }
}
