# Custom Domain Setup

This guide covers front-end (GitHub Pages) and API (Render) custom domains.

## 1) Choose domains

- Frontend: `play.example.com`
- API: `api.example.com`

Using separate subdomains keeps static and API traffic isolated.

## 2) Configure DNS

- Create `CNAME` for frontend subdomain pointing to `<owner>.github.io`.
- Create `CNAME` for API subdomain pointing to the Render service target.
- Keep low TTL (for example 300s) during migration.

## 3) Configure GitHub Pages

1. Repository -> `Settings` -> `Pages`.
2. Set custom domain to frontend domain.
3. Enable HTTPS once DNS resolves.
4. Commit/update `frontend/public/CNAME` if your Pages setup requires it.

## 4) Configure Render

1. Open the Render web service.
2. Add custom domain under service settings.
3. Verify DNS ownership.
4. Ensure TLS certificate is issued and active.

## 5) Update application configuration

- Set `ALLOWED_ORIGINS` in Render to include the frontend custom domain.
- Update GitHub Actions variables:
  - `VITE_API_URL` to `https://api.example.com`
  - `VITE_WS_URL` to `wss://api.example.com/ws`
  - `API_LIVE_URL` to `https://api.example.com/api/live`
  - `UPTIME_SITE_URL` to `https://play.example.com`
  - `UPTIME_API_LIVE_URL` to `https://api.example.com/api/live`

## 6) Validate

- Run CI deploy and smoke test.
- Confirm browser load, login, cloud save, and PvP connect.
- Confirm uptime workflow passes with new domains.
