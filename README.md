# ScribdDL Pro 🚀
### High-Performance Universal Scribd Document Downloader & Vector Assembler

A production-ready, high-speed downloader engine and modern front-end for Scribd documents. It automatically bypasses preview limits and delivers 100% complete, original documents in authentic vector quality without distortion.

---

## 🌟 Key Capabilities

- **Universal Multi-Format Compatibility**:
  - **Vector Documents / Reports**: Full extraction of dynamic JSONP page streams (pages 4..N) with automatic injection and original CSS styling.
  - **Embedded Web Fonts**: Auto-resolves and binds Scribd's obfuscated `@font-face` `.woff2` files to prevent scrambled text glyphs.
  - **Scanned Photo Books / Hand-drawn Notes**: Ultra-fast 24-threaded parallel image stitcher with zero image quality loss.
  - **Single-Page Ultra-Tall Captures**: Automatic dimension detection and smart A4 slicing.
- **Official Publisher PDF Fallback**: Built-in support for session cookies (`SCRIBD_COOKIE` environment variable or query param) to download direct Amazon S3 publisher PDFs when available.
- **Smart Cache Validation**: Built-in sanity checks that automatically detect and purge incomplete or blank PDFs, ensuring only 100% verified files are served.
- **Multiple Output Formats**: Supports **PDF**, **DOCX**, and clean **TXT**.
- **Modern Glassmorphic UI**: Fast, responsive web UI with light/dark theme, progress bar, real-time metadata display, and one-click download.

---

## 🛠️ Tech Stack & Requirements

- **Java 17+** and **Maven** (Spring Boot 3 backend in `scribd-downloader-java/`)
- **Google Chrome / Chromium** (headless, for 1:1 vector PDF rendering)
- **PDFBox** (merging, branding and validation of PDFs)
- **Node.js** only to rebuild the UI assets (`scribd-downloader-java/ui-build/`)

---

## 🚀 Quick Start (Local)

```bash
git clone https://github.com/zamanalisandhu/Scribd-DL.git
cd Scribd-DL/scribd-downloader-java
mvn package -DskipTests
java -jar target/scribd-downloader-2.0.0.jar
```

Open `http://localhost:8080`. The same server serves the website and the `/api` endpoints.

---

## ⚙️ Configuration (environment variables)

| Variable | Default | Purpose |
|---|---|---|
| `SITE_URL` | empty | Public address, e.g. `https://scribddl.com`. Used for canonical/OG links, sitemap, robots.txt and the brand link in downloaded files. Empty = the address the site is opened from, and no link in files. |
| `BRAND_URL` | `SITE_URL` | Override for the link printed in downloaded files. |
| `BRAND_ENABLED`, `BRAND_NAME`, `BRAND_TAGLINE` | `true`, `ScribdDL`, `Free Downloader` | Branding of downloaded files. |
| `RENDER_PARALLELISM`, `RENDER_CHUNK_PAGES` | auto | Chrome processes in parallel / pages per render. Auto: 1 x 6 on servers under 1.5 GB RAM, up to 4 x 12 otherwise. |
| `CACHE_TTL_HOURS` | `24` | Generated files are deleted after this many hours. |
| `SCRIBD_COOKIE` | empty | Optional Scribd session for direct publisher downloads. |

---

## ☁️ Deployment

Any server that can run Java and Chrome works (a VPS such as Oracle Cloud Free or Contabo, or Docker).
The root `Dockerfile` builds the app with Chromium and fonts included:

```bash
docker build -t scribddl .
docker run -p 8080:8080 -e SITE_URL=https://yourdomain.com scribddl
```

Behind Nginx or Cloudflare the app reads the `X-Forwarded-*` headers, so set `SITE_URL` or forward the host correctly.

The `frontend/` folder is a static copy of the UI for separate hosting (Vercel, cPanel). Build it with
`SITE_URL=... BACKEND_URL=... npm run sync` in `scribd-downloader-java/ui-build/`; it needs a running backend.

---

## 📄 License
This project is for educational and personal research purposes only. Respect document copyrights and intellectual property.
