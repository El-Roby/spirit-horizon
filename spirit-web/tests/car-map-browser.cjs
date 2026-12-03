const { chromium } = require(process.env.HORIZON_PLAYWRIGHT || 'playwright');
const assert = require('node:assert/strict');
const { pathToFileURL } = require('node:url');
const path = require('node:path');

(async () => {
  const browser = await chromium.launch({channel: 'chrome',
    args: ['--enable-webgl', '--enable-unsafe-swiftshader']});
  try {
    const page = await browser.newPage({ viewport: { width: 640, height: 900 } });
    await page.goto(pathToFileURL(path.join(__dirname, '../public/car-map.html')).href);
    await page.locator('#state').waitFor({state: 'hidden', timeout: 60000});
    const result = await page.evaluate(async () => {
      window.spiritMapArea(0, 50, 640, 700);
      window.spiritMapPlan({name: "IONITY Bonneville", km: 27, arrival: 35, direct: false, power: 350, latitude: 45.9237, longitude: 6.8694,
        route: [[6.827, 45.890], [6.846, 45.903], [6.8694, 45.9237]]}, true, 68);
      await new Promise(resolve => map.once('idle', resolve));
      const route = map.queryRenderedFeatures({layers: ['spirit-route']}).length;
      const station = map.queryRenderedFeatures({layers: ['spirit-station']}).length;
      const power = map.queryRenderedFeatures({layers: ['spirit-charge-power']}).map(feature => feature.properties.powerLabel);
      const originalZoom = map.getZoom();
      const before = map.getCenter();
      window.spiritPan(35, 0);
      const after = map.getCenter();
      const zoomFinished = new Promise(resolve => map.once('moveend', resolve));
      window.spiritZoom(1.25);
      await zoomFinished;
      return { route, station, power, terrain: map.getTerrain().source,
        zoom: map.getZoom() > originalZoom, moved: before.lng !== after.lng };
    });
    assert.equal(await page.locator('#station-name').textContent(), 'IONITY Bonneville');
    assert.equal(await page.locator('#st-km').textContent(), '27');
    assert.equal(await page.locator('#st-soc').textContent(), '35 %');
    assert.equal(await page.locator('#battery-value').textContent(), '68 %');
    assert(result.route > 0);
    assert(result.station > 0);
    assert(result.power.includes("350 kW"));
    assert.equal(result.terrain, 'spirit-terrain');
    assert(result.moved && result.zoom);
    await page.locator('#range-pony').waitFor({state: 'visible'});
    if (process.env.SPIRIT_CAR_MAP_PREVIEW) {
      await page.screenshot({path: process.env.SPIRIT_CAR_MAP_PREVIEW});
    }
    await page.setViewportSize({width: 420, height: 500});
    await page.reload();
    await page.locator('#state').waitFor({state: 'hidden', timeout: 60000});
    await page.locator('body.compact #vehicle-photo').waitFor({state: 'visible'});
    await page.locator('body.compact #range-pony').waitFor({state: 'visible'});
    if (process.env.SPIRIT_CAR_MAP_COMPACT_PREVIEW) {
      await page.screenshot({path: process.env.SPIRIT_CAR_MAP_COMPACT_PREVIEW});
    }
    await page.evaluate(() => window.spiritMapPlan(null, false, null));
    assert(await page.locator('#station').isHidden());
    assert.equal(await page.locator('#battery-value').textContent(), '— %');
    await page.evaluate(() => {
      manualPanUntil = 0;
      window.spiritPosition([6.85, 45.90], 42);
    });
    await page.waitForFunction(() => map.hasImage('spirit-mache') &&
      Math.abs(map.getCenter().lng - 6.85) < 0.0001 && Math.abs(map.getBearing() - 42) < 0.1);
    await page.evaluate(() => window.spiritPosition([6.86, 45.91], 45));
    await page.waitForFunction(() => Math.abs(map.getCenter().lng - 6.86) < 0.0001 &&
      Math.abs(map.getBearing() - 45) < 0.1);
    await page.evaluate(() => window.spiritPosition([6.86010, 45.91]));
    await page.waitForFunction(() => Math.abs(map.getCenter().lng - 6.86010) < 0.00001);
    assert(Math.abs(await page.evaluate(() => map.getBearing()) - 45) < 0.1,
      'Une dérive de 8 m sans cap GPS conserve le cap précédent');
    await page.evaluate(() => window.spiritPosition([6.86040, 45.91]));
    await page.waitForFunction(() => Math.abs(map.getBearing() - 90) < 0.1);
    console.log('Suivi du cap, dérive à l’arrêt et icône Mach-E vérifiés.');
    console.log('Carte portrait, terrain, tracé, borne, déplacement et zoom vérifiés.');
  } finally {
    await browser.close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
