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
  const screenshotDir = process.env.HORIZON_SCREENSHOTS;
  if (screenshotDir) await fs.mkdir(screenshotDir, { recursive: true });
  const browser = await chromium.launch({channel:'chrome', args:['--enable-webgl','--enable-unsafe-swiftshader']});
  try {
    for (const [name, config] of [
      ['Mac', {viewport:{width:1440,height:900},deviceScaleFactor:2}],
      ['S23', {...devices['Galaxy S9+'], viewport:{width:412,height:846},deviceScaleFactor:3.5}],
    ]) {
      const page = await browser.newPage(config);
      const errors = [];
      const failed = [];
      const dem = [];
      page.on('pageerror', error => errors.push(error.message));
      page.on('requestfailed', r => failed.push([r.failure().errorText, r.url()]));
      page.on('console', m => { if(m.type()==='warning' || m.type()==='error') console.log(name,m.text().slice(0,300)); });
      page.on('response', r => { if (r.ok() && r.url().includes('/terrarium/')) dem.push(r.url()); });
      await page.goto(base);
      const spirit = page.locator('#spirit');
      await spirit.click();
      assert.equal(await spirit.getAttribute('aria-expanded'), 'true');
      assert(await page.getByText('17,4 kWh/100 km').isVisible());
      await page.keyboard.press('Escape');
      assert.equal(await spirit.getAttribute('aria-expanded'), 'false');
      await page.waitForFunction(() => !document.querySelector('#explore').disabled, null, {timeout:60000})
        .catch(e => { throw new Error(JSON.stringify({name,status:'Carte indisponible',errors,failed,dem}), {cause:e}); });
      assert(dem.length > 0);
      const bbox = await page.locator('#map canvas').boundingBox();
      assert.equal(bbox.width, config.viewport.width);
      assert.equal(bbox.height, config.viewport.height);
      console.log(name, 'terrain',dem.length, 'tuiles', 'canvas', await page.locator('#map canvas').getAttribute('width'));
      if (name === 'S23') {
        for (const viewport of [{width:320,height:520}, config.viewport]) {
          await page.setViewportSize(viewport);
          const verifyLayout = async () => {
            const card = await page.locator('aside').boundingBox();
            const credits = await page.locator('.maplibregl-ctrl-attrib').boundingBox();
            const play = await page.locator('#explore').boundingBox();
            const zoom = await page.locator('.maplibregl-ctrl-group').boundingBox();
            assert(credits.y + credits.height <= zoom.y);
            assert(zoom.y + zoom.height <= play.y);
            assert(play.y + play.height <= card.y);
            assert(card.y + card.height <= viewport.height - 49);
            assert(card.width >= viewport.width - 30);
          };
          await verifyLayout();
          await spirit.tap();
          await verifyLayout();
          assert(await page.getByText('17,4 kWh/100 km').isVisible());
          if (screenshotDir && viewport === config.viewport) {
            await page.screenshot({path:path.join(screenshotDir,'S23-details.jpg'),type:'jpeg',quality:83});
          }
          await spirit.tap();
        }
      }
      if (screenshotDir) {
        await page.mouse.move(config.viewport.width / 2, config.viewport.height / 2);
        await spirit.evaluate(button => button.blur());
        await page.screenshot({path:path.join(screenshotDir,name+'.jpg'),type:'jpeg',quality:83});
      }
      await page.locator('#explore').click();
      assert(await page.getByRole('button',{name:'Arrêter'}).isVisible());
      await page.getByRole('button',{name:'Explorer le relief'}).waitFor({timeout:22000});
      await page.locator('#reset').click();
      await page.locator('#explore').click();
      await page.keyboard.press('Escape');
      assert(await page.getByRole('button',{name:'Explorer le relief'}).isVisible());
      await page.emulateMedia({reducedMotion:'reduce'});
      await page.locator('#explore').click();
      assert(await page.getByRole('button',{name:'Explorer le relief'}).isVisible());
      if (name === 'S23') {
        const remaining = page.locator('#stat-primary');
        const arrival = page.locator('#stat-secondary');
        const route = page.locator('#trip-route');
        await spirit.tap();
        const low = page.getByRole('button', { name: '12 % batterie basse' });
        const standard = page.getByRole('button', { name: '87 % standard' });
        await low.tap();
        assert.equal(await low.getAttribute('aria-pressed'), 'true');
        assert.equal(await remaining.textContent(), '12 %');
        await standard.tap();
        assert.equal(await standard.getAttribute('aria-pressed'), 'true');
        assert.equal(await remaining.textContent(), '87 %');
        await low.tap();
        assert.equal(await remaining.textContent(), '12 %');
        await spirit.tap();
        await page.locator('#trip').tap();
        const warning = page.locator('#reserve-warning');
        assert(await warning.isVisible());
        assert(await route.isVisible());
        assert.equal(await arrival.textContent(), '9 %');
        await page.waitForFunction(() => parseFloat(document.querySelector('#stat-primary').textContent.replace(',', '.')) < 14, null, {timeout:5000});
        await page.getByRole('button',{name:'Pause trajet'}).tap();
        const pausedDistance = await remaining.textContent();
        if (screenshotDir) {
          await page.screenshot({path:path.join(screenshotDir,'S23-trajet.jpg'),type:'jpeg',quality:83});
        }
        await page.waitForTimeout(600);
        assert.equal(await remaining.textContent(), pausedDistance);
        assert.equal(await arrival.textContent(), '9 %');
        await page.getByRole('button',{name:'Reprendre'}).tap();
        const recharge = page.getByRole('button',{name:'Recharger', exact:true});
        await recharge.waitFor({timeout:17000});
        assert(await page.getByText('Borne fictive · +8 kWh').isVisible());
        assert.equal(await remaining.textContent(), '7,4 km');
        if (screenshotDir) {
          await page.screenshot({path:path.join(screenshotDir,'S23-recharge.jpg'),type:'jpeg',quality:83});
        }
        await recharge.tap();
        assert(await warning.isHidden());
        assert.equal(await arrival.textContent(), '18 %');
        await page.getByRole('button',{name:'Rejouer'}).waitFor({timeout:18000});
        assert.equal(await remaining.textContent(), '0,0 km');
        assert.equal(await route.textContent(), 'Arrivée simulée · Argentière');
        await page.getByRole('button',{name:'Rejouer'}).tap();
        await recharge.waitFor({timeout:17000});
        await page.getByRole('button',{name:'Continuer sans recharge'}).tap();
        assert(await warning.isVisible());
        assert.equal(await arrival.textContent(), '9 %');
        assert(await page.getByRole('button',{name:'Pause trajet'}).isVisible());
        await page.locator('#reset').click();
        assert(await route.isHidden());
        assert(await warning.isHidden());
        assert.equal(await remaining.textContent(), '12 %');

        await page.setViewportSize({width:750,height:302});
        await spirit.click();
        assert(await page.getByText('17,4 kWh/100 km').isVisible());
        const tile = await spirit.boundingBox();
        const play = await page.locator('#explore').boundingBox();
        assert(tile.x + tile.width < play.x);
        assert(play.x + play.width < 750);
        const panel = await page.locator('aside').boundingBox();
        const header = await page.locator('header').boundingBox();
        assert(panel.y >= header.y + header.height);
        const details = await page.locator('#vehicle-details').boundingBox();
        assert(details.y + details.height <= panel.y + panel.height);
        await page.locator('#reset').click();
        if (screenshotDir) {
          await page.screenshot({path:path.join(screenshotDir,'S23-paysage.jpg'),type:'jpeg',quality:83});
        }
      }
      assert.deepEqual(errors, []);
      console.log(name,'OK',JSON.stringify({failed:failed.map(entry => entry[0])}));
      await page.close();
    }
    const page = await browser.newPage();
    await page.route('https://tiles.openfreemap.org/**', route => route.abort());
    await page.goto(base);
    await page.locator('#retry').waitFor({timeout:22000});
    assert(await page.locator('#explore').isDisabled());
    assert(await page.locator('#spirit').isEnabled());
    console.log('Coupure cartographique OK');
  } finally { await browser.close(); }
})().catch(e=>{console.error(e);process.exitCode=1}).finally(()=>server.close());
