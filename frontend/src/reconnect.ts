export const MAX_RECONNECTS = 3;

/**
 * Counts reconnect attempts for the PvP socket. The count may only be reset once the server has
 * answered the authentication: a server that accepts a socket and closes it at once (code 1013 when
 * it is full) must not be able to keep the client reconnecting forever.
 */
export class ReconnectBudget {
  private used = 0;

  get attempt(): number {
    return this.used;
  }

  /** Uses one attempt and returns the wait before it in ms, or null when none are left. */
  take(): number | null {
    if (this.used >= MAX_RECONNECTS) return null;
    this.used += 1;
    return 1500 * 2 ** (this.used - 1);
  }

  reset(): void {
    this.used = 0;
  }
}
