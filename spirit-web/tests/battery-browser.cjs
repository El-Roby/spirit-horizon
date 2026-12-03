const { chromium, devices } = require(process.env.HORIZON_PLAYWRIGHT || 'playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const http = require('node:http');
const path = require('node:path');
const root = path.join(__dirname, '..', 'public');
const types = {'.mjs':'text/javascript','.js':'text/javascript','.html':'text/html','.css':'text/css','.png':'image/png'};
const server = http.createServer(async (req, res) => {
  const { pathname } = new URL(req.url, 'http://localhost');
  const file = path.resolve(root, '.' + (pathname === '/' ? '/index.html' : pathname));
  if (!file.startsWith(root + path.sep)) return res.writeHead(404).end();
  try {
    res.setHeader('content-type', types[path.extname(file)] || 'text/plain');
    res.end(await fs.readFile(file));
  } catch { res.writeHead(404).end(); }
});


(async () => {
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const base = 'http://127.0.0.1:' + server.address().port;
  const browser = await chromium.launch({channel:'chrome', args:['--enable-webgl','--enable-unsafe-swiftshader']});
  try {
    const page = await browser.newPage({...devices['Galaxy S9+'], viewport:{width:412,height:846}});
    await page.goto(base + '/#spirit=vgate&soc=60.5&at=' + Date.now());
    const source = page.locator('#plan-battery-source');
    const input = page.locator('input[name="battery"]');
    await page.locator('#plan-dialog').waitFor({timeout:65000});
    assert.equal(await input.inputValue(), '60.5');
    assert.match(await source.textContent(), /Lu via Vgate/);
    assert.equal(new URL(page.url()).hash, '');
    await input.fill('61');
    assert(await source.isHidden());
    await page.evaluate(() => { location.hash = 'spirit=vgate&soc=60&at=' + Date.now(); });
    await page.waitForFunction(() => document.querySelector('input[name="battery"]').value === '60');
    assert.match(await source.textContent(), /Lu via Vgate/);
    await page.evaluate(() => { location.hash = 'spirit=vgate&soc=60&at=' + (Date.now() - 300000); });
    await page.waitForFunction(() => document.querySelector('input[name="battery"]').value === '');
    await page.locator('#plan-dialog').waitFor({timeout:65000});
    assert.equal(await input.inputValue(), '');
    assert.match(await source.textContent(), /expirée/);
    console.log('Import tactile : mesure fraîche, édition, suppression du fragment et expiration vérifiées.');
  } finally { await browser.close(); }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
}).finally(() => server.close());
