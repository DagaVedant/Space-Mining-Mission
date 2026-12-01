package asteroidbreaker;

/** The player's ships and money: what losing a ship costs and when the campaign is over. */
class Fleet {
    static final int CAMPAIGN_SHIPS = 3;

    private int ships;
    private double money;
    /** Winning (beating the Dreadnought) stops the ship count: free play has no game over. */
    private final boolean won;

    Fleet(int ships, double money, boolean won) {
        this.ships = Math.max(0, Math.min(CAMPAIGN_SHIPS, ships));
        this.money = Math.max(0, money);
        this.won = won;
    }

    boolean isGameOver() {
        return !won && ships == 0;
    }

    record Loss(int ships, double money, long fee, boolean gameOver, String message) {}

    /** A ship that goes down together with the Dreadnought does not count: the campaign is already won. */
    Loss loseShip(boolean bossSlain) {
        if (!won && !bossSlain && ships > 0) ships--;
        if (isGameOver()) return new Loss(ships, money, 0, true, "Game over.");

        long fee = Math.round(Math.min(money, Math.round(money * 0.08 + 25)));
        money = Math.max(0, money - fee);
        String left = "";
        if (!won) left = " " + ships + (ships == 1 ? " ship" : " ships") + " left.";
        return new Loss(ships, money, fee, false, "Ship lost." + left);
    }
}
