package asteroidbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GameRulesTest {
    private static final Map<String, Double> PRICES = Map.of("ferrite", 14.0, "cobalt", 36.0);

    @Test
    void sellingAllEmptiesTheHoldAndNamesTheOresInOrder() {
        CargoHold hold = new CargoHold(Map.of("ferrite", 10, "cobalt", 2));
        CargoHold.Sale sale = hold.sell("all", PRICES, 1.0);
        assertEquals(212, sale.payout());
        assertEquals("Sold Cobalt, Ferrite for $212", sale.message());
        assertEquals(0, hold.count("ferrite"));
    }

    @Test
    void sellingOneOreKeepsTheRestAndAnEmptyHoldSellsNothing() {
        CargoHold hold = new CargoHold(Map.of("ferrite", 10, "cobalt", 2));
        assertEquals(72, hold.sell("cobalt", PRICES, 1.0).payout());
        assertEquals(10, hold.count("ferrite"));
        assertEquals(0, hold.sell("cobalt", PRICES, 1.0).payout());
        assertEquals("A, B, C", CargoHold.alphabetical(List.of("C", "A", "B")));
    }

    @Test
    void upgradePricesTripleAndTheLimitsHold() {
        assertEquals(80, UpgradeShop.costOf("rate", 0));
        assertEquals(240, UpgradeShop.costOf("rate", 1));
        assertEquals(255, UpgradeShop.costOf("magnet", 1));
        assertTrue(new UpgradeShop(80).buy("rate", 0).bought(), "exactly enough money");
        assertFalse(new UpgradeShop(79.9).buy("rate", 0).bought());
        assertFalse(new UpgradeShop(1_000_000).buy("rate", UpgradeShop.MAX_LEVEL).bought());
        assertFalse(new UpgradeShop(1_000_000).buy("warp", 0).bought());
    }

    @Test
    void theThirdLostShipEndsTheCampaign() {
        Fleet.Loss first = new Fleet(3, 100, false).loseShip(false);
        assertEquals(2, first.ships());
        assertEquals(33, first.fee());
        assertEquals("Ship lost. 2 ships left.", first.message());
        Fleet.Loss last = new Fleet(1, 100, false).loseShip(false);
        assertTrue(last.gameOver());
        assertEquals(0, last.fee());
    }

    @Test
    void aWonCampaignNeverEndsAndTheFeeNeverGoesBelowZeroMoney() {
        Fleet.Loss freePlay = new Fleet(1, 10, true).loseShip(false);
        assertFalse(freePlay.gameOver());
        assertEquals(1, freePlay.ships());
        assertEquals(10, freePlay.fee());
        assertEquals(0, freePlay.money());
        assertEquals(1, new Fleet(1, 0, false).loseShip(true).ships(), "taken down with the Dreadnought");
    }
}
