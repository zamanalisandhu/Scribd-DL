# UI build

The page no longer uses the Tailwind CDN or the full Lucide library. Styles and icons are built ahead of time.

After editing `src/main/resources/static/index.html`, run:

```
cd scribd-downloader-java/ui-build
npm install
npm run build
```

This writes `static/assets/app.css` (minified Tailwind) and `static/assets/icons.js` (only the icons the page uses), then copies the static site into `frontend/`.
