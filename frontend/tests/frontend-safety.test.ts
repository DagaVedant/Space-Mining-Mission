import { describe, expect, it } from 'vitest';
import { KEY_AIM_SPEED, turnAim } from '../src/aim';
import { connectSources, contentSecurityPolicy } from '../src/csp';
import { escapeHtml } from '../src/html';
import { MIN_NEW_PASSWORD, newPasswordProblem } from '../src/password';
import { defaultSettings, normalizeSettings } from '../src/settings';
import { ignorableError } from '../src/status';

describe('escapeHtml', () => {
  it('neutralises markup and attribute breakouts', () => {
    expect(escapeHtml('<img src=x onerror="alert(1)">')).toBe('&lt;img src=x onerror=&quot;alert(1)&quot;&gt;');
    expect(escapeHtml("it's & done")).toBe('it&#39;s &amp; done');
    expect(escapeHtml(42)).toBe('42');
  });
});

describe('new password rule', () => {
  it('asks for at least 15 characters and allows any composition', () => {
    expect(newPasswordProblem('short')).toMatch(/at least 15/);
    expect(newPasswordProblem('a'.repeat(MIN_NEW_PASSWORD))).toBe('');
    expect(newPasswordProblem('correct horse battery')).toBe('');
    expect(newPasswordProblem('x'.repeat(129))).toMatch(/at most 128/);
  });
});

describe('keyboard aiming', () => {
  it('turns at the configured speed and sensitivity', () => {
    expect(turnAim(0, false, true, 0.1, 1)).toBeCloseTo(KEY_AIM_SPEED * 0.1);
    expect(turnAim(0, true, false, 0.1, 2)).toBeCloseTo(-KEY_AIM_SPEED * 0.2);
  });

  it('holds still when both or neither key is down', () => {
    expect(turnAim(1, true, true, 0.1, 1)).toBe(1);
    expect(turnAim(1, false, false, 0.1, 1)).toBe(1);
  });

  it('wraps the angle into -PI..PI', () => {
    const turned = turnAim(Math.PI - 0.01, false, true, 0.1, 1);
    expect(turned).toBeLessThanOrEqual(Math.PI);
    expect(turned).toBeGreaterThanOrEqual(-Math.PI);
    expect(turned).toBeCloseTo(Math.PI - 0.01 + KEY_AIM_SPEED * 0.1 - 2 * Math.PI);
  });

  it('has rebindable defaults that do not clash with movement or firing', () => {
    const bindings = defaultSettings().bindings;
    expect(bindings.aimLeft).toBe('J');
    expect(bindings.aimRight).toBe('L');
    expect(new Set(Object.values(bindings)).size).toBe(Object.values(bindings).length);
    expect(normalizeSettings({ bindings: { aimLeft: 'Q', aimRight: 'E' } }).bindings.aimLeft).toBe('Q');
    // settings saved before keyboard aiming existed still get the new keys
    expect(normalizeSettings({ bindings: { up: 'W' } }).bindings.aimRight).toBe('L');
  });
});

describe('content security policy', () => {
  it('allows the configured API and its WebSocket origin only', () => {
    expect(connectSources('https://api.example.com/', '')).toEqual(["'self'", 'https://api.example.com', 'wss://api.example.com']);
    expect(connectSources('https://api.example.com', 'wss://ws.example.com/ws')).toEqual([
      "'self'",
      'https://api.example.com',
      'wss://ws.example.com',
    ]);
    expect(connectSources('', '')).toEqual(["'self'"]);
  });

  it('keeps scripts to the site itself', () => {
    const policy = contentSecurityPolicy(["'self'"]);
    expect(policy).toContain("script-src 'self'");
    expect(policy).not.toContain('unsafe-eval');
    expect(policy).toContain("object-src 'none'");
    expect(policy).toContain("connect-src 'self'");
  });
});

describe('error screen', () => {
  it('ignores blocked autoplay and deliberate aborts but not real errors', () => {
    expect(ignorableError(new DOMException('no', 'NotAllowedError'))).toBe(true);
    expect(ignorableError(new DOMException('stop', 'AbortError'))).toBe(true);
    expect(ignorableError(null, 'ResizeObserver loop completed with undelivered notifications.')).toBe(true);
    expect(ignorableError(new TypeError('x is undefined'))).toBe(false);
  });
});
