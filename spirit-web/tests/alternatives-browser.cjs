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
    for (const [name, value] of Object.entries({from:'Annemasse', to:'Biarritz', battery:'38', reserve:'15'})) {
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
    const planned = await page.locator('#plan-stops li strong').first().textContent();
    await page.locator('#plan-alternatives').tap();
    const firstAlternative = page.locator('#plan-alt-list button').first();
    await firstAlternative.tap({timeout:30000});
    const name = (await firstAlternative.textContent()).split(' · ').slice(1).join(' · ');
    assert.notEqual(name, planned);
    assert.match(await page.locator('#plan-alt-info').textContent(), /CCS .*estimés à la borne/);
    await page.locator('#plan-alt-apply').tap();
    await page.waitForFunction(() => document.querySelector('#plan-status').textContent.startsWith('Premier arrêt choisi'), null, {timeout:75000});
    assert.equal(await page.locator('#plan-stops li strong').first().textContent(), name);
    assert(parseInt(await page.locator('#plan-charge span').textContent(), 10) >= 15);
    assert.deepEqual(errors, []);
    console.log('Annemasse → Biarritz : premier arrêt remplacé, réserve de 15 % maintenue.', {planned,name});
  } finally { await browser.close(); }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
}).finally(() => server.close());
