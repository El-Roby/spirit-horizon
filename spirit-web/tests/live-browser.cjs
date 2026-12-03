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
  const url = 'http://127.0.0.1:' + server.address().port;
  const browser = await chromium.launch({channel:'chrome', args:['--enable-webgl','--enable-unsafe-swiftshader']});
  try {
    const page = await browser.newPage({...devices['Galaxy S9+'], viewport:{width:412,height:846}});
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    await page.goto(url);
    await page.locator('#plan-open').tap({timeout:65000});
    for (const [key,value] of Object.entries({from:'Annemasse',to:'Biarritz',battery:'100',reserve:'15'})) {
      await page.locator('input[name="' + key + '"]').fill(value);
    }
    await page.locator('#plan-submit').tap();
    for (const key of ['#plan-start-choice','#plan-end-choice']) {
      await page.locator(key).waitFor();
      await page.selectOption(key,'0');
    }
    await page.locator('#plan-submit').tap();
    await page.locator('#plan-charge').tap({timeout:75000});
    await page.evaluate(() => {
      function tick(battery) {
        return window.spiritReceiveLive({battery,batteryAt:Date.now(),positionAt:Date.now(),
          latitude:46.189327,longitude:6.243054,accuracy:8});
      }
      tick(100);
      window.testTelemetry = tick;
    });
    assert.equal(await page.locator('#plan-live-alert').textContent(), '');
    assert(await page.locator('#plan-live-ahead').isVisible());
    assert.match(await page.locator('#plan-live-next').textContent(), /estimés à la borne/);
    assert.match(await page.locator('#plan-live-navigation').getAttribute('href'),
      /^\/navigate\?lng=-?[0-9.]+&lat=-?[0-9.]+$/);
    assert.match(await page.locator('#plan-live-consumption').textContent(), /hypothèse de départ/);
    await page.evaluate(() => window.testTelemetry(21));
    assert(await page.locator('#plan-live-navigation').isHidden());
    assert.equal(await page.locator('#plan-live-alert').textContent(), '');
    await page.evaluate(() => {
      window.testTelemetry(20);
      setInterval(() => window.testTelemetry(20), 3000);
    });
    await page.getByText(/Une borne rapide plus tôt est disponible/).waitFor({timeout:65000});
    await page.evaluate(() => window.spiritCarCommand(1, -1));
    await page.waitForFunction(() => window.spiritCarJob?.job === 1);
    const choices = await page.evaluate(() => window.spiritCarJob.options);
    assert(choices.length > 0 && choices.length <= 3);
    await page.evaluate(() => window.spiritCarCommand(2, 0));
    await page.waitForFunction(() => window.spiritCarJob?.job === 2, null, {timeout:100000});
    assert.equal(await page.evaluate(() => window.spiritCarJob.station?.name), choices[0].name);
    await page.getByText(/Position GPS →/).waitFor({timeout:100000});
    const station = await page.evaluate(() => window.testTelemetry(20));
    assert(station?.live);
    assert.equal(station.name, await page.locator('#plan-stops li strong').first().textContent());
    assert(station.km > 0 && station.arrival >= 5);
    await page.locator('#plan-direct').tap();
    assert.equal(await page.evaluate(() => window.testTelemetry(20)), null);
    assert.deepEqual(errors, []);
    console.log('Batterie simulée 21 → 20 %, alternative recherchée et trajet recalculé depuis le GPS.');
  } finally { await browser.close(); }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
}).finally(() => server.close());
