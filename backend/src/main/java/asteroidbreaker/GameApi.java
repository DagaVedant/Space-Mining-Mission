package asteroidbreaker;

import asteroidbreaker.Errors.Failure;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The game rules the web game asks the server to run: selling ore, buying upgrades and losing a ship.
 * Nothing is stored: each request carries the numbers it needs and the answer carries the result.
 * shortcut: no rate limit, since these are a few sums with no database; add one if the logs show abuse.
 */
@RestController
class GameApi {
    private static final double LIMIT = 1_000_000_000_000.0;

    @PostMapping("/api/game/sell")
    ResponseEntity<String> sell(HttpServletRequest request) {
        JsonNode body = body(request);
        String which = text(body, "ore");
        if (!which.equals("all") && !CargoHold.ORES.contains(which)) throw invalid();

        Map<String, Integer> carried = new LinkedHashMap<>();
        Map<String, Double> prices = new LinkedHashMap<>();
        for (String ore : CargoHold.ORES) {
            carried.put(ore, (int) number(body.path("cargo"), ore, 1_000_000));
            prices.put(ore, number(body.path("prices"), ore, 1_000_000));
        }
        CargoHold.Sale sale = new CargoHold(carried).sell(which, prices, number(body, "multiplier", 100));
        return Json.entity(200, Json.obj("payout", sale.payout(), "sold", sale.sold(), "message", sale.message()));
    }

    @PostMapping("/api/game/buy")
    ResponseEntity<String> buy(HttpServletRequest request) {
        JsonNode body = body(request);
        UpgradeShop shop = new UpgradeShop(number(body, "money", LIMIT));
        UpgradeShop.Purchase purchase = shop.buy(text(body, "upgrade"), (int) number(body, "level", UpgradeShop.MAX_LEVEL));
        return Json.entity(200, Json.obj(
            "bought", purchase.bought(), "cost", purchase.cost(), "level", purchase.level(), "message", purchase.message()));
    }

    @PostMapping("/api/game/ship-lost")
    ResponseEntity<String> shipLost(HttpServletRequest request) {
        JsonNode body = body(request);
        Fleet fleet = new Fleet(
            (int) number(body, "ships", Fleet.CAMPAIGN_SHIPS), number(body, "money", LIMIT), flag(body, "won"));
        Fleet.Loss loss = fleet.loseShip(flag(body, "bossSlain"));
        return Json.entity(200, Json.obj(
            "ships", loss.ships(), "fee", loss.fee(), "gameOver", loss.gameOver(), "message", loss.message()));
    }

    // Input checks: anything missing, of the wrong type or out of range is refused with a 400.

    private static JsonNode body(HttpServletRequest request) {
        Object parsed = request.getAttribute(Edge.BODY);
        if (parsed instanceof JsonNode node && node.isObject()) return node;
        throw invalid();
    }

    private static double number(JsonNode body, String name, double max) {
        JsonNode value = body.path(name);
        if (!value.isNumber() || !(value.asDouble() >= 0 && value.asDouble() <= max)) throw invalid();
        return value.asDouble();
    }

    private static String text(JsonNode body, String name) {
        JsonNode value = body.path(name);
        if (!value.isTextual() || value.asText().length() > 20) throw invalid();
        return value.asText();
    }

    private static boolean flag(JsonNode body, String name) {
        JsonNode value = body.path(name);
        if (!value.isBoolean()) throw invalid();
        return value.asBoolean();
    }

    private static Failure invalid() {
        return new Failure(400, "That game action is not valid.", "bad_game_input");
    }
}
