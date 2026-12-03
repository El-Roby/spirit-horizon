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
  const origin = 'http://127.0.0.1:' + server.address().port;
  const browser = await chromium.launch({channel:'chrome', args:['--enable-webgl','--enable-unsafe-swiftshader']});
  try {
    const page = await browser.newPage({...devices['Galaxy S9+'], viewport:{width:412,height:846}});
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(origin);
    await page.locator('#plan-open').tap({timeout:65000});
    for (const [name, value] of Object.entries({from:'Lille 59000', to:'Nice 06000', battery:'60', reserve:'15'})) {
      await page.locator('input[name="' + name + '"]').fill(value);
    }
    await page.locator('#plan-submit').tap();
    for (const selector of ['#plan-start-choice','#plan-end-choice']) {
      const input = page.locator(selector);
      await input.waitFor();
      await input.selectOption('0');
    }
    await page.locator('#plan-submit').tap();
    await page.locator('#plan-charge').tap({timeout:75000});
    assert(await page.locator('#plan-stops li').count() >= 2);
    assert(parseInt(await page.locator('#plan-charge span').textContent(), 10) >= 15);
    assert.match(await page.locator('#plan-timing').textContent(), /Total estimé/);
    assert.deepEqual(errors, []);
    if (process.env.HORIZON_SCREENSHOT) await page.screenshot({path:process.env.HORIZON_SCREENSHOT});
    console.log('Lille → Nice : plusieurs arrêts visibles et total estimé affiché.');
  } finally { await browser.close(); }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
}).finally(() => server.close());
