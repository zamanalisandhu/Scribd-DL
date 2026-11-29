// Copies the built static site into ../../frontend (Vercel / A2 copy of the UI).
const fs = require('fs');
const path = require('path');
const src = path.resolve(__dirname, '../src/main/resources/static');
const dst = path.resolve(__dirname, '../../frontend');
fs.cpSync(src, dst, { recursive: true });
console.log('frontend synced from', src);
