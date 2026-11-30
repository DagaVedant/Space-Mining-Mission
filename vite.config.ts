import { defineConfig, type Plugin } from 'vite';
import { contentSecurityPolicy } from './frontend/src/csp.ts';

/**
 * Writes the Content-Security-Policy into the built index.html. It is a build step because a
 * policy meta tag is read once while the page parses: changing it later from script does nothing.
 */
function securityPolicy(): Plugin {
  return {
    name: 'asteroid-breaker-csp',
    apply: 'build',
    transformIndexHtml(html) {
      const policy = contentSecurityPolicy();
      return html.replace('<meta charset="UTF-8" />', `<meta charset="UTF-8" />\n    <meta http-equiv="Content-Security-Policy" content="${policy}" />`);
    },
  };
}

export default defineConfig({
  root: 'frontend',
  base: './',
  plugins: [securityPolicy()],
});
