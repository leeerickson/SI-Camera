// node render.js <svg> <png> <size>: rasterise an icon SVG with the bundled Chromium.
const { chromium } = require('playwright');
const fs = require('fs');
(async () => {
  const [svgPath, out, size] = process.argv.slice(2);
  const svg = fs.readFileSync(svgPath, 'utf8').replace(/width="256" height="256"/, `width="${size}" height="${size}"`);
  const b = await chromium.launch();
  const p = await b.newPage({ viewport: { width: +size, height: +size }, deviceScaleFactor: 1 });
  await p.setContent(`<html><body style="margin:0;background:transparent">${svg}</body></html>`);
  await p.screenshot({ path: out, omitBackground: true, clip: { x: 0, y: 0, width: +size, height: +size } });
  await b.close();
})();
