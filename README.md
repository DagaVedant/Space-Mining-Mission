# asteroid breaker

an asteroid-mining tycoon game and space shooter. you play the campaign against ai in your browser:

play it here: https://dagavedant.github.io/Space-Mining-Mission/

## how to play

- WASD to move, aim with the mouse, hold left click to fire.
- mine asteroids and collect their ore. go back to the home station and press E to sell ore, repair, refuel, buy upgrades, and take contracts.
- finish each sector's objective and earnings goal to unlock the warp gate. watch out for pirates, gravity wells, and other hazards.
- Q fires a rechargeable pulse, Esc pauses, M mutes.
- settings, key rebinding, mobile touch controls, and an optional tutorial are in-game. campaign progress and settings save locally in this browser.

the campaign spans six sectors and ends with a dreadnought encounter. expeditions are a separate, endless challenge with permanent company upgrades.

## development

to run the frontend locally:

```sh
npm install
npm run dev
```

open the local url vite prints. progress saves locally in this browser. selling ore, buying upgrades and losing a ship are decided by the java server, so start that too (see below). `npm run dev` calls it at `http://localhost:3001`, and it accepts the page from `http://localhost:5173`.

before submitting a change, run:

```sh
npm run check
```

that runs linting, tests, and a production build. the frontend uses phaser 3, typescript, vite, and vitest. game art and sound are generated procedurally or synthesized.

## backend and deployment

the java 21 / spring boot backend uses postgres. the game calls it for three rules, and nothing is stored for them:

| route | java class | rule |
| --- | --- | --- |
| `POST /api/game/sell` | `CargoHold` | what a sale of ore pays |
| `POST /api/game/buy` | `UpgradeShop` | upgrade prices, level limit, enough money |
| `POST /api/game/ship-lost` | `Fleet` | ships left, salvage fee, game over |

`GameApi` checks the input and calls those classes. if the server can't be reached, selling and buying ask the player to try again, and a lost ship costs no ship or fee. start it with docker:

```sh
cd backend
docker compose up --build
```

see [`backend/README.md`](backend/README.md) for configuration, tests, and non-docker setup.

the frontend deploys to github pages when changes are pushed to `main`. render deployment for the backend is configured in [`render.yaml`](render.yaml).

### account security

the backend also has account routes the game doesn't use. they use 15-character minimum passwords and argon2id password hashes. new passwords get checked against username and game-name context, a built-in list of common passwords and keyboard/number patterns, and the have i been pwned range api. only a sha-1 prefix leaves the server when checking a breach, and a breach-service outage fails open.

accounts also support one-time recovery codes, session expiration, forced password changes, and account deletion.