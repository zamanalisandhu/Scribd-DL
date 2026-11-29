// Copies the built static site into ../../frontend (a copy of the UI for separate static hosting).
//
// The Spring app fills in __SITE_URL__ per request. A static copy cannot, so it is filled in here:
//   SITE_URL     public address of the frontend, e.g. https://scribddl.com (empty = relative links)
//   BACKEND_URL  address of the Java backend when it runs on another host, e.g. https://api.scribddl.com
//                (empty = same host, e.g. behind a reverse proxy that forwards /api)
const fs = require('fs');
const path = require('path');

const src = path.resolve(__dirname, '../src/main/resources/static');
const dst = path.resolve(__dirname, '../../frontend');
const siteUrl = (process.env.SITE_URL || '').replace(/\/+$/, '');
const backendUrl = (process.env.BACKEND_URL || '').replace(/\/+$/, '');

fs.cpSync(src, dst, { recursive: true });

for (const name of ['index.html', 'privacy.html', 'terms.html', 'robots.txt', 'sitemap.xml']) {
  const file = path.join(dst, name);
  if (!fs.existsSync(file)) continue;
  let text = fs.readFileSync(file, 'utf8').split('__SITE_URL__').join(siteUrl);
  if (name === 'index.html') {
    text = text.replace("const BACKEND_URL = '';", `const BACKEND_URL = '${backendUrl}';`);
  }
  fs.writeFileSync(file, text);
}

console.log('frontend synced from', src);
console.log('  SITE_URL   =', siteUrl || '(not set: relative links)');
console.log('  BACKEND_URL=', backendUrl || '(not set: same host)');
