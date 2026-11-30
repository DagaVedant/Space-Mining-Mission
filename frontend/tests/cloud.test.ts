import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  REQUEST_TIMEOUT_MS,
  SESSION_EXPIRED,
  authenticate,
  changePassword,
  currentAccount,
  deleteAccount,
  passwordChangeRequired,
  recoverAccount,
  restoreCloudSave,
  retryDelay,
  rotateRecoveryCode,
  signOutEverywhere,
  syncCloudSave,
} from '../src/cloud';
import { newSave } from '../src/progress';

function jsonResponse(status: number, payload: unknown): Response {
  return new Response(JSON.stringify(payload), { status, headers: { 'Content-Type': 'application/json' } });
}

describe('cloud saves', () => {
  let localStore: Map<string, string>;

  beforeEach(() => {
    localStore = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      getItem: (key: string) => localStore.get(key) ?? null,
      setItem: (key: string, value: string) => void localStore.set(key, value),
      removeItem: (key: string) => void localStore.delete(key),
    } as unknown as Storage);
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('creates a cloud copy from the local campaign and remembers its account', async () => {
    const calls: { path: string; method: string; body: string }[] = [];
    vi.stubGlobal('fetch', async (input: RequestInfo | URL, init: RequestInit = {}) => {
      const path = new URL(String(input), 'http://localhost').pathname;
      const method = init.method ?? 'GET';
      calls.push({ path, method, body: String(init.body ?? '') });
      if (path === '/api/auth/register') return jsonResponse(200, { token: 'test-token', user: { id: 'pilot-1', username: 'pilot_one' } });
      if (path === '/api/save' && method === 'GET') return jsonResponse(404, { error: 'No cloud save exists for this account.' });
      if (path === '/api/save' && method === 'PUT') return jsonResponse(200, { revision: 1, updatedAt: Date.now() });
      return jsonResponse(404, { error: 'Unexpected request.' });
    });

    await authenticate('pilot_one', 'space-rocks-safe-2026', true, true);
    const local = newSave();
    local.money = 420;
    await expect(restoreCloudSave(local)).resolves.toBe(local);

    const upload = calls.find((call) => call.path === '/api/save' && call.method === 'PUT');
    expect(upload).toBeDefined();
    expect(JSON.parse(upload?.body ?? '').save.money).toBe(420);
    expect(localStore.get('rockbreaker-cloud-owner-v1')).toBe('pilot-1');
    expect(localStore.get('rockbreaker-save-v2')).toContain('"money":420');
  });

  it('does not upload another account’s local save over an existing cloud save', async () => {
    localStore.set('rockbreaker-account-v1', JSON.stringify({
      token: 'test-token',
      user: { id: 'account-two', username: 'pilot_two' },
      revision: 4,
    }));
    localStore.set('rockbreaker-cloud-owner-v1', 'account-one');
    const remote = newSave();
    remote.money = 250;
    remote.updatedAt = 200;
    const calls: string[] = [];
    vi.stubGlobal('fetch', async (input: RequestInfo | URL, init: RequestInit = {}) => {
      const path = new URL(String(input), 'http://localhost').pathname;
      calls.push(`${init.method ?? 'GET'} ${path}`);
      return jsonResponse(200, { save: remote, revision: 5, updatedAt: 300 });
    });
    const local = newSave();
    local.money = 9000;
    local.updatedAt = 900;

    const result = await restoreCloudSave(local);
    expect(result.money).toBe(250);
    expect(result.updatedAt).toBe(300);
    expect(calls).toEqual(['GET /api/save']);
    expect(localStore.get('rockbreaker-cloud-owner-v1')).toBe('account-two');
  });

  // the server's revision rule, with enough delay for two requests to overlap
  function fakeServer(initial?: { money: number; revision: number; updatedAt: number }) {
    const row = initial
      ? { save: { ...newSave(), money: initial.money }, revision: initial.revision, updatedAt: initial.updatedAt }
      : { save: null as ReturnType<typeof newSave> | null, revision: 0, updatedAt: 0 };
    vi.stubGlobal('fetch', async (_input: RequestInfo | URL, init: RequestInit = {}) => {
      await new Promise((resolve) => setTimeout(resolve, 5));
      if (init.method === 'PUT') {
        const body = JSON.parse(String(init.body));
        if (body.revision !== row.revision) return jsonResponse(409, { error: 'Cloud save changed on another device.' });
        row.save = body.save;
        row.revision++;
        row.updatedAt = Date.now() + 1;
        return jsonResponse(200, { revision: row.revision, updatedAt: row.updatedAt });
      }
      if (!row.save) return jsonResponse(404, { error: 'No cloud save exists for this account.' });
      return jsonResponse(200, row);
    });
    return row;
  }

  const signedIn = () => localStore.set('rockbreaker-account-v1', JSON.stringify({
    token: 'test-token',
    user: { id: 'pilot-1', username: 'pilot_one' },
    revision: 0,
  }));

  it('keeps the cloud save when a device that never synced signs in with newer guest progress', async () => {
    const row = fakeServer({ money: 999, revision: 7, updatedAt: 200 });
    signedIn();
    const guest = { ...newSave(), money: 5, updatedAt: 900 };

    await expect(restoreCloudSave(guest)).resolves.toMatchObject({ money: 999 });
    expect(row.save?.money).toBe(999);
    expect(row.revision).toBe(7);
  });

  it('does not push guest progress over the cloud save when the sign-in restore never ran', async () => {
    const row = fakeServer({ money: 999, revision: 7, updatedAt: 200 });
    signedIn();
    const guest = { ...newSave(), money: 5, updatedAt: Date.now() };

    await syncCloudSave(guest);
    expect(row.save?.money).toBe(999);
    expect(guest.money).toBe(999);
  });

  it('keeps the newest of two saves made in quick succession', async () => {
    const row = fakeServer();
    signedIn();
    localStore.set('rockbreaker-cloud-owner-v1', 'pilot-1');
    const save = { ...newSave(), money: 200, updatedAt: Date.now() };

    const first = syncCloudSave(save);
    save.money = 300;
    save.updatedAt = Date.now();
    await Promise.all([first, syncCloudSave(save)]);

    expect(save.money).toBe(300);
    expect(row.save?.money).toBe(300);
  });

  function signInAs(extra: Record<string, unknown> = {}): void {
    localStore.set(
      'rockbreaker-account-v1',
      JSON.stringify({ token: 'test-token', user: { id: 'pilot-9', username: 'pilot_nine' }, revision: 0, mustChangePassword: false, ...extra }),
    );
  }

  it('sends the terms acceptance with a registration and returns the one-time recovery code', async () => {
    let body: Record<string, unknown> = {};
    vi.stubGlobal('fetch', async (_input: RequestInfo | URL, init: RequestInit = {}) => {
      body = JSON.parse(String(init.body)) as Record<string, unknown>;
      return jsonResponse(200, { token: 'new-token', user: { id: 'pilot-5', username: 'pilot_five' }, recoveryCode: 'ABCD-EFGH-IJKL' });
    });
    const result = await authenticate('pilot_five', 'a long enough passphrase', true, true);
    expect(body).toEqual({ username: 'pilot_five', password: 'a long enough passphrase', accepted: true });
    expect(result.recoveryCode).toBe('ABCD-EFGH-IJKL');
  });

  it('tracks a forced password change and clears it once the password is changed', async () => {
    vi.stubGlobal('fetch', async (input: RequestInfo | URL) => {
      const path = new URL(String(input), 'http://localhost').pathname;
      if (path === '/api/auth/login') return jsonResponse(200, { token: 'old-token', user: { id: 'pilot-2', username: 'pilot_two' }, mustChangePassword: true });
      if (path === '/api/auth/password') return jsonResponse(200, { token: 'fresh-token' });
      return jsonResponse(404, { error: 'Unexpected request.' });
    });
    const result = await authenticate('pilot_two', 'old-password', false);
    expect(result.state.mustChangePassword).toBe(true);
    expect(passwordChangeRequired()).toBe(true);
    await changePassword('old-password', 'a brand new long passphrase');
    expect(passwordChangeRequired()).toBe(false);
    expect(JSON.parse(localStore.get('rockbreaker-account-v1') ?? '{}').token).toBe('fresh-token');
  });

  it('marks the account when any route answers password_change_required', async () => {
    signInAs();
    vi.stubGlobal('fetch', async () => jsonResponse(403, { error: 'Change your password first.', code: 'password_change_required' }));
    await expect(changePassword('current-password', 'a brand new long passphrase')).rejects.toThrow('Change your password first.');
    expect(passwordChangeRequired()).toBe(true);
    expect(currentAccount()?.username).toBe('pilot_nine');
  });

  it('shows the server reason for a rejected password and keeps the session', async () => {
    signInAs();
    vi.stubGlobal('fetch', async () => jsonResponse(400, { error: 'That password appears in known data breaches.' }));
    await expect(changePassword('current-password', 'password1234567890')).rejects.toThrow('known data breaches');
    expect(currentAccount()).not.toBeNull();
  });

  it('does not sign out on a wrong confirmation password', async () => {
    signInAs();
    vi.stubGlobal('fetch', async () => jsonResponse(401, { error: 'Wrong password.' }));
    await expect(deleteAccount('typo')).rejects.toThrow('Wrong password.');
    await expect(rotateRecoveryCode('typo')).rejects.toThrow('Wrong password.');
    expect(currentAccount()).not.toBeNull();
  });

  it('a failed sign-in reports the server reason, not an expired session', async () => {
    vi.stubGlobal('fetch', async () => jsonResponse(401, { error: 'Invalid username or password.' }));
    await expect(authenticate('pilot', 'nope', false)).rejects.toThrow('Invalid username or password.');
  });

  it('clears an expired session with a clear message', async () => {
    signInAs();
    vi.stubGlobal('fetch', async () => jsonResponse(401, { error: 'Sign in to use this feature.' }));
    await expect(restoreCloudSave(newSave())).rejects.toThrow(SESSION_EXPIRED);
    expect(currentAccount()).toBeNull();
  });

  it('retries safe GET requests with backoff and then succeeds', async () => {
    signInAs();
    vi.useFakeTimers();
    let calls = 0;
    vi.stubGlobal('fetch', async () => {
      calls += 1;
      if (calls < 3) return jsonResponse(503, { error: 'temporarily unavailable' });
      return jsonResponse(200, { save: newSave(), revision: 1, updatedAt: Date.now() });
    });
    const pending = restoreCloudSave(newSave());
    await vi.runAllTimersAsync();
    await expect(pending).resolves.toMatchObject({ v: 5 });
    expect(calls).toBe(3);
    vi.useRealTimers();
  });

  it('never retries requests that change data', async () => {
    signInAs();
    let calls = 0;
    vi.stubGlobal('fetch', async () => {
      calls += 1;
      return jsonResponse(503, { error: 'temporarily unavailable' });
    });
    await expect(changePassword('current-password', 'a brand new long passphrase')).rejects.toThrow('temporarily unavailable');
    await expect(signOutEverywhere()).rejects.toThrow('temporarily unavailable');
    expect(calls).toBe(2);
  });

  it('times out a request that never answers', async () => {
    signInAs();
    vi.useFakeTimers();
    vi.stubGlobal('fetch', (_input: RequestInfo | URL, init: RequestInit = {}) =>
      new Promise((_resolve, reject) => {
        init.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
      }),
    );
    const pending = expect(deleteAccount('password')).rejects.toThrow(`within ${REQUEST_TIMEOUT_MS / 1000} seconds`);
    await vi.advanceTimersByTimeAsync(REQUEST_TIMEOUT_MS + 1);
    await pending;
    vi.useRealTimers();
  });

  it('explains a captive-portal web page instead of failing on JSON', async () => {
    signInAs();
    vi.stubGlobal(
      'fetch',
      async () => new Response('<!doctype html><html><body>login portal</body></html>', { status: 200, headers: { 'Content-Type': 'text/html' } }),
    );
    await expect(restoreCloudSave(newSave())).rejects.toThrow(/web page instead of game data/);
  });

  it('reports a network failure in plain words', async () => {
    signInAs();
    vi.useFakeTimers();
    vi.stubGlobal('fetch', async () => {
      throw new TypeError('Failed to fetch');
    });
    const pending = expect(restoreCloudSave(newSave())).rejects.toThrow('Could not reach the game server');
    await vi.runAllTimersAsync();
    await pending;
    vi.useRealTimers();
  });

  it('resets a password with a recovery code and stores the new session', async () => {
    let body: Record<string, unknown> = {};
    vi.stubGlobal('fetch', async (_input: RequestInfo | URL, init: RequestInit = {}) => {
      body = JSON.parse(String(init.body)) as Record<string, unknown>;
      return jsonResponse(200, { token: 'reset-token', user: { id: 'pilot-6', username: 'pilot_six' }, recoveryCode: 'NEW-CODE-1234' });
    });
    const result = await recoverAccount('pilot_six', 'OLD-CODE', 'a fresh long passphrase');
    expect(body).toEqual({ username: 'pilot_six', recoveryCode: 'OLD-CODE', newPassword: 'a fresh long passphrase' });
    expect(result.recoveryCode).toBe('NEW-CODE-1234');
    expect(JSON.parse(localStore.get('rockbreaker-account-v1') ?? '{}').token).toBe('reset-token');
  });

  it('deletes the account and forgets it locally', async () => {
    signInAs();
    localStore.set('rockbreaker-cloud-owner-v1', 'pilot-9');
    let method = '';
    vi.stubGlobal('fetch', async (_input: RequestInfo | URL, init: RequestInit = {}) => {
      method = init.method ?? 'GET';
      return new Response(null, { status: 204 });
    });
    await deleteAccount('my password');
    expect(method).toBe('DELETE');
    expect(currentAccount()).toBeNull();
    expect(localStore.has('rockbreaker-cloud-owner-v1')).toBe(false);
  });

  it('backs off exponentially', () => {
    expect(retryDelay(0, () => 0)).toBe(500);
    expect(retryDelay(1, () => 0)).toBe(1000);
    expect(retryDelay(2, () => 0)).toBe(2000);
    expect(retryDelay(0, () => 0.99)).toBeLessThan(1000);
  });
});