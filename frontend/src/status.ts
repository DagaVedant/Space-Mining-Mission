import type { NetworkState } from './cloud';

const OFFLINE = 'You are offline. The campaign still plays; online features return when you reconnect.';
const CRASHED = 'Something went wrong in the game. Reload to continue; your saved progress is kept.';

let menuReady = false;

function startupBox(): HTMLElement | null {
  return document.getElementById('startup-state');
}

function setNetwork(message: string): void {
  const box = document.getElementById('network-state');
  if (!box) return;
  box.textContent = message;
  box.hidden = !message;
}

function reloadButton(): HTMLButtonElement {
  const button = document.createElement('button');
  button.type = 'button';
  button.textContent = 'Reload';
  button.addEventListener('click', () => window.location.reload());
  return button;
}

/** Replaces the loading notice with an error and a reload button. */
export function showStartupError(message: string): void {
  const box = startupBox();
  if (!box) return;
  box.hidden = false;
  box.classList.add('fatal');
  box.setAttribute('role', 'alert');
  box.replaceChildren(Object.assign(document.createElement('p'), { textContent: message }), reloadButton());
  box.querySelector('button')?.focus();
}

/** A banner over the running game, so an error never leaves a blank or frozen screen without a way out. */
function showErrorBanner(message: string): void {
  if (!menuReady) {
    showStartupError(message);
    return;
  }
  let box = document.getElementById('error-state');
  if (!box) {
    box = document.createElement('div');
    box.id = 'error-state';
    box.setAttribute('role', 'alert');
    document.body.appendChild(box);
  }
  const dismiss = document.createElement('button');
  dismiss.type = 'button';
  dismiss.textContent = 'Dismiss';
  dismiss.addEventListener('click', () => box.remove());
  box.replaceChildren(Object.assign(document.createElement('p'), { textContent: message }), reloadButton(), dismiss);
}

/** Errors that are noise rather than a broken game. */
export function ignorableError(reason: unknown, message = ''): boolean {
  const name = reason instanceof Error || reason instanceof DOMException ? reason.name : '';
  // audio that the browser will not autoplay, and fetches cancelled on purpose
  if (name === 'NotAllowedError' || name === 'AbortError') return true;
  return /ResizeObserver loop/.test(message || (reason instanceof Error ? reason.message : ''));
}

export function installErrorScreen(): void {
  window.addEventListener(
    'rockbreaker-menu-ready',
    () => {
      menuReady = true;
      const box = startupBox();
      if (box && !box.classList.contains('fatal')) box.hidden = true;
    },
    { once: true },
  );
  window.addEventListener('offline', () => setNetwork(OFFLINE));
  window.addEventListener('online', () => setNetwork(''));
  if (!navigator.onLine) setNetwork(OFFLINE);
  window.addEventListener('rockbreaker-network-status', (event) => {
    const detail = (event as CustomEvent<{ state: NetworkState; message: string }>).detail;
    setNetwork(detail.state === 'idle' && !navigator.onLine ? OFFLINE : detail.message);
  });
  // captured on this page only; nothing is reported to any server
  window.addEventListener('error', (event) => {
    if (ignorableError(event.error, event.message)) return;
    console.error('Uncaught error', event.error ?? event.message);
    showErrorBanner(CRASHED);
  });
  window.addEventListener('unhandledrejection', (event) => {
    if (ignorableError(event.reason)) return;
    console.error('Unhandled promise rejection', event.reason);
    showErrorBanner(CRASHED);
  });
}
