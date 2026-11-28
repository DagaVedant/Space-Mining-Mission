import { defineConfig, loadEnv, type Plugin } from 'vite';
import { connectSources, contentSecurityPolicy } from './src/csp.ts';

/**
 * Writes the Content-Security-Policy into the built index.html. It is a build step because a
 * policy meta tag is read once while the page parses: changing it later from script does nothing.
 */
function securityPolicy(apiUrl: string, wsUrl: string): Plugin {
  return {
    name: 'asteroid-breaker-csp',
    apply: 'build',
    transformIndexHtml(html) {
      const policy = contentSecurityPolicy(connectSources(apiUrl, wsUrl));
      return html.replace('<meta charset="UTF-8" />', `<meta charset="UTF-8" />\n    <meta http-equiv="Content-Security-Policy" content="${policy}" />`);
    },
  };
}

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), 'VITE_');
  return {
    base: './',
    plugins: [securityPolicy(env.VITE_API_URL ?? '', env.VITE_WS_URL ?? '')],
    server: {
      proxy: {
        '/api': 'http://localhost:3001',
        '/ws': { target: 'ws://localhost:3001', ws: true },
      },
    },
  };
});
