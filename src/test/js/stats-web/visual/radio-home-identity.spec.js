'use strict';

const { test, expect } = require('@playwright/test');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const { installSiteStyleApplication, systemKey, groupKey, radioKey, systemName } =
  require('./fixtures/site-style-app.cjs');
const { presentations } = require('./fixtures/site-style-cases.cjs');
const { expectNoHorizontalOverflow } = require('./fixtures/metric-geometry.cjs');

const foreignKey = 'v1-r-00002-001-30914';
const scope = `radio_system_key=${encodeURIComponent(systemKey)}`;
const homeRadio = {
  protocol: 'P25', radio_system_key: systemKey, identity_key: radioKey, native_id: 30914,
  canonical_identity: { wacn: 1, system_id: 1, subscriber_id: 30914 }, observed_working_id: 30914,
  alias_name: 'Engine 4', last_talker_alias: 'ENG 4', home_system_name: systemName,
  system_name: systemName, logical_call_count: 7, groups: 1,
  entity_ref: { kind: 'radio', radio_system_key: systemKey, identity_key: radioKey },
  radio_system_entity_ref: { kind: 'radio_system', key: systemKey },
  capabilities: { talker_aliases: true, activity: true, group_identities: true, radios: true }
};
const foreignRadio = {
  ...homeRadio, identity_key: foreignKey, alias_name: '', last_talker_alias: '',
  canonical_identity: { wacn: 2, system_id: 1, subscriber_id: 30914 }, home_system_name: 'West County',
  entity_ref: { kind: 'radio', radio_system_key: systemKey, identity_key: foreignKey }
};

async function installIdentities(page, theme, { sourceMode = 'both', radios = [homeRadio, foreignRadio] } = {}) {
  const fixture = await installSiteStyleApplication(page, theme);
  const { defaults } = await import(pathToFileURL(path.resolve(__dirname,
    '../../../../../stats-web/assets/core/preference-schema.js')).href);
  const preferences = structuredClone(defaults);
  preferences.appearance.theme = theme;
  preferences.presentation.source_name_display = sourceMode;
  await page.route('**/api/v1/me/preferences', route =>
    route.fulfill({ json: { revision: 1, preferences } }));
  const paged = rows => ({ data: rows, meta: { limit: 25, offset: 0,
    has_more: false, total_count: rows.length } });
  await page.route('**/api/v1/**', async route => {
    const pathname = decodeURIComponent(new URL(route.request().url()).pathname);
    const base = `/api/v1/radio-systems/${systemKey}`;
    if (pathname === base) return route.fulfill({ json: { data: { ...homeRadio,
      wacn: 1, system_id: 1, radios: 2, talkgroups: 1 } } });
    if (pathname === `${base}/group-identities/${groupKey}`) return route.fulfill({ json: { data: {
      ...homeRadio, native_id: 1201, group_identity_kind: 'talkgroup', alias_name: 'Fire Dispatch'
    } } });
    if (pathname === `${base}/radios`) return route.fulfill({ json: paged(radios) });
    if (pathname === `${base}/talker-aliases`) return route.fulfill({ json: paged(radios) });
    if (pathname === `${base}/relationships`) return route.fulfill({ json: paged(radios.map(radio => ({
      protocol: 'P25', radio_system_key: systemKey, radio_native_id: radio.native_id,
      radio_canonical_identity: radio.canonical_identity,
      radio_observed_working_id: radio.observed_working_id,
      radio_alias_name: radio.alias_name, last_talker_alias: radio.last_talker_alias,
      radio_entity_ref: radio.entity_ref, logical_call_count: radio.logical_call_count
    }))) });
    if (pathname === `${base}/issi/current-assignments`) return route.fulfill({ json: { data: {
      rows: [{ ...foreignRadio, confirmed_at_ms: 1_790_856_000_000, evidence: 'registration' }],
      total_count: 1, limit: 20, offset: 0, has_more: false,
      current_state: { state: 'current', snapshot_at_ms: 1_790_856_000_000, snapshot_stale: false }
    } } });
    const radio = radios.find(item => pathname === `${base}/radios/${item.identity_key}`);
    if (radio) return route.fulfill({ json: { data: radio } });
    if (pathname === '/api/v1/activity') return route.fulfill({ json: { data: {
      rows: [{ id: 1, observed_at_ms: 1_790_856_000_000, action: 'REGISTER', protocol: 'P25',
        radio_system_key: systemKey, system_name: systemName, source_radio_id: 30914,
        source_native_id: 30914, source_identity_key: radioKey, source_alias_name: 'Engine 4',
        source_talker_alias: 'ENG 4', source_canonical_identity: homeRadio.canonical_identity,
        source_observed_working_id: 30914, source_entity_ref: homeRadio.entity_ref,
        target_id: 1201, target_native_id: 1201, target_kind: 'talkgroup',
        target_identity_key: groupKey, target_alias_name: 'Fire Dispatch' }],
      total_count: 1, limit: 100, offset: 0, has_more: false, watermark_id: 1, next_after_id: 1
    } } });
    return route.fallback();
  });
  return fixture;
}

test('Radio Info shows empty affiliations and preserves talkgroup links', async ({ page }, testInfo) => {
  let affiliation;
  const fixture = await installSiteStyleApplication(page, 'light', undefined, {
    decorateResponse: (data, pathname) => pathname ===
      `/api/v1/radio-systems/${systemKey}/radios/${radioKey}` ? { ...data, ...affiliation } : data
  });
  const section = page.locator('.ui-section').filter({
    has: page.locator('.ui-section-title:text-is("Current Affiliation")')
  });
  const talkgroupId = section.locator('.ui-fact').filter({ has: page.locator('dt:text-is("Talkgroup ID")') }).locator('dd');
  for (const id of [null, undefined]) {
    affiliation = { affiliated_talkgroup_id: id, affiliated_talkgroup_identity_key: null,
      affiliated_talkgroup_entity_ref: null, affiliated_talkgroup_alias_name: null,
      affiliation_confirmed_at_ms: null, currently_affiliated: false };
    await page.goto(`/app.html?view=radio&${scope}&identity_key=${radioKey}&tab=info`);
    await expect(talkgroupId).toHaveText('—');
    await expect(section.getByRole('link')).toHaveCount(0);
  }
  await page.screenshot({ path: testInfo.outputPath('no-affiliation.png'), fullPage: true });
  for (const alias of ['Fire Dispatch', null]) {
    affiliation = { affiliated_talkgroup_alias_name: alias };
    await page.goto(`/app.html?view=radio&${scope}&identity_key=${radioKey}&tab=info`);
    const link = talkgroupId.getByRole('link', { name: '1201', exact: true });
    const target = new URL(await link.getAttribute('href'), page.url());
    expect(target.searchParams.get('view')).toBe('group-identity');
    expect(target.searchParams.get('radio_system_key')).toBe(systemKey);
    expect(target.searchParams.get('identity_key')).toBe(groupKey);
    if (alias) {
      await expect(section.getByRole('link', { name: alias, exact: true }))
        .toHaveAttribute('href', await link.getAttribute('href'));
      await page.screenshot({ path: testInfo.outputPath('valid-affiliation.png'), fullPage: true });
    }
    await link.click();
    await expect(page).toHaveURL(target.href);
    await expect(page.locator('.ui-page-header')).toContainText('Fire Dispatch');
  }
  expect(fixture.pageErrors).toEqual([]);
  expect(fixture.unexpected).toEqual([]);
});

for (const presentation of [{"name":"light-desktop","theme":"light","viewport":{"width":1280,"height":900}}, {"name":"light-mobile","theme":"light","viewport":{"width":390,"height":844}}]) {
  test(`home radio labels and authoritative navigation ${presentation.name}`, async ({ page }) => {
    await page.setViewportSize(presentation.viewport);
    const fixture = await installIdentities(page, presentation.theme);
    const capture = async screen => {
      if (process.env.VCE_IDENTITY_REVIEW_DIR) await page.screenshot({
        path: path.join(process.env.VCE_IDENTITY_REVIEW_DIR, `${screen}-${presentation.name}.png`),
        fullPage: true
      });
    };
    await page.goto(`/app.html?view=radio-system&${scope}&tab=radios`);
    await expect(page.locator('#content')).toHaveAttribute('aria-busy', 'false');
    await expect(page.getByRole('link', { name: 'Engine 4 · ENG 4', exact: true })).toBeVisible();
    await expect(page.getByRole('link', { name: 'West County · 30914', exact: true })).toBeVisible();
    await expect(page.locator('#content')).toContainText('ENG 4');
    const localLink = page.getByRole('link', { name: 'Engine 4 · ENG 4', exact: true });
    expect(new URL(await localLink.getAttribute('href'), page.url()).searchParams.get('identity_key')).toBe(radioKey);
    const foreignLink = page.getByRole('link', { name: 'West County · 30914', exact: true });
    expect(new URL(await foreignLink.getAttribute('href'), page.url()).searchParams.get('identity_key')).toBe(foreignKey);
    await expectNoHorizontalOverflow(page, '#content');
    await capture('system-radios');

    await page.goto(`/app.html?view=group-identity&${scope}&identity_key=${groupKey}&tab=radios`);
    await expect(page.getByRole('link', { name: 'Engine 4 · ENG 4', exact: true })).toBeVisible();
    await page.getByRole('link', { name: 'Engine 4 · ENG 4', exact: true }).click();
    await expect(page.locator('.ui-page-header')).toContainText('Engine 4');
    await expect(page.locator('.entity-info-column')).toContainText('30914');
    await expect(page.locator('.entity-info-column')).not.toContainText('Last Observed Working ID');
    await expect(page.locator('.entity-info-column')).not.toContainText('00001.001.30914');
    await expectNoHorizontalOverflow(page, '#content');
    await capture('home-radio-info');

    await page.goto(`/app.html?view=radio&${scope}&identity_key=${radioKey}&tab=activity`);
    await expect(page.locator('#content')).toContainText('Engine 4');
    await expect(page.locator('#content')).not.toContainText('00001.001.30914');
    const sourceCell = page.locator('[data-column="source"]');
    await expect(sourceCell.locator('.identity-summary-context')).toHaveText('30914');
    const sourceLink = sourceCell.locator('.activity-cell-action-link');
    await expect(sourceLink).toBeVisible();
    expect(new URL(await sourceLink.getAttribute('href'), page.url()).searchParams.get('identity_key')).toBe(radioKey);
    await expectNoHorizontalOverflow(page, '#content');
    await capture('home-radio-activity');

    await page.goto(`/app.html?view=radio&${scope}&identity_key=${foreignKey}`);
    await expect(page.locator('.ui-page-header')).toContainText('West County · 30914');
    await expect(page.locator('.entity-info-column')).toContainText('Current Working ID');
    await expect(page.locator('.entity-info-column')).toContainText('West County');
    await expectNoHorizontalOverflow(page, '#content');
    await capture('foreign-radio-info');
    expect(fixture.pageErrors).toEqual([]);
    expect(fixture.unexpected).toEqual([]);
  });
}

for (const [sourceMode, fullName] of [['source_alias', 'Engine 4'],
  ['talker_alias', 'ENG 4'], ['both', 'Engine 4 · ENG 4']]) {
  test(`directory radio columns honor ${sourceMode}, fallbacks and typed links`, async ({ page }) => {
    const radio = (id, alias, ota) => ({ ...homeRadio, native_id: id, alias_name: alias,
      last_talker_alias: ota, identity_key: `v1-r-00001-001-${id}`,
      canonical_identity: { wacn: 1, system_id: 1, subscriber_id: id }, observed_working_id: id,
      entity_ref: { kind: 'radio', radio_system_key: systemKey, identity_key: `v1-r-00001-001-${id}` } });
    const radios = [homeRadio, radio(30915, 'Alias only', ''), radio(30916, '', 'OTA only'),
      radio(30917, 'Echo', 'Echo'), radio(30918, '', ''), radio(30919, 'Engine 4', 'ENG 4')];
    const fixture = await installIdentities(page, 'light', { sourceMode, radios });
    const expected = [fullName, 'Alias only', 'OTA only', 'Echo', '30918', fullName];
    for (const route of [
      `view=radio-system&${scope}&tab=radios`,
      `view=radio-system&${scope}&tab=talker-aliases`,
      `view=group-identity&${scope}&identity_key=${groupKey}&tab=radios`
    ]) {
      await page.goto(`/app.html?${route}`);
      const table = page.locator('#content table');
      await expect(table.locator('tbody tr')).toHaveCount(radios.length);
      await expect(table.locator('[data-column="alias"], [data-column="radio-alias"], [data-column="talker-alias"]'))
        .toHaveCount(0);
      for (const [index, item] of radios.entries()) {
        const cell = table.locator('tbody td[data-column="radio"]').filter({
          has: page.getByText(String(item.native_id), { exact: true })
        });
        await expect(cell).toHaveCount(1);
        await expect(cell.locator('.identity-summary-primary')).toHaveText(expected[index]);
        const context = cell.locator('.identity-summary-context');
        if (expected[index] === String(item.native_id)) await expect(context).toHaveCount(0);
        else await expect(context).toHaveText(String(item.native_id));
        const target = new URL(await cell.getByRole('link').getAttribute('href'), page.url());
        expect(target.searchParams.get('view')).toBe('radio');
        expect(target.searchParams.get('identity_key')).toBe(item.identity_key);
        expect(target.searchParams.get('radio_system_key')).toBe(systemKey);
      }
    }
    expect(fixture.pageErrors).toEqual([]);
    expect(fixture.unexpected).toEqual([]);
  });
}
