// Selling, buying upgrades and losing a ship are decided by the Java server
// (backend/src/main/java/asteroidbreaker/GameApi.java). This is the only code that talks to it.
import { API_ORIGIN } from './csp';
import type { UpgradeId, OreId } from './data';
import type { Cargo } from './progress';

const API = import.meta.env?.DEV ? 'http://localhost:3001' : API_ORIGIN;
const TIMEOUT_MS = 10_000;

async function post<T>(path: string, body: unknown): Promise<T> {
  const reply = await fetch(`${API}/api/game/${path}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(TIMEOUT_MS),
  });
  if (!reply.ok) throw new Error(`station server answered ${reply.status}`);
  return (await reply.json()) as T;
}

export const sellOre = (ore: OreId | 'all', cargo: Cargo, prices: Record<OreId, number>, multiplier: number) =>
  post<{ payout: number; sold: Partial<Cargo>; message: string }>('sell', { ore, cargo, prices, multiplier });

export const buyAtStation = (upgrade: UpgradeId, level: number, money: number) =>
  post<{ bought: boolean; cost: number; level: number; message: string }>('buy', { upgrade, level, money });

export const reportShipLost = (ships: number, money: number, won: boolean, bossSlain: boolean) =>
  post<{ ships: number; fee: number; gameOver: boolean; message: string }>('ship-lost', { ships, money, won, bossSlain });
