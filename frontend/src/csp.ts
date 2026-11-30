/** Origins the game talks to: the page itself. */
export function contentSecurityPolicy(): string {
  return [
    "default-src 'self'",
    "script-src 'self'",
    // the menus set inline style attributes for bars and colours
    "style-src 'self' 'unsafe-inline'",
    // Phaser loads its built-in textures from data: URLs and SVG ship art through blob: URLs
    "img-src 'self' data: blob:",
    "media-src 'self' data: blob:",
    "font-src 'self'",
    "connect-src 'self'",
    "worker-src 'self' blob:",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
  ].join('; ');
}
