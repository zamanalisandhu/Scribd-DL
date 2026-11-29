// Builds assets/icons.js: only the Lucide icons used by index.html, plus a tiny
// drop-in replacement for lucide.createIcons() (same <i data-lucide="..."> markup).
const fs = require('fs');
const { icons } = require('lucide');

const [, , htmlPath, outPath] = process.argv;
const html = fs.readFileSync(htmlPath, 'utf8');

const names = new Set();
for (const m of html.matchAll(/data-lucide="([a-z0-9-]+)"/g)) names.add(m[1]);
// icons passed as arguments to setBar()/setStatus() and rendered via data-lucide="${icon}"
for (const m of html.matchAll(/(?:setBar|setStatus)\([^,]*,\s*'([a-z0-9-]+)'/g)) names.add(m[1]);

const pascal = (n) => n.split('-').map((p) => p.charAt(0).toUpperCase() + p.slice(1)).join('');
const esc = (v) => String(v).replace(/&/g, '&amp;').replace(/"/g, '&quot;');
const toSvgChildren = (node) =>
  node.map(([tag, attrs]) => `<${tag} ${Object.entries(attrs).map(([k, v]) => `${k}="${esc(v)}"`).join(' ')}/>`).join('');

const out = {};
const missing = [];
for (const name of [...names].sort()) {
  const icon = icons[pascal(name)];
  if (!icon) { missing.push(name); continue; }
  // lucide >= 0.300 icon format: [[tag, attrs], ...]
  const node = Array.isArray(icon[2]) ? icon[2] : icon;
  out[name] = toSvgChildren(node);
}
if (missing.length) {
  console.error('Missing icons:', missing.join(', '));
  process.exit(1);
}

const js = `/* Lucide icons subset (ISC License, https://lucide.dev) generated for ScribdDL. */
(function () {
  var I = ${JSON.stringify(out)};
  var NS = 'http://www.w3.org/2000/svg';
  function createIcons() {
    var els = document.querySelectorAll('i[data-lucide]');
    for (var i = 0; i < els.length; i++) {
      var el = els[i], name = el.getAttribute('data-lucide'), body = I[name];
      if (!body) continue;
      var svg = document.createElementNS(NS, 'svg');
      svg.setAttribute('xmlns', NS);
      svg.setAttribute('width', '24');
      svg.setAttribute('height', '24');
      svg.setAttribute('viewBox', '0 0 24 24');
      svg.setAttribute('fill', 'none');
      svg.setAttribute('stroke', 'currentColor');
      svg.setAttribute('stroke-width', '2');
      svg.setAttribute('stroke-linecap', 'round');
      svg.setAttribute('stroke-linejoin', 'round');
      svg.setAttribute('aria-hidden', 'true');
      for (var a = 0; a < el.attributes.length; a++) {
        var at = el.attributes[a];
        if (at.name !== 'data-lucide' && at.name !== 'class') svg.setAttribute(at.name, at.value);
      }
      svg.setAttribute('class', ('lucide lucide-' + name + ' ' + (el.getAttribute('class') || '')).trim());
      svg.setAttribute('data-lucide', name);
      svg.innerHTML = body;
      el.parentNode.replaceChild(svg, el);
    }
  }
  window.lucide = { createIcons: createIcons };
})();
`;
fs.writeFileSync(outPath, js);
console.log(`icons.js: ${Object.keys(out).length} icons, ${js.length} bytes`);
