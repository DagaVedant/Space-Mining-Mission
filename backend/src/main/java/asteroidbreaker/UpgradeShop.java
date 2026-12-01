package asteroidbreaker;

import java.util.Map;

/** The station's upgrade counter: what each level costs and whether a purchase is allowed. */
class UpgradeShop {
    static final int MAX_LEVEL = 5;
    /** Each level costs this many times the one before. */
    private static final int GROWTH = 3;

    /** First-level prices. The game shows the same numbers from frontend/src/data.ts; a test keeps them equal. */
    static final Map<String, Integer> BASE_COSTS = Map.ofEntries(
        Map.entry("cannon", 90), Map.entry("rate", 80), Map.entry("hull", 110), Map.entry("cargo", 120),
        Map.entry("thrust", 100), Map.entry("tank", 70), Map.entry("magnet", 85), Map.entry("drones", 260),
        Map.entry("yield", 200), Map.entry("turret", 150), Map.entry("shield", 180), Map.entry("scanner", 130),
        Map.entry("refinery", 220), Map.entry("repair", 240), Map.entry("sprint", 180));

    private final double money;

    UpgradeShop(double money) {
        this.money = money;
    }

    /** The price of going from {@code level} to the next one, rounded to the nearest 5. */
    static long costOf(String upgrade, int level) {
        long price = BASE_COSTS.get(upgrade);
        int step = 0;
        while (step < level) {
            price *= GROWTH;
            step++;
        }
        return Math.round(price / 5.0) * 5;
    }

    record Purchase(boolean bought, long cost, int level, String message) {}

    Purchase buy(String upgrade, int level) {
        if (!BASE_COSTS.containsKey(upgrade) || level < 0) {
            return new Purchase(false, 0, level, "That upgrade does not exist.");
        } else if (level >= MAX_LEVEL) {
            return new Purchase(false, 0, level, "That upgrade is already at the top level.");
        } else if (money < costOf(upgrade, level)) {
            return new Purchase(false, costOf(upgrade, level), level, "Not enough money.");
        } else {
            return new Purchase(true, costOf(upgrade, level), level + 1, "Installed.");
        }
    }
}
