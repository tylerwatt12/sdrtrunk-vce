'use strict';

const { test, expect } = require('@playwright/test');
const { installSiteStyleApplication, channelId } = require('./fixtures/site-style-app.cjs');
const { openAudioApp, liveCall } = require('./fixtures/audio-dock-app.cjs');
const { expectNoHorizontalOverflow } = require('./fixtures/metric-geometry.cjs');
const { expectContrast } = require('./fixtures/contrast-audit.cjs');

const reference = (alias_id, name, color) => ({ alias_id, alias_list_id: 10, name, color });
const red = -65536, blue = -16776961;

for (const theme of ['light', 'dark']) for (const width of [1280, 390]) {
  test(`DMR Live shows saved alias colors on both slots and channel kinds ${theme} ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    const base = { configuration_id: channelId, activation_order: 2, lcn: 12,
      frequency_hz: 451012500, protocol: 'DMR', decoder: 'DMR',
      status: 'CALL', tags: ['VOICE'], role: 'TRAFFIC', source_id: '9001', source_form: 'RADIO',
      target_id: '4400', target_form: 'TALKGROUP', source_alias: 'Unit 9001', target_alias: 'Dispatch',
      source_aliases: [reference(102, 'Unit 9001', red)], target_aliases: [reference(101, 'Dispatch', blue)] };
    const rows = [1, 2].map(timeslot => ({ ...base, key: `dmr-${timeslot}`, timeslot }));
    const table = { table_id: channelId, configuration_id: channelId,
      title: 'DMR repeater', channel_running: true, rows };
    const fixture = await installSiteStyleApplication(page, theme, { revision: 1, tables: [table] });
    await page.goto(`/app.html?view=live&channel=${channelId}`);
    const verify = async () => {
      for (const timeslot of [1, 2]) {
        const row = page.locator(`tr[data-id="dmr-${timeslot}"]`);
        await expect(row.locator('[data-column="target"] .ui-alias-color')).toHaveAttribute('data-alias-family', '8');
        await expect(row.locator('[data-column="target"]')).toContainText('Dispatch');
        await expect(row.locator('[data-column="source"] .ui-alias-color')).toHaveAttribute('data-alias-family', '0');
      }
    };
    await verify();
    await page.evaluate(table => window.fixtureSendLiveSnapshot({ revision: 2,
      tables: [{ ...table, rows: table.rows.map(row => ({ ...row, role: 'CONVENTIONAL', tags: ['CONVENTIONAL', 'VOICE'] })) }] }), table);
    await verify();
    await expectContrast(page, { reportName: `dmr-alias-live-${theme}-${width}` });
    await expectNoHorizontalOverflow(page);
    expect(fixture.pageErrors).toEqual([]);
    expect(fixture.unexpected).toEqual([]);
  });

  test(`DMR Scanner and player show saved talkgroup and radio colors ${theme} ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    await openAudioApp(page, { theme, view: 'scanner', liveCalls: [{ ...liveCall,
      protocol: 'DMR', decoder: 'DMR', radio_system_key: null,
      playback_target: { kind: 'talkgroup', key: `${channelId}:tg:4400`, label: 'Dispatch', configuration_id: channelId },
      target_alias: 'Dispatch', target_id: 4400, target_alias_color: blue,
      source_alias: 'Unit 9001', source_id: 9001, source_alias_color: red }] });
    await page.locator('#scanner-play').click();
    await expect(page.locator('.scanner-call-title .ui-alias-color')).toHaveAttribute('data-alias-family', '8');
    await expect(page.locator('.scanner-call-title')).toContainText('Dispatch');
    await expect(page.locator('.scanner-source-fields .ui-alias-color')).toHaveAttribute('data-alias-family', '0');
    await expectContrast(page, { reportName: `dmr-alias-scanner-${theme}-${width}` });
    await page.getByRole('link', { name: 'VCE home', exact: true }).click();
    const player = page.locator('#audio-dock');
    await expect(player.locator('.audio-dock-compact-copy > strong')).toHaveAttribute('data-alias-family', '8');
    await expect(player.locator('.audio-dock-compact-copy > span:not(.ui-audio-spectrum) .ui-alias-color'))
      .toHaveAttribute('data-alias-family', '0');
    await expectNoHorizontalOverflow(page);
  });
}
