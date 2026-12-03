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
    const lookups = [];
    const routes = [];
    page.on('request', req => {
      const url = new URL(req.url());
      if (url.pathname.endsWith('/geocodage/search')) lookups.push(url.searchParams.get('q'));
      if (url.pathname.includes('/route/v1/driving/')) routes.push(url.pathname);
    });
    await page.goto(url);
    await page.locator('#plan-open').tap({timeout:65000});
    const fix = age => page.evaluate(age => window.spiritReceiveLive({
      latitude: 46.2044, longitude: 6.1432, accuracy: 8, positionAt: Date.now() - age
    }), age);
    await fix(60000);
    await page.locator('#plan-use-position').tap();
    assert.match(await page.locator('#plan-position-status').textContent(), /Recherche/);
    await fix(0);
    assert.equal(await page.locator('input[name="from"]').inputValue(), 'Ma position GPS');
    await page.locator('input[name="to"]').fill('Annecy');
    await page.locator('#plan-submit').tap();
    await page.locator('#plan-start-choice').waitFor();
    assert.match(await page.locator('#plan-start-choice').textContent(), /Ma position GPS/);
    await page.selectOption('#plan-end-choice', '0');
    await page.locator('#plan-submit').tap();
    await page.getByText(/Ma position GPS → Annecy/).waitFor({timeout:25000});
    assert.deepEqual(lookups, ['Annecy']);
    assert(routes.some(route => route.includes('6.1432,46.2044;')));
    await page.locator('#plan-open').tap();
    await page.locator('input[name="from"]').fill('Annemasse');
    assert(await page.locator('#plan-position-status').isHidden());
    await page.locator('#plan-submit').tap();
    await page.locator('#plan-start-choice').waitFor();
    assert(lookups.includes('Annemasse'));
    console.log('Départ GPS transfrontalier, attente de position fraîche et retour à la saisie manuelle vérifiés.');
  } finally { await browser.close(); }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
}).finally(() => server.close());
