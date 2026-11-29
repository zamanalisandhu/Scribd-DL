# Scribd Downloader - Static Frontend Copy

This folder is a copy of the website UI for hosting it separately from the Java backend
(Vercel, cPanel / shared hosting). It does **not** work on its own: it needs a running backend.

The normal setup is simpler: run the Java app (`scribd-downloader-java/`) and it serves this same UI
and the API together, e.g. at `http://localhost:8080`.

---

## Building this copy

The copy is generated from `scribd-downloader-java/src/main/resources/static`. In
`scribd-downloader-java/ui-build/` run:

```bash
SITE_URL=https://yourdomain.com BACKEND_URL=https://api.yourdomain.com npm run sync
```

- `SITE_URL`: public address of this frontend (canonical, Open Graph, sitemap links). Empty = relative links.
- `BACKEND_URL`: address of the Java backend. Empty = same host (e.g. a reverse proxy forwarding `/api`).

The backend allows cross-origin requests, so the frontend and backend can live on different hosts.

## Hosting

- **Vercel:** import the repository and set the Root Directory to `frontend`.
- **cPanel:** upload the contents of this folder to `public_html`.
