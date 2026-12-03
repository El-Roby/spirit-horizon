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
  const screenshots = process.env.HORIZON_SCREENSHOTS;
  if (screenshots) await fs.mkdir(screenshots, {recursive:true});
  try {
    for (const [name, options] of [
      ['Mac', {viewport:{width:1440,height:900}}],
      ['S23', {...devices['Galaxy S9+'], viewport:{width:412,height:846},deviceScaleFactor:3.5}]
    ]) {
      const page = await browser.newPage(options);
      const exceptions = [];
      page.on('pageerror', error => exceptions.push(error.message));
      let routes = 0;
      page.on('request', request => {
        if (request.url().includes('/navigation/itineraire')) routes += 1;
      });
      await page.goto(origin);
      await page.waitForFunction(() => !document.querySelector('#plan-open').disabled, null, {timeout:65000});
      const press = selector => name === 'S23' ? page.locator(selector).tap() : page.locator(selector).click();
      const confirm = async () => {
        await page.locator('#plan-confirm').waitFor({timeout:20000});
        for (const selector of ['#plan-start-choice', '#plan-end-choice']) {
          const choice = page.locator(selector);
          await choice.scrollIntoViewIfNeeded();
          assert(await choice.evaluate(element => {
            const rect = element.getBoundingClientRect();
            return document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2) === element;
          }));
          if (!await choice.inputValue()) await choice.selectOption('0');
        }
        await press('#plan-submit');
      };
      await press('#plan-open');
      assert(await page.locator('#plan-dialog').isVisible());
      await page.locator('input[name="battery"]').fill('12');
      await page.locator('input[name="reserve"]').fill('10');
      await press('#plan-submit');
      await page.locator('#plan-confirm').waitFor({timeout:20000});
      assert.equal(routes, 0);
      await confirm();
      await page.locator('#plan-result').waitFor({timeout:30000});
      const direct = await page.locator('#plan-direct span').textContent();
      assert(parseInt(direct, 10) < 10);
      assert.match(await page.locator('#plan-selected').textContent(), /Sous la réserve/);
      await page.locator('#plan-charge').waitFor({timeout:45000});
      await press('#plan-charge');
      assert(await page.locator('#plan-time-total').isVisible());
      assert(await page.locator('#plan-timing').isVisible());
      const charged = await page.locator('#plan-charge span').textContent();
      assert(parseInt(charged, 10) >= 10);
      assert.match(await page.locator('#plan-stops').textContent(), /kWh/);
      assert.match(await page.locator('#plan-detour').textContent(), /Écart .* km \/ .* min/);
      assert.equal(await page.locator('#plan-charge').getAttribute('aria-pressed'), 'true');
      if (screenshots) {
        await page.waitForTimeout(1250);
        await page.screenshot({path:path.join(screenshots,name+'-plan.jpg'),type:'jpeg',quality:84});
      }
      await press('#plan-direct');
      assert(await page.locator('#plan-stops').isHidden());
      assert(await page.locator('#plan-timing').isHidden());
      await press('#plan-exit');
      assert(await page.locator('#plan-result').isHidden());
      assert(await page.locator('#trip').isVisible());
      await press('#plan-open');
      await page.locator('input[name="battery"]').fill('87');
      await press('#plan-submit');
      await page.locator('#plan-result').waitFor({timeout:30000});
      assert(parseInt(await page.locator('#plan-direct span').textContent(),10) > 10);
      assert(await page.locator('#plan-charge').isHidden());
      await press('#plan-open');
      await page.locator('input[name="to"]').fill(await page.locator('input[name="from"]').inputValue());
      await press('#plan-submit');
      await confirm();
      await page.getByText('Choisis deux lieux différents.').waitFor({timeout:18000});
      await press('#plan-cancel');
      assert(await page.locator('#plan-result').isVisible());
      if (name === 'S23') {
        await press('#plan-open');
        await page.locator('input[name="from"]').fill('Annemasse');
        await page.locator('input[name="to"]').fill('Mont Blanc');
        const previousRoutes = routes;
        await press('#plan-submit');
        await page.locator('#plan-confirm').waitFor({timeout:20000});
        assert.equal(routes, previousRoutes);
        assert(await page.locator('#plan-end-choice option').count() > 2);
        assert.equal(await page.locator('#plan-end-choice').inputValue(), '');
        await page.locator('input[name="to"]').fill('Chamonix-Mont-Blanc 74400');
        assert(await page.locator('#plan-confirm').isHidden());
        await press('#plan-submit');
        await page.locator('#plan-end-choice').waitFor({timeout:20000});
        assert.match(await page.locator('#plan-end-choice').textContent(), /Chamonix-Mont-Blanc/);
        await press('#plan-cancel');
      }
      assert.deepEqual(exceptions, []);
      console.log(name, direct, charged, 'comparaison, retour et validation des lieux OK');
      await page.close();
    }
  } finally { await browser.close(); }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
}).finally(() => server.close());
