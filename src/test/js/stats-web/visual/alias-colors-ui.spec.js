'use strict';

const { test, expect } = require('@playwright/test');
const path = require('node:path');
const { readFileSync } = require('node:fs');
const { installSiteStyleApplication, systemKey, channelId, groupKey, radioKey } = require('./fixtures/site-style-app.cjs');
const { openAudioApp, recording } = require('./fixtures/audio-dock-app.cjs');
const { expectContrast } = require('./fixtures/contrast-audit.cjs');
const { expectNoHorizontalOverflow } = require('./fixtures/metric-geometry.cjs');
const red = -65536, blue = -16776961;
const color = name => /Fire|Engine/.test(name || '') ? red : /Police|Patrol/.test(name || '') ? blue : null;
const capture = async (page, name) => {
  if (process.env.WEB_REVIEW_DIR) await page.screenshot({ path: path.join(process.env.WEB_REVIEW_DIR, `${name}.png`), fullPage: true });
};
function colors(data) {
  if (Array.isArray(data)) return data.map(colors);
  if (!data || typeof data !== 'object') return data;
  const row = Object.fromEntries(Object.entries(data).map(([key, value]) => [key, colors(value)]));
  for (const key of Object.keys(row)) {
    if (key.endsWith('alias_name') && color(row[key]) !== null) row[key.slice(0, -4) + 'color'] = color(row[key]);
  }
  if (color(row.name) !== null && row.alias_id) row.color = color(row.name);
  return row;
}
const identity = { protocol: 'P25', radio_system_key: systemKey, system_name: 'County Public Safety',
  first_seen_ms: Date.parse('2026-10-01T08:00:00Z'), last_seen_ms: Date.parse('2026-10-01T12:00:00Z') };
const group = (id, name) => ({ ...identity, native_id: id, group_identity_kind: 'talkgroup',
  alias_name: name, alias_color: color(name), logical_call_count: id === 1201 ? 128 : 43,
  last_source_radio_id: 30914, last_source_alias_name: 'Patrol 12', last_source_alias_color: blue,
  last_source_entity_ref: { kind: 'radio', radio_system_key: systemKey, identity_key: radioKey },
  entity_ref: { kind: 'talkgroup', radio_system_key: systemKey, identity_key: `v1-g-00001-001-${id}` } });
const rows = [group(1201, 'Fire Dispatch'), group(1202, 'Police Dispatch'), group(1301, '')];

for (const theme of ['light', 'dark']) for (const width of [1280, 390]) {
  test(`Saved colors follow names across rankings, directories, Activity and aliases ${theme} ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    const fixture = await installSiteStyleApplication(page, theme, undefined, {
      configurePreferences(p) { p.presentation.source_name_display = 'source_alias'; },
      decorateResponse(data, pathname) {
        if (pathname === '/api/v1/dashboard') return colors({ ...data, top_destinations: rows.slice(0, 2) });
        return colors(data);
      }
    });
    await page.route('**/api/v1/radio-systems/**/group-identities?*', route =>
      route.fulfill({ json: { data: rows, meta: { total_count: rows.length, offset: 0, limit: 25, has_more: false } } }));
    await page.route('**/api/v1/activity?*', async route => {
      const after = Number(new URL(route.request().url()).searchParams.get('after_id') || 0);
      await route.fulfill({ json: { data: after >= 2 ? [] : rows.slice(0, 2).map((target, index) => ({
        ...identity, id: index + 1, observed_at_ms: Date.now() - index * 2000,
        action: 'CALL', channel_kind: 'TRUNKED_SITE', configuration_id: channelId,
        source_radio_id: 30914, source_native_id: 30914, source_identity_key: radioKey,
        source_alias_name: 'Patrol 12', source_alias_color: blue,
        target_kind: 'talkgroup', target_id: target.native_id, target_native_id: target.native_id,
        target_identity_key: target.entity_ref.identity_key, target_alias_name: target.alias_name,
        target_alias_color: target.alias_color
      })), meta: { watermark_id: 2, next_after_id: 2, has_more: false, reset_required: false } } });
    });
    for (const [name, route, selector] of [
      ['dashboard', 'view=dashboard&tab=calls', '#content'],
      ['groups', `view=radio-system&radio_system_key=${systemKey}&tab=groups`, '#content'],
      ['activity', `view=radio-system&radio_system_key=${systemKey}&tab=activity`, '#content'],
      ['aliases', 'view=aliases&list=1&aliasTab=configure', '.alias-editor-table-section'],
      ['inventory', 'view=dashboard&tab=inventory&alias_list_id=1', '.alias-coverage-table-section']
    ]) {
      await page.goto(`/app.html?${route}`);
      const scope = page.locator(selector);
      await expect(scope.locator('.ui-alias-color').first()).toContainText(/Fire|Engine|Police|Patrol/);
      await expectContrast(page, { reportName: `alias-ui-${name}-${theme}-${width}` });
      await expectNoHorizontalOverflow(page);
      await capture(page, `alias-ui-${name}-${theme}-${width}`);
      if (name === 'groups') {
        await expect(scope.locator('[data-alias-family="0"]').first()).toContainText('Fire Dispatch');
        await expect(scope.locator('[data-alias-family="8"]').first()).toContainText(/Patrol|Police/);
        await expect(scope.locator('.ui-alias-color').filter({ hasText: '1301' })).toHaveCount(0);
      }
    }
    expect(fixture.pageErrors).toEqual([]);
    expect(fixture.unexpected).toEqual([]);
  });

  test(`Recording rows and details retain alias backgrounds ${theme} ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    await openAudioApp(page, { theme, feedCallsEnabled: false, calls: [
      { ...recording, group_alias_color: red, source_alias: 'Patrol 12', source_ota_alias: '', source_alias_color: blue },
      { ...recording, id: 72, talkgroup_id: 1202, talkgroup_alias: 'Police Dispatch', group_alias_color: blue,
        target_entity_ref: { kind: 'talkgroup', radio_system_key: systemKey, identity_key: 'v1-g-00001-001-1202' },
        source_id: 30915, source_home_id: 30915,
        source_entity_ref: { kind: 'radio', radio_system_key: systemKey, identity_key: 'v1-r-00001-001-30915' },
        source_alias: 'Patrol 21', source_ota_alias: '', source_alias_color: blue }
    ] });
    await expect(page.locator('.recordings-call-title [data-alias-family="0"]')).toContainText('Fire Dispatch');
    await expect(page.locator('.recordings-call-source [data-alias-family="8"]').first()).toHaveText('Patrol 12');
    await expectContrast(page, { reportName: `alias-ui-recordings-${theme}-${width}` });
    await capture(page, `alias-ui-recordings-${theme}-${width}`);
    await page.locator('.recordings-call-info').first().click();
    const dialog = page.getByRole('dialog', { name: 'Call actions', exact: true });
    await expect(dialog.locator('[data-alias-family="0"]').first()).toContainText('Fire Dispatch');
    await expect(dialog.locator('[data-alias-family="8"]').first()).toContainText('Patrol 12');
    await expectContrast(page, { reportName: `alias-ui-recording-details-${theme}-${width}` });
    await capture(page, `alias-ui-recording-details-${theme}-${width}`);
    await expectNoHorizontalOverflow(page);
  });
}

for (const theme of ['light', 'dark']) for (const width of [1280, 390]) {
  test(`Map and network labels use alias backgrounds with existing status cues ${theme} ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    const live = { revision: 1, tables: [{ table_id: channelId, configuration_id: channelId,
      channel_running: true, rows: [{ protocol: 'P25', serving_system_key: systemKey,
        status: 'CALL', activation_order: 2, source_id: 30914, target_id: 1201,
        source_alias: 'Engine 4', target_alias: 'Fire Dispatch',
        source_entity_ref: { kind: 'radio', radio_system_key: systemKey, identity_key: radioKey },
        target_entity_ref: { kind: 'talkgroup', radio_system_key: systemKey, identity_key: groupKey },
        source_aliases: [{ alias_id: 102, alias_list_id: 1, name: 'Engine 4', color: red }],
        target_aliases: [{ alias_id: 101, alias_list_id: 1, name: 'Fire Dispatch', color: red }] }] }] };
    const fixture = await installSiteStyleApplication(page, theme, live, {
      decorateResponse(data, pathname) {
        if (pathname === '/api/v1/listen/map') return { ...data,
          entities: data.entities.map(entity => ({ ...entity, color: '#ff0000' })) };
        return colors(data);
      }
    });
    await page.goto('/app.html?view=map');
    await expect(page.locator('.listen-map-list-item [data-alias-family="0"]')).toHaveText('Engine 4');
    await expect(page.locator('.listen-map-details h3 [data-alias-family="0"]')).toHaveText('Engine 4');
    await expectContrast(page, { reportName: `alias-ui-map-${theme}-${width}` });
    await capture(page, `alias-ui-map-${theme}-${width}`);
    await expectNoHorizontalOverflow(page);
    await page.route('**/api/v1/activity?*', route => route.fulfill({ json: { data: [],
      meta: { watermark_id: 1, next_after_id: 1, has_more: false, reset_required: false } } }));
    await page.clock.install({ time: new Date('2026-10-01T12:00:00Z') });
    await page.clock.pauseAt(new Date('2026-10-01T12:00:01Z'));
    const renderer = path.resolve(__dirname, '../../../../../stats-web/assets/features/network-visualizer/renderer.js');
    const source = readFileSync(renderer, 'utf8').replace("\n  host.dataset.rendererState = 'ready';", `
  window.aliasScenePainted = () => {
    let objects = 0;
    graph.scene().traverse(object => { if (object.userData?.p25Node) objects += 1; });
    return objects >= 3 && graph.renderer().info.render.calls > 0;
  };
  host.dataset.rendererState = 'ready';`);
    await page.route('**/assets/features/network-visualizer/renderer.js?**', route =>
      route.fulfill({ contentType: 'text/javascript', body: source }));
    await page.goto('/app.html?view=network-visualizer');
    await expect(page.locator('.network-visualizer-canvas')).toHaveAttribute('data-renderer-state', 'ready');
    await expect(page.locator('.network-visualizer-canvas canvas')).toBeVisible();
    await expect.poll(async () => {
      await page.clock.runFor(100);
      return page.evaluate(() => window.aliasScenePainted?.());
    }).toBe(true);
    const label = page.locator('.network-visualizer-label [data-alias-family="0"]').filter({ hasText: 'Fire Dispatch' });
    await expect(label).toBeVisible();
    // Read the actual vendor scene and draw counter; HTML labels alone do not establish painted shapes.
    await expect.poll(() => page.locator('.network-visualizer-label').count()).toBeGreaterThan(1);
    await page.getByRole('button', { name: 'Manual', exact: true }).click();
    const bounds = await label.boundingBox();
    await page.mouse.move(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
    await expect(label).toHaveCSS('background-color', theme === 'light' ? 'rgb(247, 217, 217)' : 'rgb(84, 38, 38)');
    await expectContrast(page, { reportName: `alias-ui-network-${theme}-${width}` });
    await capture(page, `alias-ui-network-${theme}-${width}`);
    await expectNoHorizontalOverflow(page);
    expect(fixture.pageErrors).toEqual([]);
  });
}
