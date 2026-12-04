'use strict';
const { test, expect } = require('@playwright/test');
const { installSiteStyleApplication } = require('./fixtures/site-style-app.cjs');
const { expectNoHorizontalOverflow } = require('./fixtures/metric-geometry.cjs');
const { expectContrast } = require('./fixtures/contrast-audit.cjs');

async function installNotifications(page, theme = 'light') {
  await installSiteStyleApplication(page, theme);
  const state = { revision: 1, connectors_revision: 1,
    general: { enabled: true, sender_label: 'County receiver', site_url: 'https://vce.example.com' },
    smtp: { enabled: true, host: 'smtp.example.com', port: 587, security: 'starttls', username: 'dispatch',
      password_saved: true, from_address: 'receiver@example.com', from_name: 'County receiver' },
    pushover: { enabled: true, application_token_saved: true }, browser: { enabled: true },
    topics: [{ id: 'fire', name: 'Fire dispatch', enabled: true }, { id: 'administrator-alerts', name: 'Administrator alerts', enabled: true }],
    destinations: [{ id: 'email-team', name: 'Team email', connector: 'smtp', enabled: true,
      address: 'team@example.com', topic_ids: ['fire'], last_delivery: { state: 'push_accepted', updated_at_ms: 1790000000000 } }, { id: 'push-team', name: 'Team phones', connector: 'pushover', enabled: true,
      user_key_saved: true, topic_ids: ['fire'], last_delivery: { state: 'failed', error: 'Pushover rejected the credentials. Check the application token and recipient key.', updated_at_ms: 1790000000000 } }] };
  const writes = []; let rejectSave = false, rejectStatus = 503, holdTest = null;
  await page.route('**/api/v1/admin/alerts/**', async route => {
    const p = new URL(route.request().url()).pathname;
    const method = route.request().method();
    const data = value => route.fulfill({ json: { data: value } });
    if (method === 'GET' && p.endsWith('/notifications')) return data(state);
    const value = route.request().postDataJSON(); writes.push({ p, method, value });
    if (p.endsWith('/test')) {
      if (holdTest) await new Promise(resolve => { holdTest.release = resolve; });
      return data({ status: 'accepted', message: 'The provider accepted the test notification.' });
    }
    if (rejectSave) return route.fulfill({ status: rejectStatus, json: { error: { message: typeof rejectSave === 'string' ? rejectSave : 'Settings could not be saved. Try again.' } } });
    if (p.endsWith('/config')) { Object.assign(state.general, value); delete state.general.revision; state.revision++; }
    else if (p.endsWith('/notifications')) {
      for (const connector of ['smtp', 'pushover', 'browser']) if (value[connector]) Object.assign(state[connector], value[connector]);
      state.connectors_revision++;
    } else if (p.endsWith('/destinations')) {
      state.destinations = [...state.destinations.filter(d => d.id !== value.destination.id), value.destination]; state.revision++;
    } else if (method === 'DELETE') state.destinations = state.destinations.filter(d => !p.endsWith('/' + d.id));
    return data(state);
  });
  return { state, writes, failSave: (value, status = 503) => { rejectSave = value; rejectStatus = status; }, holdTest: () => { holdTest = {}; return holdTest; } };
}
const panel = (page, name) => page.locator('.ui-settings-panel').filter({ has: page.getByRole('heading', { name, exact: true }) });

for (const [theme, width] of [['light', 1280], ['dark', 1280], ['light', 390], ['dark', 320]]) {
  test(`notification sections and destination editor fit ${theme} ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 }); await installNotifications(page, theme);
    await page.goto('/app.html?view=admin&tab=notifications');
    await expect(page.getByRole('heading', { name: 'Notifications', exact: true })).toBeVisible();
    for (const name of ['General', 'Email (SMTP)', 'Pushover', 'Browser push']) await expect(panel(page, name)).toBeVisible();
    await expect(page.getByRole('button', { name: 'Save general settings' })).toBeHidden();
    await expect(page.getByRole('textbox', { name: 'Password', exact: true })).toHaveValue('');
    await expectNoHorizontalOverflow(page);
    await expectContrast(page, { rootSelector: '#content', reportName: `notifications-${theme}-${width}` });
    for (const hue of [0, 120, 240]) {
      await page.evaluate(async hue => { const { applyThemeHue } = await import('/assets/core/theme.js?v=2'); applyThemeHue(hue); }, hue);
      await expectContrast(page, { rootSelector: '#content', reportName: `notifications-${theme}-${width}-hue-${hue}` });
    }
    await page.evaluate(async () => { const { applyThemeHue } = await import('/assets/core/theme.js?v=2'); applyThemeHue(null); });
    await expect(page).toHaveScreenshot(`notifications-${theme}-${width}.png`, { fullPage: true });
    await panel(page, 'Pushover').getByRole('button', { name: 'Add destination', exact: true }).click();
    const modal = page.getByRole('dialog', { name: 'Add Pushover destination' });
    await expect(modal).toBeVisible();
    await modal.getByRole('textbox', { name: 'Destination name', exact: true }).fill('Emergency team');
    await expect(modal.getByRole('checkbox', { name: 'Administrator alerts', exact: true })).toBeEnabled();
    await expectNoHorizontalOverflow(page);
  });
}

test('independent connector saves preserve other drafts and omit retained secrets', async ({ page }) => {
  const fixture = await installNotifications(page); await page.goto('/app.html?view=admin&tab=notifications');
  await page.getByRole('textbox', { name: 'SMTP server', exact: true }).fill('edited.example.com');
  await page.getByRole('textbox', { name: 'VCE name', exact: true }).fill('New receiver name');
  await page.getByRole('button', { name: 'Save general settings', exact: true }).click();
  await expect(page.getByRole('textbox', { name: 'SMTP server', exact: true })).toHaveValue('edited.example.com');
  await page.getByRole('button', { name: 'Save email settings', exact: true }).click();
  await expect.poll(() => fixture.writes.length).toBe(2);
  expect(fixture.writes[1].value.smtp).not.toHaveProperty('password');
  expect(fixture.writes[1].value.connectors_revision).toBe(1);
});

test('failed save retains the draft and destination editing preserves a saved Pushover key', async ({ page }) => {
  const fixture = await installNotifications(page); await page.goto('/app.html?view=admin&tab=notifications');
  fixture.failSave(true);
  await page.getByRole('textbox', { name: 'VCE name', exact: true }).fill('Draft receiver');
  await page.getByRole('button', { name: 'Save general settings', exact: true }).click();
  await expect(page.getByRole('alert')).toContainText('Settings could not be saved');
  await expect(page.getByRole('textbox', { name: 'VCE name', exact: true })).toHaveValue('Draft receiver');
  fixture.failSave(false);
  await page.getByRole('button', { name: 'Edit destination: Team phones', exact: true }).click();
  const modal = page.getByRole('dialog', { name: 'Edit Pushover destination' });
  await modal.getByRole('checkbox', { name: 'Administrator alerts', exact: true }).check();
  await modal.getByRole('button', { name: 'Save destination', exact: true }).click();
  await expect(modal).not.toBeVisible();
  expect(fixture.writes.at(-1).value.destination).not.toHaveProperty('user_key');
  expect(fixture.writes.at(-1).value.destination.topic_ids).toEqual(['fire', 'administrator-alerts']);
});

test('test sending requires confirmation and blocks duplicate actions without replacing settings', async ({ page }) => {
  const fixture = await installNotifications(page); const held = fixture.holdTest();
  await page.goto('/app.html?view=admin&tab=notifications');
  await panel(page, 'Email (SMTP)').getByRole('button', { name: 'Send test', exact: true }).click();
  expect(fixture.writes.length).toBe(0);
  await page.getByRole('alertdialog').getByRole('button', { name: 'Send test notification', exact: true }).click();
  await expect.poll(() => Boolean(held.release)).toBe(true);
  await expect(panel(page, 'Pushover').getByRole('button', { name: 'Send test', exact: true })).toBeDisabled();
  held.release();
  await expect(page.getByText('The provider accepted the test notification.', { exact: true })).toBeVisible();
  await expect(page.getByRole('textbox', { name: 'SMTP server', exact: true })).toHaveValue('smtp.example.com');
  expect(fixture.writes.length).toBe(1);
});


test('delivery status refresh shows recipient failures and retains drafts and revision checks', async ({ page }) => {
  const fixture = await installNotifications(page);
  await page.goto('/app.html?view=admin&tab=notifications');
  await page.getByRole('textbox', { name: 'SMTP server', exact: true }).fill('draft.example.com');
  fixture.state.connectors_revision = 2;
  fixture.state.destinations[0].last_delivery = { state: 'retry', error: 'The mail server is temporarily unavailable.',
    updated_at_ms: 1790000000000, next_at_ms: 1790000005000 };
  await panel(page, 'Email (SMTP)').getByRole('button', { name: 'Refresh delivery status', exact: true }).click();
  await expect(page.getByText('Retry scheduled', { exact: true })).toBeVisible();
  await expect(page.getByText('The mail server is temporarily unavailable.', { exact: true })).toBeVisible();
  await expect(page.getByRole('textbox', { name: 'SMTP server', exact: true })).toHaveValue('draft.example.com');
  await page.getByRole('button', { name: 'Save email settings', exact: true }).click();
  await expect.poll(() => fixture.writes.length).toBe(1);
  expect(fixture.writes[0].value.connectors_revision).toBe(1);
});


test('phone recipient error keeps the long draft and stale edits require a fresh review', async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 844 });
  const fixture = await installNotifications(page, 'dark'); await page.goto('/app.html?view=admin&tab=notifications');
  await page.getByRole('button', { name: 'Edit destination: Team email', exact: true }).click();
  const modal = page.getByRole('dialog', { name: 'Edit Email destination' });
  const name = modal.getByRole('textbox', { name: 'Destination name', exact: true }); await expect(name).toBeFocused();
  await name.fill('Regional emergency response dispatch and mutual aid coordination team');
  fixture.failSave('This destination changed elsewhere. Reload before saving.', 409);
  await modal.getByRole('button', { name: 'Save destination', exact: true }).click();
  await expect(modal.getByText('This destination changed elsewhere. Your draft was kept. Reload current values before saving again.', { exact: true })).toBeVisible();
  await expect(name).toHaveValue('Regional emergency response dispatch and mutual aid coordination team');
  await expect(modal.getByRole('button', { name: 'Reload current values', exact: true })).toBeInViewport();
  await expect(modal.getByRole('button', { name: 'Save destination', exact: true })).toBeDisabled();
  await expectNoHorizontalOverflow(page);
  expect(fixture.writes[0].value.revision).toBe(1);
  await expect(modal).toHaveScreenshot('notification-destination-conflict-dark-320.png');
});
