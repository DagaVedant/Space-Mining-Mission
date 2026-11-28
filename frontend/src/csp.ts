/** Origins the game talks to: the page itself, the API and the PvP WebSocket, as cloud.ts builds them. */
export function connectSources(apiUrl: string, wsUrl: string): string[] {
  const sources = new Set<string>(["'self'"]);
  const add = (url: string): void => {
    try {
      sources.add(new URL(url).origin);
    } catch {
      // unset or relative: the page's own origin, already covered by 'self'
    }
  };
  const api = apiUrl.trim().replace(/\/$/, '');
  add(api);
  add(wsUrl.trim() || (api ? api.replace(/^http/, 'ws') : ''));
  return [...sources];
}

export function contentSecurityPolicy(connect: string[]): string {
  return [
    "default-src 'self'",
    "script-src 'self'",
    // the menus set inline style attributes for bars and colours
    "style-src 'self' 'unsafe-inline'",
    // Phaser loads its built-in textures from data: URLs and SVG ship art through blob: URLs
    "img-src 'self' data: blob:",
    "media-src 'self' data: blob:",
    "font-src 'self'",
    `connect-src ${connect.join(' ')}`,
    "worker-src 'self' blob:",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
  ].join('; ');
}
