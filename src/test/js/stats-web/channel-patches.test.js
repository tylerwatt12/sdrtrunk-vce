'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');

const application = fs.readFileSync(process.argv[2], 'utf8');

function functionSource(name, nextName) {
  const start = application.indexOf(`function ${name}(`);
  let end = application.indexOf(`\nfunction ${nextName}(`, start);
  if (end < 0) end = application.indexOf(`\nasync function ${nextName}(`, start);
  assert.notEqual(start, -1, `Missing ${name}`);
  assert.notEqual(end, -1, `Missing function after ${name}`);
  return application.slice(start, end);
}

const patchTypeLabel = Function(`
  ${functionSource('patchTypeLabel', 'patchMembersByLocalGroup')}
  return patchTypeLabel;
`)();

assert.equal(patchTypeLabel(1), 'Patch');
assert.equal(patchTypeLabel(2), 'Simulselect');
assert.equal(patchTypeLabel(0), 'Unknown');
assert.equal(patchTypeLabel(null), 'Unknown');
assert.equal(patchTypeLabel(99), 'Unknown');

const patchMembersByLocalGroup = Function(`
  ${functionSource('patchMembersByLocalGroup', 'renderChannelNeighbors')}
  return patchMembersByLocalGroup;
`)();

const members = patchMembersByLocalGroup([
  { local_patch_group_id: 500, local_talkgroup_id: 101 },
  { local_patch_group_id: 700, local_talkgroup_id: 303 },
  { local_patch_group_id: 500, local_talkgroup_id: 202 },
  { local_talkgroup_id: 999 }
]);

assert.deepEqual([...members.keys()], [500, 700]);
assert.deepEqual(members.get(500).map((row) => row.local_talkgroup_id), [101, 202]);
assert.deepEqual(members.get(700).map((row) => row.local_talkgroup_id), [303]);
assert.equal(members.has(undefined), false, 'Malformed rows must not collapse into one undefined patch group');

const patchRenderer = functionSource('renderTrunkedChannel', 'specialIdentifierLabel');
assert.match(patchRenderer, /id: 'regroup-type', label: 'Type', render: \(row\) => patchTypeLabel\(row\.regroup_type\)/);
assert.match(patchRenderer, /groupIdentityValue\(row, \{ id: row\.local_patch_group_id, alias: row\.patch_alias_name, color: row\.patch_alias_color \}\)/);
assert.match(patchRenderer, /groupIdentityValue\(member, \{ id: member\.local_talkgroup_id \}\)/);
assert.match(patchRenderer, /radioIdentityValue\(member, \{ id: member\.local_radio_id \}\)/);
assert.doesNotMatch(patchRenderer, /id: '(?:patch-name|member-talkgroup-names|member-radio-names)'/);
assert.match(patchRenderer, /value !== null && value !== undefined && value !== ''/);
assert.match(patchRenderer, /omittedMembers\(row, 'talkgroups'\)/);
assert.match(patchRenderer, /pager\(patchPage, 'bottom', 'Patch groups'\)/);
assert.match(patchRenderer, /data\.members_truncated/);
assert.doesNotMatch(patchRenderer, /row\.patch_group|member\.talkgroup_id|member\.radio_id/);

const channelTabs = functionSource('trunkedChannelTabItems', 'trunkedChannelTabs');
assert.match(channelTabs, /channelCapability\(channel, 'channels'\) \|\| channelCapability\(channel, 'frequency_bands'\)/);
assert.doesNotMatch(channelTabs, /id: 'band-plan'/);
assert.match(patchRenderer, /requestedTab === 'band-plan' \? 'frequencies'/);
assert.match(patchRenderer, /channel-frequency-layout/);
assert.match(patchRenderer, /renderTrunkedChannelFrequencies\(channel, renderContext, frequencyColumn\)/);
assert.match(patchRenderer, /renderTrunkedChannelBandPlans\(channel, data\)/);

const styles = fs.readFileSync('stats-web/assets/styles/features/entity-details.css', 'utf8');
assert.match(styles, /\.channel-frequency-layout\.two-columns\s*\{\s*grid-template-columns: repeat\(2, minmax\(0, 1fr\)\)/);
assert.match(styles, /@media \(max-width: 900px\)[\s\S]*?\.channel-frequency-layout\.two-columns\s*\{\s*grid-template-columns: minmax\(0, 1fr\)/);
const sharedStyles = fs.readFileSync('stats-web/assets/styles/compositions/workspaces.css', 'utf8');
assert.match(sharedStyles, /\.async-section-content\.ui-table-content\s*\{\s*padding: 0/);
assert.match(styles, /\.channel-band-plan-column \.async-section-content\s*\{\s*padding: 0/);
assert.match(application, /host\.classList\.toggle\('ui-table-content', Boolean\(host\.querySelector\(':scope > \.ui-table-wrap'\)\)\)/);
