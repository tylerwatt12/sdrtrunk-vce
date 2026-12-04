import { createFormWorkflow } from '../core/form-workflows.js?v=6';
import { createActionWorkflow } from '../core/action-workflows.js?v=1';

const ROOT = '/api/v1/admin/alerts';
const connectorName = connector => connector === 'smtp' ? 'Email' : 'Pushover';

// Settings use the Administration shell and shared form/action/modal workflows.
// Connector-specific fields stay explicit; destinations own their topic selections.
export function createNotificationSettings({ node, section, formField, uiSelectFrame, uiToggleField, uiStatus,
  iconButton, openReadOnlyModal, modalFooter, confirmAction, requestJson, href, createId, signal,
  guideMode = false }) {
  const element = node('div', 'ui-settings-page');
  const feedback = node('div'); element.append(feedback);
  let snapshot = null, disposed = false, activeModal = null;
  const destinationLists = new Map();
  const read = () => requestJson(ROOT + '/notifications', { csrf: false, signal });
  const write = async (path, method, body, update = true) => {
    if (guideMode) throw new Error('This example cannot change notification settings.');
    const value = await requestJson(ROOT + path, { method, body, page: false, signal, timeoutMs: 30000 });
    if (!disposed && update) {
      if (path === '/config') snapshot = { ...snapshot, revision: value.revision, general: value.general };
      else if (path === '/notifications') snapshot = { ...snapshot, connectors_revision: value.connectors_revision,
        smtp: value.smtp, pushover: value.pushover, browser: value.browser };
      else snapshot = { ...snapshot, revision: value.revision, destinations: value.destinations, topics: value.topics };
      renderDestinations();
    }
    return value;
  };
  function button(label, action, primary = false) {
    const control = node('button', `ui-button ui-button-${primary ? 'primary' : 'secondary'}`, label); control.type = 'button';
    if (action) control.addEventListener('click', action); return control;
  }
  function input(value = '', type = 'text', required = false) {
    const control = node('input', 'ui-input'); control.type = type; control.value = value; control.required = required;
    return control;
  }
  function toggle(label, value) { const element = uiToggleField(label, value, label); return { element, control: element.querySelector('input') }; }
  function choice(label, entries, value) {
    const control = node('select', 'ui-select');
    entries.forEach(([value, label]) => { const option = node('option', '', label); option.value = value; control.append(option); });
    control.value = value; control.setAttribute('aria-label', label); return { element: formField(label, uiSelectFrame(control)), control };
  }
  function secret(label, saved, maximum) {
    const control = input('', 'password'); control.autocomplete = 'new-password'; control.maxLength = maximum;
    const state = node('small', 'ui-field-detail');
    const update = configured => { state.textContent = configured ? 'A credential is saved on this receiver.' : 'No credential is saved.';
      control.placeholder = configured ? 'Leave blank to keep saved credential' : 'Enter credential'; };
    update(saved);
    const clear = input('', 'checkbox'); clear.className = 'ui-selection-check';
    const clearLabel = node('label', 'alerts-check-row'); clearLabel.append(clear, node('span', '', 'Clear saved credential'));
    clearLabel.hidden = !saved;
    const field = node('div', 'alerts-form'); field.append(formField(label, control), state, clearLabel);
    return { element: field, control, clear, value: () => clear.checked ? '' : control.value || undefined,
      changed: () => Boolean(control.value || clear.checked), saved: configured => { control.value = ''; clear.checked = false; clearLabel.hidden = !configured; update(configured); } };
  }
  function settingsSection(title) {
    const form = node('form', 'admin-form settings-page-form ui-settings-form');
    const body = node('div', 'admin-section-body'); body.append(form);
    const panel = section(title, body); panel.querySelector('.ui-section-title').replaceChildren(node('h2', 'ui-section-heading', title)); panel.classList.add('ui-settings-panel'); element.append(panel);
    return { form, panel };
  }
  function footer(form, label, changed) {
    const status = node('div'); status.setAttribute('role', 'status');
    const save = button(label, null, true); save.type = 'submit';
    const actions = node('footer', 'settings-form-footer'); actions.append(status, save); form.append(actions);
    const workflow = createFormWorkflow({ form, submit: save, feedback: status, changed });
    return { workflow, status, save };
  }
  function renderGeneral() {
    const { form } = settingsSection('General');
    const enabled = toggle('Enable alerts', snapshot.general.enabled);
    const name = input(snapshot.general.sender_label, 'text', true); name.maxLength = 80;
    const url = input(snapshot.general.site_url || '', 'url'); url.placeholder = 'https://vce.example.com'; url.maxLength = 2048;
    form.append(enabled.element, formField('VCE name', name), formField('VCE link address', url,
      'Optional for email and Pushover links. Browser push requires a public HTTPS address.'));
    const values = () => ({ enabled: enabled.control.checked, sender_label: name.value.trim(), site_url: url.value.trim() });
    let saved = JSON.stringify(values());
    const { workflow } = footer(form, 'Save general settings', () => JSON.stringify(values()) !== saved);
    form.addEventListener('submit', event => { event.preventDefault(); void workflow.save(async () => {
      await write('/config', 'PUT', { revision: snapshot.revision, ...values() }); saved = JSON.stringify(values());
    }, { saving: 'Saving general settings…' }); });
  }
  function renderSmtp() {
    const { form, panel } = settingsSection('Email (SMTP)');
    const smtp = snapshot.smtp;
    const enabled = toggle('Enable email delivery', smtp.enabled);
    const host = input(smtp.host); host.maxLength = 253;
    const port = input(smtp.port, 'number'); port.min = '1'; port.max = '65535'; port.step = '1';
    const security = choice('Connection security', [['starttls', 'STARTTLS'], ['tls', 'TLS'], ['none', 'None']], smtp.security);
    const plainWarning = node('p', 'ui-field-detail', 'Messages and login details are sent without encryption.');
    security.element.append(plainWarning);
    const syncSecurity = () => { plainWarning.hidden = security.control.value !== 'none'; };
    security.control.addEventListener('change', syncSecurity); syncSecurity();
    const username = input(smtp.username); username.autocomplete = 'username';
    const password = secret('Password', smtp.password_saved, 4096);
    const from = input(smtp.from_address, 'email'); from.maxLength = 254;
    const fromName = input(smtp.from_name); fromName.maxLength = 100;
    const connection = node('div', 'settings-field-grid'); connection.append(formField('SMTP server', host), formField('Port', port));
    const authentication = node('div', 'settings-field-grid'); authentication.append(
      formField('Username', username, 'Leave blank when the server does not require authentication.'), password.element);
    const sender = node('div', 'settings-field-grid'); sender.append(formField('From address', from), formField('Sender name', fromName));
    form.append(enabled.element, connection, security.element, authentication, sender);
    const values = () => ({ enabled: enabled.control.checked, host: host.value.trim(), port: Number(port.value),
      security: security.control.value, username: username.value, from_address: from.value.trim(), from_name: fromName.value.trim() });
    let saved = JSON.stringify(values());
    const { workflow } = footer(form, 'Save email settings', () => JSON.stringify(values()) !== saved || password.changed());
    const syncRequired = () => { host.required = from.required = enabled.control.checked; };
    enabled.control.addEventListener('change', syncRequired); syncRequired();
    form.addEventListener('submit', async event => {
      event.preventDefault();
      if (workflow.isBusy() || password.clear.checked && !await confirmAction('Clear the saved SMTP password? Email delivery that requires authentication may stop.',
        { title: 'Clear SMTP password', confirmLabel: 'Clear password', tone: 'danger' })) return;
      void workflow.save(async () => {
      const smtp = values(); if (password.value() !== undefined) smtp.password = password.value();
      await write('/notifications', 'PUT', { connectors_revision: snapshot.connectors_revision, smtp });
      saved = JSON.stringify(values()); password.saved(snapshot.smtp.password_saved);
    }, { saving: 'Saving email settings…' }); });
    addDestinations(panel, 'smtp');
  }
  function renderPushover() {
    const { form, panel } = settingsSection('Pushover');
    const enabled = toggle('Enable Pushover delivery', snapshot.pushover.enabled);
    const token = secret('Application API token', snapshot.pushover.application_token_saved, 30);
    form.append(enabled.element, token.element);
    let savedEnabled = enabled.control.checked;
    const { workflow } = footer(form, 'Save Pushover settings', () => enabled.control.checked !== savedEnabled || token.changed());
    form.addEventListener('submit', async event => {
      event.preventDefault();
      if (workflow.isBusy() || token.clear.checked && !await confirmAction('Clear the saved Pushover application token? Pushover delivery will stop until a token is configured.',
        { title: 'Clear Pushover token', confirmLabel: 'Clear token', tone: 'danger' })) return;
      void workflow.save(async () => {
      const pushover = { enabled: enabled.control.checked }; if (token.value() !== undefined) pushover.application_token = token.value();
      await write('/notifications', 'PUT', { connectors_revision: snapshot.connectors_revision, pushover });
      savedEnabled = enabled.control.checked; token.saved(snapshot.pushover.application_token_saved);
    }, { saving: 'Saving Pushover settings…' }); });
    addDestinations(panel, 'pushover');
  }
  function renderBrowser() {
    const { form } = settingsSection('Browser push');
    const enabled = toggle('Enable browser push', snapshot.browser.enabled);
    form.append(enabled.element, node('p', 'ui-field-detail',
      'Listeners subscribe on Topics. Save a public HTTPS address in General, then open that address on the phone to check that it is reachable.'));
    let savedEnabled = enabled.control.checked;
    const { workflow } = footer(form, 'Save browser settings', () => enabled.control.checked !== savedEnabled);
    form.addEventListener('submit', event => { event.preventDefault(); void workflow.save(async () => {
      await write('/notifications', 'PUT', { connectors_revision: snapshot.connectors_revision, browser: { enabled: enabled.control.checked } });
      savedEnabled = enabled.control.checked;
    }, { saving: 'Saving browser settings…' }); });
  }
  function addDestinations(panel, connector) {
    const content = node('div', 'ui-section-body');
    const heading = node('div', 'ui-action-row ui-action-row-start'); heading.append(node('h3', 'ui-section-heading', 'Destinations'),
      button('Add destination', () => void editDestination(connector), true),
      button('Refresh delivery status', async () => {
        await operations.run(async () => {
          const value = await read();
          if (disposed) return;
          const latest = new Map(value.destinations.map(destination => [destination.id, destination.last_delivery]));
          snapshot.destinations = snapshot.destinations.map(destination => ({ ...destination, last_delivery: latest.get(destination.id) }));
          renderDestinations();
        }, { pending: 'Refreshing delivery status…', success: '' }).catch(() => {});
      }));
    const rows = node('div', 'alerts-form'); content.append(heading, rows); panel.append(content);
    destinationLists.set(connector, rows);
  }
  const operations = createActionWorkflow({ surface: element, feedback });
  function renderDestinations() {
    for (const [connector, host] of destinationLists) {
      host.replaceChildren();
      const destinations = snapshot.destinations.filter(destination => destination.connector === connector);
      for (const destination of destinations) {
        const row = node('div', 'ui-surface-inset ui-section-body');
        const copy = node('div', 'ui-heading-group'); copy.append(node('strong', '', destination.name),
          node('small', '', destination.topic_ids.map(id => snapshot.topics.find(topic => topic.id === id)?.name || 'Unavailable topic').join(' · ') || 'No topics selected'));
        const actions = node('div', 'ui-action-row');
        const edit = iconButton('icon-edit', 'Edit destination: ' + destination.name); edit.addEventListener('click', () => void editDestination(connector, destination));
        const remove = iconButton('icon-trash', 'Delete destination: ' + destination.name); remove.addEventListener('click', async () => {
          if (!await confirmAction(`Delete “${destination.name}”? It will stop receiving alerts.`, { title: 'Delete destination', confirmLabel: 'Delete destination', tone: 'danger' })) return;
          await operations.run(() => write('/destinations/' + encodeURIComponent(destination.id), 'DELETE', { revision: snapshot.revision }), { pending: 'Deleting destination…' }).catch(() => {});
        });
        actions.append(edit, button('Send test', async () => {
          if (!await confirmAction(`Send a test notification to “${destination.name}”?`, { title: 'Send test notification', confirmLabel: 'Send test notification', tone: 'primary' })) return;
          await operations.run(async () => {
            const value = await write('/destinations/' + encodeURIComponent(destination.id) + '/test', 'POST', {}, false);
            operations.showFeedback(value.status === 'accepted' ? 'status' : value.status === 'retry' ? 'warning' : 'error', value.message);
          }, { pending: 'Sending test notification…', success: null }).catch(() => {});
        }), remove);
        row.append(copy, uiStatus(destination.enabled ? 'Enabled' : 'Paused', 'neutral'));
        const last = destination.last_delivery;
        if (last) {
          const stateLabels = { pending: 'Waiting to send', queued: 'Waiting to send', retry: 'Retry scheduled',
            push_accepted: 'Accepted by service', accepted: 'Accepted by service', opened: 'Opened', failed: 'Delivery failed',
            expired: 'Alert expired', cancelled: 'Delivery cancelled' };
          const delivery = node('div', 'ui-heading-group');
          delivery.append(node('small', '', 'Last alert delivery'), uiStatus(stateLabels[last.state] || last.state,
            ['failed', 'expired'].includes(last.state) ? 'danger' : last.state === 'retry' ? 'warning' : 'neutral'),
            node('small', '', new Date(last.updated_at_ms).toLocaleString()));
          if (last.error) delivery.append(node('p', 'ui-field-detail', last.error));
          if (last.state === 'retry' && last.next_at_ms) delivery.append(node('small', '', 'Next attempt: ' + new Date(last.next_at_ms).toLocaleString()));
          row.append(delivery);
        }
        row.append(actions); host.append(row);
      }
      if (!destinations.length) host.append(node('p', 'ui-field-detail', 'No destinations configured. Add one, then choose its topics.'));
    }
    operations.refreshControls();
  }
  async function editDestination(connector, existing = null) {
    const revision = snapshot.revision;
    const draft = existing || { id: createId(), connector, name: '', enabled: true, topic_ids: [] };
    const form = node('form', 'alerts-form');
    const name = input(draft.name, 'text', true); name.maxLength = 80;
    const enabled = toggle('Enable destination', draft.enabled);
    const recipient = input(connector === 'smtp' ? draft.address || '' : '', connector === 'smtp' ? 'email' : 'password', !existing);
    recipient.maxLength = connector === 'smtp' ? 254 : 30;
    if (connector === 'pushover') { recipient.autocomplete = 'new-password'; recipient.placeholder = existing ? 'Leave blank to keep saved key' : 'Enter user or group key'; }
    form.append(formField('Destination name', name), enabled.element,
      formField(connector === 'smtp' ? 'Recipient address' : 'User or group key', recipient));
    const topics = new Set(draft.topic_ids);
    const choices = node('div', 'alerts-form'); choices.setAttribute('role', 'group'); choices.setAttribute('aria-label', 'Topics');
    choices.append(node('h3', 'ui-section-heading', 'Topics'));
    snapshot.topics.forEach(topic => {
      const check = input('', 'checkbox'); check.className = 'ui-selection-check'; check.checked = topics.has(topic.id);
      check.addEventListener('change', () => check.checked ? topics.add(topic.id) : topics.delete(topic.id));
      const label = node('label', 'alerts-check-row'); label.append(check, node('span', '', topic.name + (!topic.enabled ? ' · paused' : ''))); choices.append(label);
    });
    if (!snapshot.topics.length) choices.append(node('p', 'ui-field-detail', 'Create a topic on Alerts, then select it here.'));
    const status = node('div'); const save = button(existing ? 'Save destination' : 'Add destination', null, true); save.type = 'submit';
    const cancel = button('Cancel', () => modal.close());
    const reload = button('Reload current values', () => {
      const reopen = async () => {
        await operations.run(async () => {
          const latest = await read(); if (disposed) return;
          snapshot = latest; renderDestinations();
          const current = latest.destinations.find(destination => destination.id === draft.id);
          if (!current) throw new Error('This destination no longer exists. Review the destination list.');
          void editDestination(connector, current);
        }, { pending: 'Reloading destination…', success: '' }).catch(() => {});
      };
      if (modal.close(reopen)) void reopen();
    }); reload.hidden = true;
    form.append(choices, status, modalFooter(reload, cancel, save));
    const modal = openReadOnlyModal((existing ? 'Edit ' : 'Add ') + connectorName(connector) + ' destination', form,
      { id: 'notification-destination-editor', className: 'modal-size-small' }); activeModal = modal; await modal.ready;
    const workflow = createFormWorkflow({ form, submit: save, feedback: status, modal });
    form.addEventListener('submit', event => { event.preventDefault(); void workflow.save(async () => {
      const destination = { id: draft.id, name: name.value.trim(), connector, enabled: enabled.control.checked, topic_ids: [...topics] };
      if (connector === 'smtp') destination.address = recipient.value.trim();
      else if (recipient.value) destination.user_key = recipient.value.trim();
      await write('/destinations', 'POST', { revision, destination });
    }, { saving: 'Saving destination…', onSuccess: () => { modal.setDirty(false); modal.close(); },
      onError: error => {
        if (error.status === 409) {
          reload.hidden = false; workflow.setReady(false);
          return { state: 'warning', message: 'This destination changed elsewhere. Your draft was kept. Reload current values before saving again.' };
        }
        return { state: 'error', message: error.message || 'The destination could not be saved. Try again.' };
      } }); });
    modal.focus(name);
  }
  async function load() {
    await operations.run(async () => {
      const value = await read(); if (disposed) return;
      snapshot = value; element.replaceChildren(feedback);
      renderGeneral(); renderSmtp(); renderPushover(); renderBrowser(); renderDestinations();
    }, { pending: 'Loading notification settings…', success: '' }).catch(() => {
      if (!disposed) feedback.append(button('Retry', () => void load()));
    });
  }
  const close = () => { disposed = true; activeModal?.close(); };
  signal?.addEventListener('abort', close, { once: true });
  const ready = load(); return { element, ready, close };
}
