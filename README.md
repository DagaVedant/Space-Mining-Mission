# Asteroid Breaker

An asteroid-mining tycoon and space shooter. Play the campaign against AI in your browser:

**Play:** https://dagavedant.github.io/Space-Mining-Mission/

## How to play

- **WASD** to move, aim with the mouse, and hold **left click** to fire.
- Mine asteroids and collect their ore. Return to the home station and press **E** to sell ore, repair, refuel, buy upgrades, and take contracts.
- Complete each sector's objective and earnings goal to unlock the warp gate. Watch out for pirates, gravity wells, and other hazards.
- **Q** fires a rechargeable pulse; **Esc** pauses; **M** mutes.
- Settings, key rebinding, mobile touch controls, and an optional tutorial are available in-game. Campaign progress and settings save locally in this browser.

The campaign spans six sectors and ends with a Dreadnought encounter. Expeditions offer a separate, endless challenge with permanent Company upgrades.

## Development

Run the frontend locally:

```sh
npm install
npm run dev
```

Open the local URL printed by Vite. Progress saves locally in this browser. Selling ore, buying upgrades and losing a ship are decided by the Java server, so start it too (see below); `npm run dev` calls it at `http://localhost:3001`, and it accepts the page from `http://localhost:5173`.

Before submitting a change, run:

```sh
npm run check
```

This runs linting, tests, and a production build. The frontend uses Phaser 3, TypeScript, Vite, and Vitest. Game art and sound are generated procedurally or synthesized.

## Backend and deployment

The Java 21 / Spring Boot backend uses Postgres. The game calls it for three rules, and nothing is stored for them:

| Route | Java class | Rule |
| --- | --- | --- |
| `POST /api/game/sell` | `CargoHold` | what a sale of ore pays |
| `POST /api/game/buy` | `UpgradeShop` | upgrade prices, level limit, enough money |
| `POST /api/game/ship-lost` | `Fleet` | ships left, salvage fee, game over |

`GameApi` checks the input and calls those classes. If the server cannot be reached, selling and buying ask the player to try again, and a lost ship costs no ship or fee. Start it with Docker:

```sh
cd backend
docker compose up --build
```

See [`backend/README.md`](backend/README.md) for configuration, tests, and non-Docker setup.

The frontend deploys to GitHub Pages when changes are pushed to `main`. Render deployment for the backend is configured in [`render.yaml`](render.yaml).

### Account security

The backend also has account routes that the game does not use. They use 15-character minimum passwords and Argon2id password hashes. New passwords are checked against
username and game-name context, a built-in list of common passwords and keyboard/number patterns, and the Have I Been
Pwned range API. Only a SHA-1 prefix leaves the server when checking a breach; a breach-service outage fails open.

Accounts also support one-time recovery codes, session expiration, forced password changes, and account deletion.
