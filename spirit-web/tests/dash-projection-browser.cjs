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
    await page.locator('#dash-open').tap({timeout:65000});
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
    await page.getByText('Prochaine recharge', {exact:true}).waitFor({timeout:90000});
    const original = await page.locator('#dash-target').textContent();
    assert(await page.locator('#plan-result').isHidden());
    await page.evaluate(() => window.spiritReceiveLive({battery:100,batteryAt:Date.now(),
      positionAt:Date.now(),latitude:46.189327,longitude:6.243054,accuracy:8}));
    assert.equal(await page.locator('#dash-target').textContent(), original);
    assert.match(await page.locator('#dash-battery-source').textContent(), /Vgate en direct/);
    assert.match(await page.locator('#dash-distance').textContent(), /km/);
    assert(await page.locator('#dash-guide').isVisible());
    assert.match(await page.locator('#dash-destination-name').textContent(), /Biarritz/);
    assert.match(await page.locator('#dash-destination-soc').textContent(), /% au plan/);
    await page.locator('.dash-spirit summary').tap();
    assert.match(await page.locator('#dash-range').textContent(), /350 km d’autonomie estimée/);
    await page.locator('.dash-spirit summary').tap();
    const bounds = await page.locator('.dash-trip').boundingBox();
    assert(bounds && bounds.height < 300 && bounds.x >= 0 && bounds.x + bounds.width <= 412);
    await page.locator('#dash-guide').blur();
    await page.waitForTimeout(1500);
    await page.screenshot({path:process.env.SPIRIT_DASH_SCREENSHOT});
    await page.setViewportSize({ width: 640, height: 900 });
    const projected = await page.locator('.dash-trip').boundingBox();
    assert(projected && projected.x + projected.width <= 640 && projected.y + projected.height <= 900);
    if (process.env.SPIRIT_PROJECTION_SCREENSHOT) {
      await page.waitForTimeout(1500);
      await page.screenshot({path:process.env.SPIRIT_PROJECTION_SCREENSHOT});
    }
    await page.locator('#dash-details').tap();
    await page.locator('#plan-exit').tap();
    assert.match(await page.locator('#dash-target').textContent(), /Choisis une destination/);
    assert.deepEqual(errors, []);
    console.log('Dashboard portrait, borne, distance, batterie et accès au guidage vérifiés.');
  } finally { await browser.close(); }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
}).finally(() => server.close());
