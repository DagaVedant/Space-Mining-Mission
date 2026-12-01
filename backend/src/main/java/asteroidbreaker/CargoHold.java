package asteroidbreaker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The ore a ship is carrying, and the rules for selling it at the station. */
class CargoHold {
    static final List<String> ORES = List.of("ferrite", "cobalt", "platinum", "voidstone");

    private final Map<String, Integer> chunks = new LinkedHashMap<>();

    CargoHold(Map<String, Integer> carried) {
        for (String ore : ORES) {
            int count = carried.getOrDefault(ore, 0);
            chunks.put(ore, Math.max(0, count));
        }
    }

    int count(String ore) {
        return chunks.getOrDefault(ore, 0);
    }

    /** What one sale did: the credits earned, the chunks that left the hold and a line for the player. */
    record Sale(long payout, Map<String, Integer> sold, String message) {}

    /** Sells one kind of ore, or everything when {@code which} is "all". */
    Sale sell(String which, Map<String, Double> prices, double multiplier) {
        long payout = 0;
        Map<String, Integer> sold = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        for (String ore : ORES) {
            if (which.equals("all") || which.equals(ore)) {
                int count = count(ore);
                if (count > 0) {
                    payout += Math.round(count * prices.getOrDefault(ore, 0.0) * multiplier);
                    sold.put(ore, count);
                    names.add(displayName(ore));
                    chunks.put(ore, 0);
                }
            }
        }
        String message = payout > 0 ? "Sold " + alphabetical(names) + " for $" + String.format("%,d", payout) : "Nothing to sell.";
        return new Sale(payout, sold, message);
    }

    /** "cobalt" becomes "Cobalt". */
    static String displayName(String ore) {
        if (ore.length() == 0) return ore;
        return ore.substring(0, 1).toUpperCase() + ore.substring(1);
    }

    /** Joins the names in A to Z order (an insertion sort). */
    static String alphabetical(List<String> names) {
        List<String> sorted = new ArrayList<>();
        for (String name : names) {
            int spot = 0;
            while (spot < sorted.size() && sorted.get(spot).compareTo(name) < 0) spot++;
            sorted.add(spot, name);
        }
        return String.join(", ", sorted);
    }
}
