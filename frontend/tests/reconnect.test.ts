import { describe, expect, it } from 'vitest';
import { MAX_RECONNECTS, ReconnectBudget } from '../src/reconnect';

describe('ReconnectBudget', () => {
  it('backs off and gives up after the last attempt', () => {
    const budget = new ReconnectBudget();
    const waits = Array.from({ length: MAX_RECONNECTS }, () => budget.take());
    expect(waits).toEqual([1500, 3000, 6000]);
    expect(budget.take()).toBeNull();
    expect(budget.attempt).toBe(MAX_RECONNECTS);
  });

  it('keeps counting when the server accepts sockets and closes them without answering', () => {
    // open alone never resets, so a server that closes with 1013 at once ends the retries
    const budget = new ReconnectBudget();
    let connections = 0;
    while (budget.take() !== null) connections += 1;
    expect(connections).toBe(MAX_RECONNECTS);
  });

  it('starts over once the server has answered the authentication', () => {
    const budget = new ReconnectBudget();
    budget.take();
    budget.take();
    budget.reset();
    expect(budget.attempt).toBe(0);
    expect(budget.take()).toBe(1500);
  });
});
