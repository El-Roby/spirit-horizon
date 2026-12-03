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
    const exceptions = [];
    page.on('pageerror', error => exceptions.push(error.message));
    await page.goto(origin);
    async function plan(from, battery) {
      await page.locator('#plan-open').tap({timeout:65000});
      await page.selectOption('select[name="toCountry"]', 'ES');
      for (const [name,value] of Object.entries({from,to:'Oleiros A Coruña',battery,reserve:'30'})) {
        await page.locator('input[name="' + name + '"]').fill(value);
      }
      await page.locator('#plan-submit').tap();
      for (const selector of ['#plan-start-choice','#plan-end-choice']) {
        const input = page.locator(selector);
        await input.waitFor();
        await input.selectOption('0');
      }
      await page.locator('#plan-submit').tap();
      const change = page.locator('#plan-charge');
      await change.tap({timeout:165000}).catch(async error => {
        throw new Error(await page.locator('#plan-status').textContent(), {cause:error});
      });
      assert(parseInt(await page.locator('#plan-charge span').textContent(), 10) >= 30);
      return page.locator('#plan-stops li strong').allTextContents();
    }
    const long = await plan('Annemasse', '38');
    console.log('Annemasse–Oleiros', long);
    assert(long.length >= 3);
    assert(await page.locator('#plan-stops li[data-country="FR"]').count() > 0);
    assert(await page.locator('#plan-stops li[data-country="ES"]').count() > 0);
    assert(await page.getByText(/DGT \/ MITERD/).first().isVisible());
    await page.locator('#plan-exit').tap();
    const continuation = await plan('Hendaye 64700','35');
    console.log('Hendaye–Oleiros', continuation);
    await page.locator('#plan-alternatives').tap();
    const first = page.locator('#plan-alt-list button[data-country="ES"]').first();
    await first.tap({timeout:40000});
    const alternative = (await first.textContent()).split(' · ').slice(1).join(' · ');
    assert.notEqual(alternative, continuation[0]);
    await page.locator('#plan-alt-apply').tap();
    await page.waitForFunction(() => document.querySelector('#plan-status').textContent.startsWith('Premier arrêt choisi'),
      null, {timeout:150000});
    assert.equal(await page.locator('#plan-stops li strong').first().textContent(), alternative);
    assert(parseInt(await page.locator('#plan-charge span').textContent(), 10) >= 30);
    assert.deepEqual(exceptions, []);
    console.log('Alternative espagnole et réserve maintenue', alternative);
  } finally { await browser.close(); }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
}).finally(() => server.close());
