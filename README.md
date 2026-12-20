# Scribd Downloader – Backend API

Spring Boot API that turns a public Scribd document into a PDF, Word (DOCX) or TXT file.
PDFs are rendered with headless Google Chrome as vector pages, so text in every language
(Hindi, Urdu, Arabic, …) matches the original. The website lives in a separate frontend repo.

## API

| Endpoint | What it does |
|---|---|
| `GET /api/scribd?url=…` | Document info (title, pages, preview text) |
| `GET /api/download?url=…&format=pdf\|docx\|txt` | Builds and returns the file |
| `GET /api/progress?doc_id=…` | Build progress, including place in the download line |
| `GET /api/health` | Health check and wake-up ping; also shows whether Chrome is available and how its last run ended |
| `GET /api/diag` | Server internals; only when `DIAG_ENABLED=true` |

Errors the frontend recognises: `SCRIBD_UNREACHABLE` (server cannot reach Scribd),
`RATE_LIMITED` (HTTP 429), `SERVER_BUSY` (HTTP 503, download line full),
`TOO_LARGE_FOR_PDF` (HTTP 422), `RENDER_FAILED` (PDF could not be built with its text).

## Run locally

Needs JDK 21, Maven and Google Chrome (or Chromium/Edge).

```bash
mvn spring-boot:run          # or: mvn package && java -jar target/scribd-downloader-2.0.0.jar
```

The API listens on `http://localhost:8080`. On Windows, `run.bat` does the same.

## Settings (environment variables)

| Variable | Default | Meaning |
|---|---|---|
| `PORT` | `8080` | HTTP port |
| `FRONTEND_ORIGIN` | `*` | Frontend address(es) allowed to call the API, comma-separated. Set it in production. |
| `MAX_CONCURRENT_DOWNLOADS` | auto | Files built at once (auto: 1 under 1.5 GB RAM, 2 under 6 GB, else 3). Others wait in line. |
| `MAX_WAITING_DOWNLOADS` | `20` | Line length before new downloads get `SERVER_BUSY` |
| `MAX_WAIT_SECONDS` | `900` | Longest wait in line |
| `RATE_LIMIT_ENABLED` | `true` | Per-IP limits |
| `RATE_LIMIT_INFO_PER_MINUTE` | `20` | Document lookups per IP per minute |
| `RATE_LIMIT_DOWNLOADS_PER_10MIN` | `8` | Downloads per IP per 10 minutes |
| `TRUSTED_PROXY_HOPS` | `1` | Proxies that add the visitor IP to `X-Forwarded-For` (Render 1, Render behind Cloudflare 2, direct 0) |
| `PDF_MAX_PAGES` | auto | Largest PDF in pages (auto: 150 under 1.5 GB RAM, 600 under 3 GB, else no limit; `-1` = no limit). Bigger documents get `TOO_LARGE_FOR_PDF` (HTTP 422); TXT/DOCX are not limited. |
| `RENDER_PARALLELISM` | auto | Chrome processes per download (auto from memory and CPUs) |
| `RENDER_CHUNK_PAGES` | auto | Pages per Chrome render |
| `CACHE_TTL_HOURS` | `24` | Generated files are deleted after this long |
| `BRAND_ENABLED` / `BRAND_NAME` / `BRAND_TAGLINE` / `BRAND_URL` | on / ScribeDownloader / Free Online Tool / https://dcribddl.vercel.app | Branding added to downloaded files |
| `SCRIBD_COOKIE` | none | Optional Scribd session cookie |
| `BLOCKED_DOCS` | none | Documents blocked after a copyright notice: IDs or Scribd links, separated by commas or spaces. They get `DOC_BLOCKED` (HTTP 451). |
| `DIAG_ENABLED` | `false` | Turns on `/api/diag` |

## Deploy

**Render (free):** New > Blueprint > this repo. `render.yaml` creates a free Docker web service with
a health check. Then set `FRONTEND_ORIGIN` and `BRAND_URL` to the frontend's address.
On 512 MB the API builds one file at a time and PDFs up to 150 pages; larger documents can be
downloaded as DOCX or TXT.

**VPS:** install Docker, then

```bash
docker build -t scribd-api .
docker run -d --restart unless-stopped -p 8080:8080 \
  -e FRONTEND_ORIGIN=https://yourdomain.com -e TRUSTED_PROXY_HOPS=0 scribd-api
```

Put Caddy or Nginx in front for HTTPS (then `TRUSTED_PROXY_HOPS=1`).
