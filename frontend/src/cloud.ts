import { newSave, normalizeSave, persist, type SaveData } from './progress';

export interface Account {
  id: string;
  username: string;
}

export interface AuthState {
  token: string;
  user: Account;
  revision: number;
  mustChangePassword: boolean;
}

export interface PvpStats {
  wins: number;
  losses: number;
  rating: number;
  seasonRating: number;
  season: string;
}

export interface PvpLeaderboard {
  season: string;
  players: Array<{ rank: number; username: string; rating: number }>;
}

interface SaveResponse {
  save: unknown;
  revision: number;
  updatedAt: number;
}

interface ApiError {
  error?: string;
  code?: string;
}

interface AuthResponse {
  token: string;
  user: Account;
  recoveryCode?: string;
  mustChangePassword?: boolean;
}

interface PasswordResponse {
  token: string;
}

interface RecoveryCodeResponse {
  recoveryCode: string;
}

interface RequestOptions {
  timeoutMs?: number;
  safeToRetry?: boolean;
  /** the body carries a password: a 401 means a wrong password, not an expired session */
  checksPassword?: boolean;
}

export type NetworkState = 'idle' | 'waking' | 'offline' | 'error';

const AUTH_KEY = 'rockbreaker-account-v1';
const OWNER_KEY = 'rockbreaker-cloud-owner-v1';
const API_BASE = (import.meta.env.VITE_API_URL as string | undefined)?.replace(/\/$/, '') ?? '';
// the free Render server sleeps when idle and takes about 70 seconds to answer the first request
export const REQUEST_TIMEOUT_MS = 90_000;
export const WAKING_NOTICE_MS = 4_000;
const MAX_SAFE_RETRIES = 2;
const RETRY_BASE_MS = 500;
export const SESSION_EXPIRED = 'Your session has expired. Sign in again.';

const delay = (ms: number): Promise<void> => new Promise((resolve) => globalThis.setTimeout(resolve, ms));

/** exponential backoff with a little jitter, for safe requests only */
export function retryDelay(attempt: number, random = Math.random): number {
  return RETRY_BASE_MS * 2 ** attempt + Math.floor(random() * RETRY_BASE_MS);
}

function emitNetworkStatus(state: NetworkState, message: string): void {
  if (typeof window === 'undefined') return;
  window.dispatchEvent(new CustomEvent('rockbreaker-network-status', { detail: { state, message } }));
}

function wakeTimer(): ReturnType<typeof globalThis.setTimeout> {
  return globalThis.setTimeout(
    () => emitNetworkStatus('waking', 'The game server is waking up. The first request can take up to a minute.'),
    WAKING_NOTICE_MS,
  );
}

function authState(): AuthState | null {
  try {
    const raw = localStorage.getItem(AUTH_KEY);
    if (!raw) return null;
    const value = JSON.parse(raw) as AuthState;
    if (!value.token || !value.user?.id || !value.user?.username || !Number.isInteger(value.revision)) return null;
    if (typeof value.mustChangePassword !== 'boolean') value.mustChangePassword = false;
    return value;
  } catch (error) {
    console.warn('Unable to read the saved account session.', error);
    return null;
  }
}

function storeAuth(state: AuthState | null): void {
  try {
    if (state) localStorage.setItem(AUTH_KEY, JSON.stringify(state));
    else localStorage.removeItem(AUTH_KEY);
  } catch (error) {
    console.error('Unable to store the account session locally.', error);
    throw new Error('Account session could not be saved in this browser.', { cause: error });
  }
}

function cloudOwner(): string | null {
  try {
    return localStorage.getItem(OWNER_KEY);
  } catch (error) {
    console.warn('Unable to read the local cloud-save owner.', error);
    return null;
  }
}

function storeCloudOwner(userId: string): void {
  try {
    localStorage.setItem(OWNER_KEY, userId);
  } catch (error) {
    console.error('Unable to remember which account owns the local cloud save.', error);
    throw new Error('Cloud save account binding could not be stored.', { cause: error });
  }
}

function markPasswordChangeRequired(required: boolean): void {
  const state = authState();
  if (!state) return;
  if (state.mustChangePassword === required) return;
  state.mustChangePassword = required;
  storeAuth(state);
}

function expireSession(): never {
  storeAuth(null);
  if (typeof window !== 'undefined') window.dispatchEvent(new CustomEvent('rockbreaker-session-expired'));
  throw new Error(SESSION_EXPIRED);
}

async function request<T>(path: string, init: RequestInit = {}, token?: string, options: RequestOptions = {}): Promise<T> {
  const method = (init.method ?? 'GET').toUpperCase();
  const safeToRetry = options.safeToRetry ?? (method === 'GET' || method === 'HEAD');
  const timeoutMs = options.timeoutMs ?? REQUEST_TIMEOUT_MS;
  const attempts = safeToRetry ? MAX_SAFE_RETRIES + 1 : 1;
  let lastError: Error | null = null;
  for (let attempt = 0; attempt < attempts; attempt++) {
    if (typeof navigator !== 'undefined' && navigator.onLine === false) {
      emitNetworkStatus('offline', 'You are offline. Online features return when you reconnect.');
      throw new Error('You are offline. Reconnect and try again.');
    }
    const controller = new AbortController();
    const timeoutId = globalThis.setTimeout(() => controller.abort(), timeoutMs);
    const wakingId = wakeTimer();
    let response: Response;
    try {
      response = await fetch(`${API_BASE}${path}`, {
        ...init,
        signal: controller.signal,
        headers: {
          'Content-Type': 'application/json',
          ...(token ? { Authorization: `Bearer ${token}` } : {}),
          ...init.headers,
        },
      });
    } catch (error) {
      globalThis.clearTimeout(timeoutId);
      globalThis.clearTimeout(wakingId);
      const timedOut = error instanceof DOMException && error.name === 'AbortError';
      const message = timedOut
        ? `The game server did not answer within ${Math.round(timeoutMs / 1000)} seconds. Try again.`
        : 'Could not reach the game server. Check your connection and try again.';
      lastError = new Error(message, { cause: error });
      if (attempt < attempts - 1) {
        await delay(retryDelay(attempt));
        continue;
      }
      emitNetworkStatus('error', message);
      throw lastError;
    } finally {
      globalThis.clearTimeout(timeoutId);
      globalThis.clearTimeout(wakingId);
    }
    emitNetworkStatus('idle', '');

    let body: unknown = null;
    const json = (response.headers.get('content-type') ?? '').toLowerCase().includes('application/json');
    if (response.status !== 204) {
      if (!json) {
        const text = (await response.text().catch(() => '')).trim();
        const looksLikeHtml = /^<!doctype html>|<html[\s>]/i.test(text);
        const hint = looksLikeHtml
          ? 'The network returned a web page instead of game data. On public Wi-Fi, sign in to the network in a browser tab and try again.'
          : 'The game server sent an unexpected reply. Try again.';
        if (response.ok) throw new Error(hint);
        body = { error: hint } satisfies ApiError;
      } else {
        try {
          body = await response.json();
        } catch (error) {
          const unreadable = 'The game server sent an unreadable reply. Try again.';
          if (response.ok) throw new Error(unreadable, { cause: error });
          body = { error: unreadable } satisfies ApiError;
        }
      }
    }

    if (!response.ok) {
      const api = (body ?? {}) as ApiError;
      if (api.code === 'password_change_required') {
        markPasswordChangeRequired(true);
        throw new Error(api.error ?? 'Change your password to continue.');
      }
      if (response.status === 401 && token && !options.checksPassword) expireSession();
      if (safeToRetry && (response.status >= 500 || response.status === 408) && attempt < attempts - 1) {
        await delay(retryDelay(attempt));
        continue;
      }
      if (response.status === 429) throw new Error(api.error ?? 'Too many attempts. Wait a minute and try again.');
      throw new Error(api.error ?? `Backend request failed (${response.status}).`);
    }

    if (response.status === 204) return undefined as T;
    return body as T;
  }
  throw lastError ?? new Error('Backend request failed.');
}

export function currentAccount(): Account | null {
  return authState()?.user ?? null;
}

export function currentAuthState(): AuthState | null {
  return authState();
}

export function passwordChangeRequired(): boolean {
  return authState()?.mustChangePassword ?? false;
}

export async function authenticate(username: string, password: string, register: boolean, accepted = false): Promise<{
  state: AuthState;
  recoveryCode?: string;
}> {
  const result = await request<AuthResponse>(
    register ? '/api/auth/register' : '/api/auth/login',
    { method: 'POST', body: JSON.stringify(register ? { username, password, accepted } : { username, password }) },
    undefined,
    { safeToRetry: false },
  );
  const state: AuthState = {
    token: result.token,
    user: result.user,
    revision: 0,
    mustChangePassword: Boolean(result.mustChangePassword),
  };
  storeAuth(state);
  return { state, recoveryCode: result.recoveryCode };
}

export async function recoverAccount(username: string, recoveryCode: string, newPassword: string): Promise<{
  state: AuthState;
  recoveryCode: string;
}> {
  const result = await request<AuthResponse>(
    '/api/auth/recover',
    { method: 'POST', body: JSON.stringify({ username, recoveryCode, newPassword }) },
    undefined,
    { safeToRetry: false },
  );
  if (!result.recoveryCode) throw new Error('Password reset succeeded but no new recovery code was returned.');
  const state: AuthState = { token: result.token, user: result.user, revision: 0, mustChangePassword: false };
  storeAuth(state);
  return { state, recoveryCode: result.recoveryCode };
}

export async function changePassword(currentPassword: string, newPassword: string): Promise<void> {
  const state = authState();
  if (!state) throw new Error('Sign in to change your password.');
  const result = await request<PasswordResponse>(
    '/api/auth/password',
    { method: 'POST', body: JSON.stringify({ currentPassword, newPassword }) },
    state.token,
    { safeToRetry: false, checksPassword: true },
  );
  state.token = result.token;
  state.mustChangePassword = false;
  storeAuth(state);
}

export async function rotateRecoveryCode(password: string): Promise<string> {
  const state = authState();
  if (!state) throw new Error('Sign in to generate a new recovery code.');
  const result = await request<RecoveryCodeResponse>(
    '/api/auth/recovery-code',
    { method: 'POST', body: JSON.stringify({ password }) },
    state.token,
    { safeToRetry: false, checksPassword: true },
  );
  return result.recoveryCode;
}

export async function signOut(): Promise<void> {
  const state = authState();
  if (state) {
    try {
      await request<void>('/api/auth/logout', { method: 'POST' }, state.token, { safeToRetry: false });
    } finally {
      storeAuth(null);
    }
  }
}

export async function signOutEverywhere(): Promise<void> {
  const state = authState();
  if (!state) return;
  await request<void>('/api/auth/logout-all', { method: 'POST' }, state.token, { safeToRetry: false });
  storeAuth(null);
}

export async function deleteAccount(password: string): Promise<void> {
  const state = authState();
  if (!state) throw new Error('Sign in to delete your account.');
  await request<void>('/api/account', { method: 'DELETE', body: JSON.stringify({ password }) }, state.token, {
    safeToRetry: false,
    checksPassword: true,
  });
  storeAuth(null);
  try {
    localStorage.removeItem(OWNER_KEY);
  } catch (error) {
    console.warn('Unable to clear account ownership for cloud saves.', error);
  }
}

async function readCloudSave(state: AuthState): Promise<SaveResponse | null> {
  try {
    return await request<SaveResponse>('/api/save', {}, state.token);
  } catch (error) {
    if (error instanceof Error && error.message === 'No cloud save exists for this account.') return null;
    throw error;
  }
}

async function putSave(state: AuthState, save: SaveData): Promise<void> {
  if (save.updatedAt <= 0) save.updatedAt = Date.now();
  const result = await request<{ revision: number; updatedAt: number }>(
    '/api/save',
    { method: 'PUT', body: JSON.stringify({ save, revision: state.revision }) },
    state.token,
    { safeToRetry: false },
  );
  state.revision = result.revision;
  storeAuth(state);
  persist(save, false, false);
}

// one cloud operation at a time: two overlapping uploads send the same revision, and the
// loser's conflict handling would then put the older save back over the newer one
let cloudQueue: Promise<unknown> = Promise.resolve();

function queued<T>(task: () => Promise<T>): Promise<T> {
  const result = cloudQueue.then(task);
  cloudQueue = result.catch(() => undefined);
  return result;
}

export function restoreCloudSave(localSave: SaveData | null): Promise<SaveData> {
  return queued(() => restore(localSave));
}

export function syncCloudSave(save: SaveData): Promise<void> {
  return queued(() => sync(save));
}

async function restore(localSave: SaveData | null): Promise<SaveData> {
  const state = authState();
  if (!state) return localSave ?? newSave();
  const owner = cloudOwner();
  const remote = await readCloudSave(state);
  if (!remote) {
    // a new account keeps what was played as a guest, but never another account's save
    const initial = (!owner || owner === state.user.id) && localSave ? localSave : newSave();
    await putSave(state, initial);
    storeCloudOwner(state.user.id);
    return initial;
  }
  state.revision = remote.revision;
  storeAuth(state);
  const cloudSave = normalizeSave(remote.save);
  if (!cloudSave) throw new Error('The cloud save is invalid and could not be loaded.');
  // only a copy that has synced with this account may replace its cloud save
  if (owner === state.user.id && localSave && localSave.updatedAt > remote.updatedAt) {
    await putSave(state, localSave);
    storeCloudOwner(state.user.id);
    return localSave;
  }
  cloudSave.updatedAt = remote.updatedAt;
  persist(cloudSave, false, false);
  storeCloudOwner(state.user.id);
  return cloudSave;
}

function adopt(save: SaveData, replacement: SaveData): void {
  Object.assign(save, replacement);
  persist(save, false, false);
  if (typeof window !== 'undefined') window.dispatchEvent(new CustomEvent('rockbreaker-cloud-save-updated'));
}

async function sync(save: SaveData): Promise<void> {
  const state = authState();
  if (!state) return;
  // the restore at sign-in has not succeeded yet, so this copy must not overwrite anything
  if (cloudOwner() !== state.user.id) {
    const restored = await restore(save);
    if (restored !== save) adopt(save, restored);
    return;
  }
  try {
    await putSave(state, save);
  } catch (error) {
    if (!(error instanceof Error) || !error.message.includes('Cloud save changed on another device.')) throw error;
    const remote = await readCloudSave(state);
    if (!remote) throw error;
    state.revision = remote.revision;
    const remoteSave = normalizeSave(remote.save);
    if (!remoteSave) throw new Error('The updated cloud save is invalid.', { cause: error });
    if (remote.updatedAt > save.updatedAt) {
      adopt(save, { ...remoteSave, updatedAt: remote.updatedAt });
      storeAuth(state);
      return;
    }
    await putSave(state, save);
  }
}

export function websocketUrl(): string {
  const configured = import.meta.env.VITE_WS_URL as string | undefined;
  if (configured) return configured;
  const apiUrl = import.meta.env.VITE_API_URL as string | undefined;
  if (apiUrl) return apiUrl.replace(/^http/, 'ws').replace(/\/$/, '') + '/ws';
  return `${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/ws`;
}

export function accountToken(): string | null {
  return authState()?.token ?? null;
}

export async function fetchPvpStats(): Promise<PvpStats> {
  const state = authState();
  if (!state) throw new Error('Sign in to view your PvP record.');
  return await request<PvpStats>('/api/pvp/stats', {}, state.token);
}

export async function fetchPvpLeaderboard(): Promise<PvpLeaderboard> {
  const state = authState();
  if (!state) throw new Error('Sign in to view the ranked leaderboard.');
  return await request<PvpLeaderboard>('/api/pvp/leaderboard', {}, state.token);
}
