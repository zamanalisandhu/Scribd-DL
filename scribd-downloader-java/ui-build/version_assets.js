// Adds a content hash to the asset URLs in index.html (assets/app.css?v=<hash>) so browsers can
// cache them for a year and still pick up new versions right after a deploy.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const staticDir = path.resolve(__dirname, '../src/main/resources/static');
const htmlPath = path.join(staticDir, 'index.html');
let html = fs.readFileSync(htmlPath, 'utf8');

for (const asset of ['assets/app.css', 'assets/icons.js']) {
  const hash = crypto.createHash('sha256').update(fs.readFileSync(path.join(staticDir, asset))).digest('hex').slice(0, 10);
  const re = new RegExp(asset.replace(/[.]/g, '\\.') + '(\\?v=[0-9a-f]+)?', 'g');
  html = html.replace(re, `${asset}?v=${hash}`);
  console.log(`${asset}?v=${hash}`);
}
fs.writeFileSync(htmlPath, html);
