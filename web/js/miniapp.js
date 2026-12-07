// Telegram Mini App bootstrap.
//
// Telegram launches the deck inside its WebView and injects a signed
// `initData` string via window.Telegram.WebApp.initData. We trade that for a
// normal deck session at POST /api/miniapp-auth, then the rest of the deck
// runs exactly as it does in a browser — same token, same routes, same SSE
// stream. No password is typed, and no new privilege is invented: the server
// only mints what the Telegram allowlist already permits.
//
// Loaded BEFORE main.js so the token exists by the time the deck boots. When
// the page is not inside Telegram (no window.Telegram, or empty initData) this
// module does nothing at all, leaving password login untouched.

const TOKEN_KEY = 'theseus-deck-token';

export function telegramInitData() {
  try {
    return (window.Telegram && window.Telegram.WebApp
            && window.Telegram.WebApp.initData) || '';
  } catch (_e) {
    return '';
  }
}

export function isMiniApp() { return telegramInitData().length > 0; }

export function expandMiniApp() {
  try {
    const wa = window.Telegram && window.Telegram.WebApp;
    if (!wa) return;
    wa.ready();
    wa.expand();
    // Match Telegram's own chrome to the deck's CSS token (no hardcoded hex).
    const bg = (typeof getComputedStyle === 'function' && document.documentElement)
      ? getComputedStyle(document.documentElement).getPropertyValue('--bg').trim()
      : '';
    if (bg && wa.setHeaderColor) wa.setHeaderColor(bg);
    if (bg && wa.setBackgroundColor) wa.setBackgroundColor(bg);
  } catch (_e) { /* chrome is cosmetic; never block the deck */ }
}

export async function miniappLogin() {
  const initData = telegramInitData();
  if (!initData) return null;
  const r = await fetch('/api/miniapp-auth', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ initData }),
  });
  if (!r.ok) return null;
  const body = await r.json();
  if (!body || !body.token) return null;
  localStorage.setItem(TOKEN_KEY, body.token);
  return body;
}
