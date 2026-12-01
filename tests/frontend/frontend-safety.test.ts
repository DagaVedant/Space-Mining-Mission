import { describe, expect, it } from 'vitest';
import { KEY_AIM_SPEED, turnAim } from '../../frontend/src/aim';
import { contentSecurityPolicy } from '../../frontend/src/csp';
import { escapeHtml } from '../../frontend/src/html';
import { defaultSettings, normalizeSettings } from '../../frontend/src/settings';
import { ignorableError } from '../../frontend/src/status';

describe('escapeHtml', () => {
  it('neutralises markup and attribute breakouts', () => {
    expect(escapeHtml('<img src=x onerror="alert(1)">')).toBe('&lt;img src=x onerror=&quot;alert(1)&quot;&gt;');
    expect(escapeHtml("it's & done")).toBe('it&#39;s &amp; done');
    expect(escapeHtml(42)).toBe('42');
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
  it('keeps scripts to the site itself and connections to it and the game server', () => {
    const policy = contentSecurityPolicy();
    expect(policy).toContain("script-src 'self'");
    expect(policy).not.toContain('unsafe-eval');
    expect(policy).toContain("object-src 'none'");
    expect(policy).toContain("connect-src 'self' https://asteroid-breaker-api.onrender.com;");
    expect(policy).not.toContain('api.example.com');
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
