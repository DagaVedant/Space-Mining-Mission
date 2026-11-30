/**
 * GitHub Pages cannot send frame-ancestors, and a meta CSP cannot set it, so the page guards itself:
 * inside someone else's frame it does not start the game or restore the signed-in session. It shows a
 * link that opens the game in its own tab instead, so a page cannot overlay or click through the game.
 */
export function isFramed(win: { top: unknown; self: unknown }): boolean {
  try {
    return win.top !== win.self;
  } catch {
    // reading the top window can throw across origins; a page that cannot see its top is framed
    return true;
  }
}

/** The address of the game itself, without any query or fragment a framing page might have added. */
export function gameAddress(loc: { origin: string; pathname: string }): string {
  return loc.origin + loc.pathname;
}

/** Replaces the loading notice with a plain message and a link that leaves the frame. */
export function showFramedNotice(doc: Document, href: string): void {
  const box = doc.getElementById('startup-state');
  const link = Object.assign(doc.createElement('a'), { href, target: '_top', textContent: 'Open Asteroid Breaker in its own tab' });
  const note = Object.assign(doc.createElement('p'), {
    textContent: 'For your safety, Asteroid Breaker does not run inside another web page.',
  });
  if (!box) {
    doc.body.replaceChildren(note, link);
    return;
  }
  box.hidden = false;
  box.classList.add('framed');
  box.replaceChildren(note, link);
  link.focus();
}
