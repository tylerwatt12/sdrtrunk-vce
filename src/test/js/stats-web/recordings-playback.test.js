'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

class AudioFixture {
  constructor() {
    this.events = new Map();
    this.paused = true;
    this.currentTime = 0;
    this.duration = NaN;
    this.volume = 1;
    this.src = '';
    this.playCount = 0;
  }
  addEventListener(name, callback) {
    const callbacks = this.events.get(name) || [];
    callbacks.push(callback);
    this.events.set(name, callbacks);
  }
  emit(name) { (this.events.get(name) || []).forEach((callback) => callback()); }
  async play() { this.playCount++; this.paused = false; this.emit('play'); }
  pause() { this.paused = true; this.emit('pause'); }
  removeAttribute(name) { if (name === 'src') this.src = ''; }
  load() { this.currentTime = 0; this.duration = NaN; }
}

class ElementFixture {
  constructor(tag, className, text) {
    this.tagName = tag;
    this.dataset = {};
    this.className = className || '';
    this.classList = { add: (...names) => { this.className = [this.className, ...names].filter(Boolean).join(' '); } };
    this.textContent = text || '';
    this.children = [];
    this.childNodes = this.children;
    this.attributes = new Map();
    this.events = new Map();
    this.isConnected = true;
  }
  append(...children) { this.children.push(...children); }
  replaceChildren(...children) { this.children = children; this.childNodes = this.children; }
  setAttribute(name, value) { this.attributes.set(name, value); }
  addEventListener(name, callback) { this.events.set(name, callback); }
  focus() { this.focused = true; }
  get firstElementChild() { return this.children[0]; }
}

const node = (...args) => new ElementFixture(...args);
const text = (element) => typeof element === 'object' ?
  [element.textContent, ...(element.children || []).map(text)].join(' ') : String(element);
const descendants = (element) => [element, ...(element.children || []).filter((child) =>
  typeof child === 'object').flatMap(descendants)];
const settle = async () => { for (let i = 0; i < 12; i++) await Promise.resolve(); };
const deferred = () => { let resolve; const promise = new Promise((done) => { resolve = done; }); return { promise, resolve }; };
const call = (id, start = id * 1000) => ({ id, start_ms: start, duration_ms: 30_000,
  talkgroup_id: 1201, talkgroup_alias: 'North Dispatch', source_id: 1863924, protocol: 'APCO25_PHASE2' });

function displayClock() {
  let now = 10_000, nextTimer = 0;
  const timers = new Map();
  return {
    now: () => now,
    setTimeout: (callback, delay) => {
      const timer = ++nextTimer;
      timers.set(timer, { callback, due: now + delay });
      return timer;
    },
    clearTimeout: (timer) => timers.delete(timer),
    advance(milliseconds) {
      const target = now + milliseconds;
      let next;
      while ((next = [...timers].sort((a, b) => a[1].due - b[1].due)[0]) && next[1].due <= target) {
        now = next[1].due;
        timers.delete(next[0]);
        next[1].callback();
      }
      now = target;
    },
    pending: () => timers.size
  };
}

async function main() {
  const modulePath = path.resolve(process.argv[2] || path.resolve(__dirname,
    '../../../../stats-web/assets/features/recordings.js'));
  const source = fs.readFileSync(modulePath, 'utf8').replace('../core/action-workflows.js?v=1',
    pathToFileURL(path.resolve(path.dirname(modulePath), '../core/action-workflows.js')).href);
  const labelsUrl = pathToFileURL(path.resolve(path.dirname(modulePath), '../core/system-labels.js')).href;
  const radioLabelsUrl = pathToFileURL(path.resolve(path.dirname(modulePath), '../core/radio-labels.js')).href;
  const sourceNamesUrl = pathToFileURL(path.resolve(path.dirname(modulePath), '../core/source-names.js')).href;
  const callValueFormatUrl = pathToFileURL(path.resolve(path.dirname(modulePath), '../core/call-value-format.js')).href;
  const callAudioDetailsUrl = pathToFileURL(path.resolve(path.dirname(modulePath), '../core/call-audio-details.js')).href;
  const formWorkflowsUrl = pathToFileURL(path.resolve(path.dirname(modulePath), '../core/form-workflows.js')).href;
  const callDisplayRetentionUrl = pathToFileURL(path.resolve(path.dirname(modulePath), '../core/call-display-retention.js')).href;
  const guideDataUrl = pathToFileURL(path.resolve(path.dirname(modulePath), '../guides/recordings-data.js')).href;
  const executable = source.replace(/from '\.\.\/core\/alias-colors\.js\?v=\d+'/, `from '${pathToFileURL(path.resolve(path.dirname(modulePath), '../core/alias-colors.js')).href}'`).replace(/^import .*dual-range.*;\r?\n/m, 'const createDualRange = () => {};\n')
    .replace(/from '\.\.\/core\/system-labels\.js\?v=\d+'/, `from '${labelsUrl}'`)
    .replace(/from '\.\.\/core\/radio-labels\.js\?v=\d+'/, `from '${radioLabelsUrl}'`)
    .replace(/from '\.\.\/core\/source-names\.js\?v=\d+'/, `from '${sourceNamesUrl}'`)
    .replace(/from '\.\.\/core\/call-value-format\.js\?v=\d+'/, `from '${callValueFormatUrl}'`)
    .replace(/from '\.\.\/core\/call-audio-details\.js\?v=\d+'/, `from '${callAudioDetailsUrl}'`)
    .replace(/from '\.\.\/core\/form-workflows\.js\?v=\d+'/, `from '${formWorkflowsUrl}'`)
    .replace(/from '\.\.\/core\/recording-play-history\.js\?v=\d+'/, `from '${pathToFileURL(path.resolve(path.dirname(modulePath), '../core/recording-play-history.js')).href}'`)
    .replace(/from '\.\.\/core\/call-display-retention\.js\?v=\d+'/, `from '${callDisplayRetentionUrl}'`)
    .replace(/from '\.\.\/guides\/recordings-data\.js\?v=\d+'/, `from '${guideDataUrl}'`);
  const { createRecordingsFeature, recordingSuggestionFilters, recordingResultFilter, recordingRefinementFilters,
    recordingIdentitySelections, recordingIdentitySelectionKey, recordingDiscoveryPeriod,
    recordingQualityGroups, recordingQualityFilterError, recordingQualityFilterLabel,
    recordingGapMilliseconds, recordingPageGaps, recordingGapLabel, recordingSearchTiming } = await import(
    `data:text/javascript;base64,${Buffer.from(executable).toString('base64')}`);
  assert.deepEqual(recordingQualityGroups({}), [], 'Old recordings must not acquire zero-valued quality measurements');
  assert.deepEqual(recordingQualityGroups({ vc_quality_pct: null, vc_decoded_frames: null, vc_fec_errors: 0,
    vc_fec_protected_bits: 0 }), [], 'Unavailable counters and an absent FEC denominator stay unavailable');
  const qualityGroups = recordingQualityGroups({ vc_quality_pct: 0, vc_decoded_frames: 0, vc_repeated_frames: 4,
    vc_concealed_frames: 2, vc_missing_frames: 1, vc_fec_errors: 0, vc_fec_protected_bits: 800 });
  assert.deepEqual(qualityGroups, [['Voice decoding', [
    ['Voice decode quality', '0.0%'], ['Decoded frames', 0], ['Repeated frames', 4], ['Concealed frames', 2],
    ['Missing frames (estimated)', 1]]], ['Error correction', [
    ['FEC errors', 0], ['FEC protected bits', 800], ['FEC correction rate', '0.000%']]]],
  'Measured zero remains different from missing measurements');
  assert.equal(recordingQualityGroups({ vc_fec_errors: 2, vc_fec_protected_bits: 800 })[0][1][2][1], '0.250%');
  for (const invalid of ['NaN', 'Infinity', '-1', '101', ' '])
    assert.ok(recordingQualityFilterError({ min_quality_percent: invalid }));
  assert.ok(recordingQualityFilterError({ min_quality_percent: '95', max_quality_percent: '94.9' }));
  assert.ok(recordingQualityFilterError({ has_quality: 'false', min_quality_percent: '0' }));
  assert.equal(recordingQualityFilterError({ has_quality: 'false' }), null);
  assert.equal(recordingQualityFilterError({ min_quality_percent: '0', max_quality_percent: '100' }), null);
  assert.equal(recordingQualityFilterError({ min_quality_percent: '95.1234', max_quality_percent: '99.9999' }), null);
  assert.equal(recordingQualityFilterLabel({}), '');
  assert.equal(recordingQualityFilterLabel({ has_quality: 'false' }), 'Quality unavailable');
  assert.equal(recordingQualityFilterLabel({ has_quality: 'true' }), 'Has quality measurements');
  assert.equal(recordingQualityFilterLabel({ min_quality_percent: '0' }), 'Voice quality: at least 0%');
  assert.equal(recordingQualityFilterLabel({ max_quality_percent: '0' }), 'Voice quality: up to 0%');
  assert.equal(recordingQualityFilterLabel({ min_quality_percent: '90', max_quality_percent: '99.5' }), 'Voice quality: 90–99.5%');
  const scopedGroup = { id: 1201, system_key: 'p25:00001:001' };
  const selectedTarget = { key: 'talkgroups', filters: { talkgroups: JSON.stringify([scopedGroup]), targets_any: 'true' } };
  const scopedSearch = { channel_ids: JSON.stringify(['north']), from_ms: '1000', transcript: 'dispatch' };
  const narrowed = { ...scopedSearch, ...recordingRefinementFilters(selectedTarget, scopedSearch) };
  assert.equal(narrowed.channel_ids, scopedSearch.channel_ids, 'Filtering a talkgroup must retain a channel-only scope');
  assert.equal(narrowed.targets_any, '', 'The selected talkgroup must intersect the existing channel scope');
  assert.equal(narrowed.from_ms, '1000'); assert.equal(narrowed.transcript, 'dispatch');
  const canonicalRadio = { key: 'radio_id', filters: { radio_identity_key: 'v1-r-00001-001-30914' } };
  assert.equal(recordingRefinementFilters(canonicalRadio, {}, 'source').radio_role, 'source',
    'A canonical source radio must remain a source-only filter');
  assert.equal(recordingRefinementFilters(canonicalRadio, {}, 'target').radio_role, 'any',
    'A destination radio keeps participant matching distinct from the source action');
  const alternatives = { ...scopedSearch, talkgroups: JSON.stringify([scopedGroup]), targets_any: 'true' };
  assert.equal(recordingRefinementFilters(selectedTarget, alternatives).channel_ids, '',
    'A selected talkgroup already admitted by an OR search does not require the other channel branch');
  const otherGroup = { ...selectedTarget, filters: { talkgroups: JSON.stringify([{ ...scopedGroup, id: 1202 }]), targets_any: 'true' } };
  assert.equal(recordingRefinementFilters(otherGroup, alternatives).channel_ids, scopedSearch.channel_ids,
    'A talkgroup admitted only through the channel branch must retain that branch');
  assert.equal(recordingRefinementFilters({ key: 'channel_id', filters: { channel_id: 'north' } }, alternatives).talkgroups, '',
    'A selected channel already admitted by OR narrows to that channel');
  assert.equal(recordingRefinementFilters({ key: 'channel_id', filters: { channel_id: 'south' } }, alternatives).targets_any, '',
    'A channel admitted only through a talkgroup must intersect that talkgroup scope');
  const earlier = { start_ms: 10_000, end_ms: 40_000, duration_ms: 999_000 };
  const later = { start_ms: 70_000, duration_ms: 5_000 };
  assert.equal(recordingGapMilliseconds(earlier, later), 30_000,
    'The inclusive thirty-second threshold uses the earlier explicit end, not start-to-start');
  assert.equal(recordingGapMilliseconds(later, earlier), 30_000,
    'The same adjacent calls have the same gap in ascending and descending results');
  assert.equal(recordingGapMilliseconds(earlier, { ...later, start_ms: 69_999 }), null);
  assert.equal(recordingGapMilliseconds({ ...earlier, end_ms: 90_000 }, later), null,
    'Overlapping calls cannot imply a transmission gap');
  assert.equal(recordingGapMilliseconds({ start_ms: 10_000, duration_ms: 30_000 }, later), 30_000,
    'Duration supplies a missing end timestamp');
  assert.equal(recordingGapMilliseconds({ start_ms: 10_000, end_ms: 9_000, duration_ms: 30_000 }, later), 30_000,
    'An end before the start falls back to a valid duration');
  assert.equal(recordingGapMilliseconds({ start_ms: '0', duration_ms: '0' }, { start_ms: '30000' }), 30_000,
    'Finite zero timestamps and numeric strings are valid captured values');
  for (const invalid of [null, '', 'unknown', -1, Number.NaN, Infinity]) {
    assert.equal(recordingGapMilliseconds({ start_ms: invalid, duration_ms: 10_000 }, later), null);
    assert.equal(recordingGapMilliseconds({ start_ms: 10_000, duration_ms: invalid }, later), null,
      'Missing or invalid duration cannot invent an end timestamp');
  }
  assert.equal(recordingGapMilliseconds({ start_ms: 10_000 }, later), null);
  assert.equal(recordingGapMilliseconds(earlier, { start_ms: 10_000 }), null,
    'Identical starts do not imply a gap');
  const nested = [{ start_ms: 0, end_ms: 200_000 }, { start_ms: 50_000, end_ms: 60_000 },
    { start_ms: 230_000, end_ms: 240_000 }];
  assert.deepEqual([...recordingPageGaps(nested)], [[2, 30_000]],
    'A nested short call cannot inflate the gap after a longer concurrent call');
  assert.deepEqual([...recordingPageGaps([...nested].reverse())], [[1, 30_000]],
    'Descending display attaches the same interval before the preceding visible row');
  assert.deepEqual([...recordingPageGaps([{ ...nested[0], end_ms: 400_000 }, ...nested.slice(1)])], [],
    'A long ongoing call suppresses apparent gaps between shorter covered calls');
  assert.deepEqual([...recordingPageGaps([{ start_ms: 0 }, ...nested.slice(1)])], [],
    'Unknown call length cannot establish silence later in the page');
  assert.deepEqual([...recordingPageGaps([{ start_ms: 'invalid' }, ...nested.slice(1)])], [],
    'An invalid timestamp cannot establish a page-wide chronological interval');
  assert.deepEqual([...recordingPageGaps([{ start_ms: 1_100_000, end_ms: 1_120_000 },
    { start_ms: 1_100_000, end_ms: 1_110_000 }, { start_ms: 1_000_000, end_ms: 1_010_000 }])], [[2, 90_000]],
    'Descending equal-start rows keep the chronological boundary beside the earliest displayed tie');
  assert.equal(recordingGapLabel(30_000), '30s');
  assert.equal(recordingGapLabel(135_999), '2m 15s');
  assert.equal(recordingGapLabel(60_000), '1m');
  assert.equal(recordingGapLabel(90_061_000), '1d 1h 1m 1s');
  assert.equal(recordingSearchTiming(123.4), 'Loaded in 123 ms');
  assert.equal(recordingSearchTiming(1_234), 'Loaded in 1.2 s');
  assert.equal(recordingSearchTiming(-1), 'Loaded in 0 ms');
  const pendingDates = Object.freeze({ range: '30d', from_ms: '1000', to_ms: '9000' });
  assert.deepEqual(recordingDiscoveryPeriod(pendingDates, 4_000_000_000),
    { from_ms: '1408000000', to_ms: '4000000000' },
    'Pending relative dates scope name discovery without waiting for Search');
  assert.deepEqual(recordingDiscoveryPeriod({ ...pendingDates, range: 'custom' }, 4_000_000_000),
    { from_ms: '1000', to_ms: '9000' }, 'Custom discovery preserves the exact selected interval');
  assert.equal(pendingDates.from_ms, '1000', 'Suggestion lookup cannot mutate the applied date interval');
  const sameNumber = [
    { id: 1201, system_key: 'p25:00001:001', label: 'Fire Dispatch' },
    { id: 1201, system_key: 'p25:00002:002', label: 'County Dispatch' },
    { id: 1201, system_key: null, label: 'Unidentified' },
    { id: 1201, system_key: 'p25:00001:001', identity_key: 'v1-g-00002-002-1201' }
  ];
  const selections = recordingIdentitySelections(JSON.stringify(sameNumber));
  assert.equal(selections.length, 4);
  assert.equal(new Set(selections.map(recordingIdentitySelectionKey)).size, 4,
    'Repeated numeric IDs keep receiving systems and permanent identities separate');
  assert.ok(selections.every(row => !Object.hasOwn(row, 'label')),
    'Display names cannot become submitted recording identities');
  assert.deepEqual(recordingIdentitySelections('broken JSON'), []);
  assert.deepEqual(recordingIdentitySelections('{"id":1201}'), []);
  assert.deepEqual(recordingIdentitySelections([{ id: -1, system_key: null }, { id: 1201 }]), [],
    'Invalid and unscoped identities cannot silently become broader filters');
  const zeroGroup = { id: 0, system_key: 'nxdn:7' };
  assert.deepEqual(recordingIdentitySelections([zeroGroup], 'talkgroup'), [zeroGroup],
    'Talkgroup zero remains selectable for recorded NXDN groups');
  assert.deepEqual(recordingIdentitySelections([zeroGroup], 'radio'), [],
    'Radio zero remains invalid');
  const typed = [
    { id: null, system_key: null, protocol: 'TAIT1200', value: 'UNIT-007a' },
    { id: null, system_key: null, protocol: 'MDC1200', value: 'UNIT-007a' },
    { id: 7, system_key: null }
  ];
  assert.deepEqual(recordingIdentitySelections(typed), typed,
    'Typed auxiliary identities preserve exact captured strings and namespaces');
  const rawNamespaces = [
    { id: 7, system_key: null, protocol: 'DMR' }, { id: 7, system_key: null, protocol: 'NXDN' }
  ];
  assert.deepEqual(recordingIdentitySelections(rawNamespaces), rawNamespaces);
  assert.equal(new Set(rawNamespaces.map(recordingIdentitySelectionKey)).size, 2,
    'Raw numeric IDs cannot merge across protocols when a system is unidentified');
  assert.deepEqual(recordingIdentitySelections([{ id: 7, system_key: null, protocol: 'APCO25_PHASE2' }]),
    [{ id: 7, system_key: null, protocol: 'APCO25' }], 'P25 raw namespaces cover both phases');
  assert.deepEqual(recordingIdentitySelections([{ id: 0, system_key: null, protocol: 'DMR' }], 'talkgroup'), [],
    'Talkgroup zero requires the NXDN namespace');
  assert.deepEqual(recordingIdentitySelections([{ id: 0, system_key: 'nxdn:7', protocol: 'APCO25' }], 'talkgroup'), [],
    'Explicit non-NXDN namespaces cannot borrow a system label to admit zero');
  assert.equal(new Set(typed.map(recordingIdentitySelectionKey)).size, 3,
    'Equal values in different signaling protocols remain separate from numeric radio identities');
  assert.deepEqual(recordingIdentitySelections([{ id: null, system_key: null, protocol: 'DCS', value: '023' }]), [],
    'DCS tone evidence must not become a fake radio choice');
  const nxdnZeroCall = { protocol: 'NXDN', system_key: 'nxdn:7', talkgroup_id: 0 };
  assert.deepEqual(JSON.parse(recordingResultFilter(nxdnZeroCall,
    { kind: 'talkgroup', radio_system_key: 'nxdn:7', identity_key: 'v1-g-x-x-0' }, 'target').filters.talkgroups),
    [{ id: 0, system_key: 'nxdn:7', protocol: 'NXDN' }], 'NXDN zero drilldown keeps protocol and receiving system');
  for (const protocol of ['DMR', 'NXDN']) {
    const raw = recordingResultFilter({ protocol, channel_id: 'same-channel', source_id: 7 }, { kind: 'radio' }, 'source');
    assert.deepEqual(JSON.parse(raw.filters.radios), [{ id: 7, system_key: null, protocol }]);
    assert.equal(raw.filters.channel_id, 'same-channel');
  }
  const foreignUnknown = recordingResultFilter({ protocol: 'APCO25', source_id: 7, channel_id: 'channel',
    source_home_wacn: 1, source_home_system_id: 2, source_home_id: 99 }, { kind: 'radio' }, 'source');
  assert.deepEqual(JSON.parse(foreignUnknown.filters.radios), [{ id: 99, system_key: null, identity_key: 'v1-r-00001-002-99' }]);
  const localUnknownHome = recordingResultFilter({ protocol: 'APCO25', system_key: 'p25:00001:001', source_id: 7 }, { kind: 'radio' }, 'source');
  assert.deepEqual(JSON.parse(localUnknownHome.filters.radios), [{ id: 7, system_key: 'p25:00001:001', protocol: 'APCO25' }]);
  assert.equal(recordingResultFilter(nxdnZeroCall,
    { kind: 'radio', radio_system_key: 'nxdn:7', identity_key: 'v1-r-x-x-0' }, 'source'), null);
  assert.deepEqual(JSON.parse(recordingResultFilter(nxdnZeroCall,
    { kind: 'radio', auxiliary: true, protocol: 'TAIT1200', value: 'UNIT-007a', role: 'source' }).filters.radios),
    [{ ...typed[0], system_key: 'nxdn:7' }], 'Auxiliary drilldown submits its exact captured namespace and value');
  const auxiliaryFilters = recordingResultFilter(nxdnZeroCall,
    { kind: 'radio', auxiliary: true, protocol: 'TAIT1200', value: 'UNIT-007a', role: 'source' }).filters;
  for (const key of ['radio_id', 'radio_identity_key', 'radio_min', 'radio_max']) assert.equal(auxiliaryFilters[key], '',
    'Auxiliary drilldown replaces legacy radio constraints rather than combining them');
  const previousFilters = Object.freeze({ q: 'Previous name', system_key: 'p25:00002:002',
    radio_id: '401', radio_identity_key: 'v1-r-00002-002-777', talkgroup_id: '1201', radio_min: '400', radio_max: '500',
    talkgroup_min: '1200', talkgroup_max: '1300', alias_list_id: '7',
    channel_id: 'channel-7', wacn: '1', sysid: '1', rfss: '1', site_id: '3',
    from_ms: '1000', to_ms: '9000', min_duration_ms: '500', transcript: 'arrival',
    protocol: 'APCO25', voice_type: 'CLEAR' });
  for (const id of [null, 0, '401', '777']) {
    const suggestion = Object.freeze({ kind: 'radio', id, label: 'Foreign OTA %_401',
      name_query: 'Foreign OTA %_401', system_key: 'p25:00001:001' });
    const selected = recordingSuggestionFilters(previousFilters, suggestion);
    assert.deepEqual(selected, { ...previousFilters, q: 'Foreign OTA %_401',
      system_key: 'p25:00001:001', radio_id: '', radio_identity_key: '', talkgroup_id: '', talkgroup_identity_key: '',
      radio_min: '', radio_max: '', talkgroup_min: '', talkgroup_max: '', alias_list_id: '' },
    'OTA selection must search its exact name in the receiving system without stale raw identity constraints');
    assert.notEqual(selected, previousFilters, 'Selecting a suggestion must return independent filter state');
    assert.equal(previousFilters.radio_id, '401', 'Selecting a foreign subscriber must preserve the prior input object');
    assert.equal(suggestion.id, id, 'Missing, zero, and canonical IDs must not be rewritten into Working IDs');
  }
  for (const suggestion of [
    { kind: 'radio', id: '401', label: '401', system_key: 'p25:00001:001' },
    { kind: 'radio', id: '401', label: 'Local configured Alias', alias_list_id: 7 },
    { kind: 'talkgroup', id: '1201', label: 'Fire Dispatch' },
    { kind: 'radio_range', id: '400-500', min_id: 400, max_id: 500, label: 'Field radios' },
    { kind: 'talkgroup_range', id: '1200-1300', min_id: 1200, max_id: 1300, label: 'Fire groups' }
  ]) {
    const selected = recordingSuggestionFilters(previousFilters, Object.freeze(suggestion));
    assert.deepEqual(selected, previousFilters,
      'Numeric and configured suggestions must retain the existing numeric selection path');
    assert.notEqual(selected, previousFilters, 'Unchanged suggestion filters still return a shallow copy');
  }
  const recordedIdentity = Object.freeze({ ...call(8), system_key: 'p25:00001:001',
    channel_id: 'channel-7', talkgroup_id: 1201, source_id: 401,
    source_home_wacn: 2, source_home_system_id: 2, source_home_id: 777 });
  const foreignReference = Object.freeze({ kind: 'radio', radio_system_key: 'p25:00001:001',
    identity_key: 'v1-r-00002-002-777' });
  assert.deepEqual(recordingResultFilter(recordedIdentity, foreignReference, 'source').filters,
    { system_key: 'p25:00001:001', radio_identity_key: 'v1-r-00002-002-777',
      radio_id: '', radio_min: '', radio_max: '' },
    'A foreign source filters its permanent address within the recorded receiving system, never its Working ID');
  assert.deepEqual(recordingResultFilter(recordedIdentity, null, 'source').filters,
    recordingResultFilter(recordedIdentity, foreignReference, 'source').filters,
    'Complete saved home metadata supplies the same exact identity without a navigation reference');
  const destination = Object.freeze({ ...recordedIdentity, talkgroup_id: null, call_type: 'DIRECT',
    destination_radio_id: 402, target_home_wacn: 3, target_home_system_id: 3, target_home_id: 778 });
  assert.equal(recordingResultFilter(destination, null, 'target').filters.radio_identity_key,
    'v1-r-00003-003-778', 'Destination links use their own home identity rather than the source');
  assert.deepEqual(recordingResultFilter(recordedIdentity,
    { kind: 'talkgroup', radio_system_key: 'p25:00001:001', identity_key: 'v1-g-00001-001-1201' },
    'target').filters,
  { system_key: 'p25:00001:001', talkgroup_identity_key: 'v1-g-00001-001-1201', talkgroup_id: '', talkgroup_min: '', talkgroup_max: '' },
  'Selecting a talkgroup clears only its replaced numeric range');
  assert.equal(recordingResultFilter({ ...recordedIdentity, target_home_wacn: 2,
    target_home_system_id: 2, target_home_id: 777 },
  { kind: 'talkgroup', radio_system_key: 'p25:00001:001', identity_key: 'v1-g-00002-002-777' },
  'target').filters.talkgroup_identity_key, 'v1-g-00002-002-777', 'A foreign talkgroup filters its full home tuple within its recorded serving scope');
  assert.equal(recordingResultFilter({ ...recordedIdentity, target_home_wacn: 1,
    target_home_system_id: 1, target_home_id: 777 },
  { kind: 'talkgroup', radio_system_key: 'p25:00001:001', identity_key: 'v1-g-00001-001-777' },
  'target').filters.talkgroup_identity_key, 'v1-g-00001-001-777', 'The canonical home talkgroup filters separately from its observed local TG ID');
  for (const protocol of ['DMR', 'NXDN']) {
    const system = `${protocol.toLowerCase()}:7`;
    assert.deepEqual(recordingResultFilter({ ...recordedIdentity, protocol, system_key: system },
      { kind: 'radio', radio_system_key: system, identity_key: 'v1-r-x-x-401' }, 'source').filters,
    { system_key: system, radio_id: '', radio_identity_key: '', radio_min: '', radio_max: '', radio_role: 'source',
      radios: JSON.stringify([{ id: 401, system_key: system, protocol }]) },
    `${protocol} filters retain the recorded numeric radio ID in its receiving system`);
  }
  assert.deepEqual(recordingResultFilter({ ...recordedIdentity,
    audio_from: { wacn: 1, system_id: 1, rfss: 2, site_id: 3 } }, null, 'site').filters,
  { system_key: 'p25:00001:001', site: '', wacn: '1', sysid: '1', rfss: '2', site_id: '3' },
  'Site filters use the complete recorded site tuple');
  assert.equal(recordingResultFilter({ ...recordedIdentity,
    audio_from: { wacn: 1, system_id: 1, site_id: 3 } }, null, 'site'), null,
  'An incomplete site must not become an ambiguous broader site filter');
  assert.equal(recordingResultFilter(recordedIdentity,
    { kind: 'radio', radio_system_key: 'p25:00002:002', identity_key: 'v1-r-00002-002-777' }, 'source'), null,
  'A reference from a different serving system cannot rewrite the recorded scope');
  for (const reference of [{ kind: 'radio', identity_key: 'v1-r-invalid' },
    { kind: 'radio', identity_key: 'v1-g-00001-001-1201' }, { kind: 'unknown', key: 'unknown' }]) {
    assert.equal(recordingResultFilter(recordedIdentity, reference), null,
      'Unsupported or malformed references remain readable without an incorrect filter');
  }
  assert.equal(recordingResultFilter(recordedIdentity,
    { kind: 'radio_system', key: 'p25:00002:002' }, 'Source home system name'), null,
  'Home-system labels do not accidentally replace the recorded serving-system filter');
  assert.equal(recordingResultFilter({ ...recordedIdentity, source_home_id: null }, null, 'source'), null,
    'Partial home metadata cannot imply a permanent subscriber identity');
  assert.equal(recordedIdentity.source_id, 401);
  assert.equal(foreignReference.identity_key, 'v1-r-00002-002-777');
  const originalAudio = global.Audio;
  const audios = [];
  global.Audio = class extends AudioFixture { constructor() { super(); audios.push(this); } };
  const make = (requestJson, overrides = {}) => createRecordingsFeature({ node, requestJson,
    stopLiveAudio: async () => {}, isPrimaryAdmin: () => false, canViewRadio: () => true,
    callDisplayRetentionClock: displayClock(),
    entityRefHref: (ref) => ref?.key ? `/entity/${ref.key}` : null,
    anchor: (label, target, className) => { const link = node('a', className, label); link.setAttribute('href', target); return link; },
    href: (view, query) => `?view=${view}&${new URLSearchParams(query)}`, ...overrides });
  try {
    let stoppedLive = 0;
    const metadata = deferred();
    const feature = make(() => metadata.promise, { stopLiveAudio: async () => { stoppedLive++; } });
    const playback = feature.playback;
    const notifications = [];
    const unsubscribe = playback.subscribeState((state) => notifications.push(state));
    assert.equal(playback.viewState().stopped, true);
    assert.equal(audios.length, 1, 'One feature instance must own one persistent Audio instance');
    playback.play(call(1));
    await settle();
    assert.equal(stoppedLive, 1, 'Recordings must stop live audio before starting');
    assert.equal(playback.viewState().playing, true);
    assert.equal(playback.viewState().detailsLoading, true);
    metadata.resolve({ call: { ...call(1), size_bytes: 88_000 }, transcription: { status: 'complete', text: 'Unit clear.' } });
    await settle();
    assert.equal(playback.viewState().current.size_bytes, 88_000);
    assert.equal(playback.viewState().current.transcription.text, 'Unit clear.');
    playback.seek(45);
    assert.equal(playback.viewState().currentTime, 30, 'Seek must clamp to the recording duration');
    playback.skipSeconds(-10);
    assert.equal(playback.viewState().currentTime, 20);
    playback.setVolume(0.35);
    assert.equal(playback.viewState().volume, 0.35);
    playback.stop();
    assert.equal(playback.viewState().current.id, 1, 'Stop must retain the recording for replay');
    assert.equal(playback.viewState().displayCall, null, 'Stop must clear the visible call immediately');
    assert.equal(playback.viewState().stopped, true);
    await playback.toggle();
    assert.equal(playback.viewState().playing, true, 'Play after Stop must restart the retained recording');
    await playback.toggle();
    assert.equal(playback.viewState().paused, true);
    assert.equal(playback.viewState().displayCall.id, 1, 'Pause keeps the current call visible');
    const notificationCount = notifications.length;
    unsubscribe();
    playback.setVolume(0.4);
    assert.equal(notifications.length, notificationCount, 'Detached presentations must receive no updates');
    playback.reset();
    assert.equal(playback.viewState().current, null, 'Permission loss must be able to clear retained metadata');

    const firstDetail = deferred();
    const secondDetail = deferred();
    const stale = make((url) => url.endsWith('/1') ? firstDetail.promise : secondDetail.promise).playback;
    stale.play(call(1));
    await settle();
    stale.play(call(2));
    await settle();
    secondDetail.resolve({ call: { ...call(2), channel_name: 'Current channel' }, transcription: { status: 'pending' } });
    await settle();
    firstDetail.resolve({ call: { ...call(1), channel_name: 'Stale channel' }, transcription: { status: 'complete', text: 'Stale.' } });
    await settle();
    assert.equal(stale.viewState().current.id, 2);
    assert.equal(stale.viewState().current.channel_name, 'Current channel');
    assert.equal(stale.viewState().current.transcription.status, 'pending', 'Late details cannot replace a newer call');

    const queue = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) })).playback;
    queue.play(call(1));
    await settle();
    queue.play(call(2), 'queue');
    queue.play(call(3), 'queue');
    await queue.next();
    await settle();
    assert.equal(queue.viewState().current.id, 2);
    assert.equal(queue.viewState().canPrevious, true);
    queue.previous();
    await settle();
    assert.equal(queue.viewState().current.id, 1);
    assert.deepEqual(queue.viewState().queue.map((row) => row.id), [2, 3], 'Previous must retain forward queue order');
    await queue.next();
    assert.equal(queue.viewState().current.id, 2);
    queue.clearQueue();
    assert.equal(queue.viewState().current.id, 2, 'Clear queue must preserve current playback');
    assert.equal(queue.viewState().playing, true);
    assert.equal(queue.viewState().canNext, false);

    let clickStops = 0;
    const clicking = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
      { stopLiveAudio: async () => { clickStops++; } }).playback;
    clicking.playClicked(call(1));
    await settle();
    const clickAudio = audios.at(-1);
    assert.equal(clicking.viewState().current.id, 1, 'A card Play click must start an empty queue');
    assert.equal(clicking.viewState().playing, true);
    assert.deepEqual(clicking.viewState().queue, []);
    clicking.seek(12);
    clicking.playClicked(call(2));
    await settle();
    assert.equal(clicking.viewState().current.id, 1, 'Adding to a playing queue must preserve the current call');
    assert.equal(clickAudio.currentTime, 12, 'Adding another call must not restart the current audio');
    assert.equal(clickAudio.playCount, 1);
    assert.equal(clickStops, 1, 'Appending to an active queue must not stop live audio again');
    assert.deepEqual(clicking.viewState().queue.map((row) => row.id), [2]);
    await clicking.toggle();
    assert.equal(clicking.viewState().paused, true);
    clicking.playClicked(call(3));
    await settle();
    assert.equal(clicking.viewState().current.id, 1, 'A card Play click resumes the paused current call');
    assert.equal(clicking.viewState().playing, true);
    assert.equal(clickAudio.currentTime, 12, 'Resuming a paused queue must retain its position');
    assert.equal(clickAudio.playCount, 2);
    assert.deepEqual(clicking.viewState().queue.map((row) => row.id), [2, 3]);
    clicking.stop();
    clicking.playClicked(call(4));
    await settle();
    assert.equal(clicking.viewState().current.id, 2, 'A stopped queue restarts from its waiting head, not its retained old call');
    assert.deepEqual(clicking.viewState().queue.map((row) => row.id), [3, 4]);

    let passiveStops = 0;
    const passive = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
      { stopLiveAudio: async () => { passiveStops++; } }).playback;
    passive.play(call(1), 'queue');
    passive.play(call(2), 'queue');
    await settle();
    const passiveAudio = audios.at(-1);
    assert.equal(passive.viewState().current, null, 'Explicit Add to queue must remain passive');
    assert.equal(passiveAudio.playCount, 0);
    assert.equal(passiveStops, 0, 'Explicit Add to queue must not interrupt live audio');
    passive.playClicked(call(3));
    await settle();
    assert.equal(passive.viewState().current.id, 1, 'Card Play starts the oldest waiting call');
    assert.deepEqual(passive.viewState().queue.map((row) => row.id), [2, 3]);
    assert.equal(passiveAudio.playCount, 1);

    const finishedClock = displayClock();
    const finished = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
      { callDisplayRetentionClock: finishedClock }).playback;
    const finishedNotifications = [];
    finished.subscribeState((snapshot) => finishedNotifications.push(snapshot));
    finished.playClicked(call(1));
    await settle();
    audios.at(-1).emit('ended');
    await settle();
    assert.equal(finished.viewState().stopped, true);
    assert.equal(finished.viewState().current.id, 1);
    assert.equal(finished.viewState().displayCall.id, 1, 'Natural completion retains the displayed call');
    finishedClock.advance(4999);
    assert.equal(finished.viewState().displayCall.id, 1);
    finishedClock.advance(1);
    assert.equal(finished.viewState().displayCall, null, 'The default five-second deadline clears the display');
    assert.equal(finishedNotifications.at(-1).displayCall, null, 'Expiry updates all subscribed player presentations');
    assert.equal(finished.viewState().current.id, 1, 'Expiry preserves the recording for transport controls');
    assert.equal(finishedClock.pending(), 0);
    finished.playClicked(call(2));
    await settle();
    assert.equal(finished.viewState().current.id, 2, 'A finished queue must start the clicked call instead of replaying retained metadata');
    assert.deepEqual(finished.viewState().queue, []);

    const clickPreferences = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) })).playback;
    clickPreferences.applyPlaybackPreferences({ recording_click_mode: 'once', call_display_hangtime_seconds: 5 });
    clickPreferences.playClicked(call(1));
    await settle();
    clickPreferences.playClicked(call(2));
    await settle();
    assert.equal(clickPreferences.viewState().current.id, 2, 'A loaded Play once preference replaces the playing call');
    assert.deepEqual(clickPreferences.viewState().queue, []);
    clickPreferences.applyPlaybackPreferences({ recording_click_mode: 'queue', call_display_hangtime_seconds: 5 });
    clickPreferences.playClicked(call(3));
    await settle();
    assert.equal(clickPreferences.viewState().current.id, 2, 'Switching account preferences restores its queue behavior');
    assert.deepEqual(clickPreferences.viewState().queue.map(row => row.id), [3]);

    const recordingVolume = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) })).playback;
    recordingVolume.applyPlaybackPreferences({ volume: 0.35 }, { identity: 'account-a' });
    assert.equal(recordingVolume.viewState().volume, 0.35, 'Recordings starts with the shared saved volume');
    recordingVolume.setVolume(0.7);
    recordingVolume.applyPlaybackPreferences({ volume: 0.35 }, { identity: 'account-a' });
    assert.equal(recordingVolume.viewState().volume, 0.7, 'An earlier settings save cannot interrupt a volume edit');
    const volumeSaved = deferred();
    const volumeCommit = recordingVolume.commitVolume(() => volumeSaved.promise);
    recordingVolume.applyPlaybackPreferences({ volume: 0.7 }, { identity: 'account-a' });
    volumeSaved.resolve();
    await volumeCommit;
    assert.equal(recordingVolume.viewState().volume, 0.7);
    recordingVolume.setVolume(0.4);
    await assert.rejects(recordingVolume.commitVolume(() => Promise.reject(new Error('Save unavailable'))));
    assert.equal(recordingVolume.viewState().volume, 0.7, 'A failed volume save restores the confirmed choice');
    recordingVolume.setVolume(0.2);
    const oldVolumeSaved = deferred();
    const oldVolumeCommit = recordingVolume.commitVolume(() => oldVolumeSaved.promise);
    recordingVolume.applyPlaybackPreferences({ volume: 0.8 }, { identity: 'account-b' });
    oldVolumeSaved.resolve();
    await oldVolumeCommit;
    assert.equal(recordingVolume.viewState().volume, 0.8, 'An obsolete volume save cannot overwrite another profile');

    const queuedEndClock = displayClock();
    const queuedEnd = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
      { callDisplayRetentionClock: queuedEndClock }).playback;
    queuedEnd.play(call(1));
    await settle();
    queuedEnd.play(call(2), 'queue');
    audios.at(-1).emit('ended');
    await settle();
    assert.equal(queuedEnd.viewState().displayCall.id, 2, 'A queued call replaces the completed call without waiting');
    assert.equal(queuedEnd.viewState().playing, true);
    queuedEndClock.advance(5000);
    assert.equal(queuedEnd.viewState().displayCall.id, 2, 'An old deadline cannot clear a later playing call');
    assert.equal(queuedEndClock.pending(), 0);
    audios.at(-1).emit('ended');
    await settle();
    queuedEndClock.advance(2000);
    queuedEnd.applyPlaybackPreferences({ call_display_hangtime_seconds: 10 });
    queuedEndClock.advance(7999);
    assert.equal(queuedEnd.viewState().displayCall.id, 2);
    queuedEndClock.advance(1);
    assert.equal(queuedEnd.viewState().displayCall, null, 'Preference changes use the original completion timestamp');
    await queuedEnd.toggle();
    queuedEnd.applyPlaybackPreferences({ call_display_hangtime_seconds: 0 });
    audios.at(-1).emit('ended');
    await settle();
    assert.equal(queuedEnd.viewState().displayCall, null, 'Zero hangtime clears immediately on natural completion');
    assert.equal(queuedEndClock.pending(), 0);

    const lateRetainedDetails = deferred();
    const detailsClock = displayClock();
    const retainedDetails = make(() => lateRetainedDetails.promise,
      { callDisplayRetentionClock: detailsClock }).playback;
    retainedDetails.play(call(1));
    await settle();
    audios.at(-1).emit('ended');
    await settle();
    detailsClock.advance(4000);
    lateRetainedDetails.resolve({ call: { ...call(1), channel_name: 'Retained channel' },
      transcription: { status: 'complete', text: 'Late transcript.' } });
    await settle();
    assert.equal(retainedDetails.viewState().displayCall.channel_name, 'Retained channel');
    assert.equal(retainedDetails.viewState().displayCall.transcription.text, 'Late transcript.');
    detailsClock.advance(1000);
    assert.equal(retainedDetails.viewState().displayCall, null, 'Late call details cannot extend the display deadline');
    await retainedDetails.toggle();
    await retainedDetails.toggle();
    detailsClock.advance(60_000);
    assert.equal(retainedDetails.viewState().paused, true);
    assert.equal(retainedDetails.viewState().displayCall.id, 1, 'Paused recordings remain visible beyond hangtime');
    await retainedDetails.toggle();
    audios.at(-1).emit('ended');
    await settle();
    assert.equal(detailsClock.pending(), 1);
    retainedDetails.stop();
    assert.equal(retainedDetails.viewState().displayCall, null);
    assert.equal(detailsClock.pending(), 0, 'Stop cancels a pending completed-call deadline');
    await retainedDetails.toggle();
    audios.at(-1).emit('ended');
    await settle();
    retainedDetails.reset();
    assert.equal(retainedDetails.viewState().current, null);
    assert.equal(retainedDetails.viewState().displayCall, null);
    assert.equal(detailsClock.pending(), 0, 'Permission reset cancels retained call information');

    const continuationClock = displayClock();
    const retainedContinuationRequest = deferred();
    const retainedContinuation = make((url) => url.includes('?') ? retainedContinuationRequest.promise :
      Promise.resolve({ call: call(1) }), { callDisplayRetentionClock: continuationClock }).playback;
    retainedContinuation.play(call(1), 'continue');
    await settle();
    audios.at(-1).emit('ended');
    await settle();
    assert.equal(retainedContinuation.viewState().displayCall.id, 1);
    continuationClock.advance(5000);
    assert.equal(retainedContinuation.viewState().displayCall, null,
      'Waiting for the next matching calls cannot prolong the completed call');
    retainedContinuationRequest.resolve({ calls: [], next_cursor: null });
    await settle();
    assert.equal(retainedContinuation.viewState().displayCall, null,
      'A late empty continuation cannot restart hangtime');

    let startStops = 0;
    const pendingClickStart = deferred();
    const startingClicks = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
      { stopLiveAudio: () => { startStops++; return pendingClickStart.promise; } }).playback;
    startingClicks.playClicked(call(1));
    await settle();
    startingClicks.playClicked(call(2));
    startingClicks.playClicked(call(3));
    await settle();
    assert.equal(startingClicks.viewState().loading, true);
    assert.equal(startStops, 1, 'Clicks during a pending start must append without starting competing audio');
    pendingClickStart.resolve();
    await settle();
    assert.equal(startingClicks.viewState().current.id, 1);
    assert.deepEqual(startingClicks.viewState().queue.map((row) => row.id), [2, 3]);
    assert.equal(audios.at(-1).playCount, 1, 'A pending queue head starts exactly once');

    let resumeStops = 0;
    const pendingClickResume = deferred();
    const resumingClicks = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
      { stopLiveAudio: () => ++resumeStops === 1 ? Promise.resolve() : pendingClickResume.promise }).playback;
    resumingClicks.playClicked(call(1));
    await settle();
    const resumeAudio = audios.at(-1);
    await resumingClicks.toggle();
    resumingClicks.playClicked(call(2));
    resumingClicks.playClicked(call(3));
    await settle();
    assert.equal(resumeStops, 2, 'Clicks during a paused resume must share one live-audio stop');
    pendingClickResume.resolve();
    await settle();
    assert.equal(resumingClicks.viewState().current.id, 1);
    assert.equal(resumingClicks.viewState().playing, true);
    assert.deepEqual(resumingClicks.viewState().queue.map((row) => row.id), [2, 3]);
    assert.equal(resumeAudio.playCount, 2, 'Paused audio resumes exactly once');

    let occurrenceStops = 0;
    const staleOccurrenceResume = deferred();
    const occurrences = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
      { stopLiveAudio: () => ++occurrenceStops === 2 ? staleOccurrenceResume.promise : Promise.resolve() }).playback;
    occurrences.playClicked(call(1));
    await settle();
    const firstOccurrenceKey = occurrences.viewState().current._queueEntryKey;
    const occurrenceAudio = audios.at(-1);
    await occurrences.toggle();
    occurrences.playClicked(call(1));
    await settle();
    await occurrences.next();
    assert.notEqual(occurrences.viewState().current._queueEntryKey, firstOccurrenceKey);
    await occurrences.toggle();
    assert.equal(occurrences.viewState().paused, true);
    staleOccurrenceResume.resolve();
    await settle();
    assert.equal(occurrences.viewState().paused, true,
      'A late resume for an earlier occurrence must not resume a newer paused occurrence of the same recording');
    assert.equal(occurrenceAudio.playCount, 2);

    for (const cancel of ['stop', 'reset', 'clearQueue']) {
      let cancellationStops = 0;
      const cancelledResume = deferred();
      const cancelled = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
        { stopLiveAudio: () => ++cancellationStops === 1 ? Promise.resolve() : cancelledResume.promise }).playback;
      cancelled.playClicked(call(1));
      await settle();
      const cancelledAudio = audios.at(-1);
      await cancelled.toggle();
      cancelled.playClicked(call(2));
      await settle();
      cancelled[cancel]();
      cancelledResume.resolve();
      await settle();
      assert.equal(cancelledAudio.playCount, 1, `${cancel} must invalidate a pending card-click resume`);
      assert.equal(cancelled.viewState().playing, false);
      if (cancel === 'reset') assert.equal(cancelled.viewState().current, null);
      if (cancel === 'clearQueue') assert.deepEqual(cancelled.viewState().queue, []);
    }

    const retryClicked = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) })).playback;
    retryClicked.viewState();
    const retryAudio = audios.at(-1);
    let retryAttempts = 0;
    retryAudio.play = async function() {
      if (++retryAttempts === 1) throw new Error('Playback was blocked');
      await AudioFixture.prototype.play.call(this);
    };
    retryClicked.playClicked(call(1));
    await settle();
    assert.equal(retryClicked.viewState().playing, false);
    assert.match(retryClicked.viewState().status, /Press Play to retry/);
    retryClicked.playClicked(call(2));
    await settle();
    assert.equal(retryClicked.viewState().current.id, 1, 'Retry must resume the blocked queue head');
    assert.equal(retryClicked.viewState().playing, true);
    assert.deepEqual(retryClicked.viewState().queue.map((row) => row.id), [2]);
    assert.equal(retryAttempts, 2);

    const reorderStop = deferred();
    const reordering = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
      { stopLiveAudio: () => reorderStop.promise }).playback;
    reordering.play(call(1), 'queue');
    reordering.play(call(2), 'queue');
    const staleAdvance = reordering.next();
    await settle();
    reordering.playQueued(reordering.viewState().queue[1]._queueEntryKey);
    await settle();
    reorderStop.resolve();
    await staleAdvance;
    await settle();
    assert.equal(reordering.viewState().current.id, 2,
      'Selecting a queue row while live audio is stopping must invalidate the previously captured row');
    assert.deepEqual(reordering.viewState().queue.map((row) => row.id), [1],
      'The replacement start must consume only the requested queue row');

    const removalStop = deferred();
    const removing = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) }),
      { stopLiveAudio: () => removalStop.promise }).playback;
    removing.play(call(1), 'queue');
    removing.play(call(2), 'queue');
    const removedAdvance = removing.next();
    await settle();
    removing.removeQueued(removing.viewState().queue[0]._queueEntryKey);
    await settle();
    removalStop.resolve();
    await removedAdvance;
    await settle();
    assert.equal(removing.viewState().current.id, 2,
      'Removing a row during a pending start must never play the removed recording');
    assert.deepEqual(removing.viewState().queue, []);

    const repeated = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) })).playback;
    const repeatedCall = call(1);
    repeated.play(repeatedCall, 'queue');
    repeated.play(repeatedCall, 'queue');
    repeated.play(call(2), 'queue');
    const repeatedRows = repeated.viewState().queue;
    assert.notEqual(repeatedRows[0]._queueEntryKey, repeatedRows[1]._queueEntryKey,
      'Repeated recordings must have independently actionable queue entries');
    assert.match(repeated.queueHref(), /recording_queue=1%2C1%2C2/,
      'Shared links must preserve repeated public call IDs without internal queue keys');
    assert.doesNotMatch(repeated.queueHref(), /recording-entry/);
    repeated.playQueued(repeatedRows[1]._queueEntryKey);
    await settle();
    assert.equal(repeated.viewState().current._queueEntryKey, repeatedRows[1]._queueEntryKey,
      'Play must target the requested repeated occurrence');
    assert.deepEqual(repeated.viewState().queue.map((row) => row._queueEntryKey),
      [repeatedRows[0]._queueEntryKey, repeatedRows[2]._queueEntryKey]);
    repeated.play(repeatedCall, 'queue');
    const secondRepeatedKey = repeated.viewState().queue.at(-1)._queueEntryKey;
    repeated.removeQueued(secondRepeatedKey);
    assert.equal(repeated.viewState().queue[0]._queueEntryKey, repeatedRows[0]._queueEntryKey,
      'Removing the later repeated entry must preserve the earlier occurrence');
    repeated.play(repeatedCall, 'queue');
    repeated.removeQueued(1);
    assert.equal(repeated.viewState().queue.filter((row) => row.id === 1).length, 1,
      'ID-only compatibility must remove exactly one occurrence');

    const pendingAudioPlay = deferred();
    const delayedPlayback = make(async (url) => ({ call: call(Number(url.split('/').at(-1))) })).playback;
    delayedPlayback.viewState();
    const delayedAudio = audios.at(-1);
    let audioPlayCount = 0;
    delayedAudio.play = async function() {
      this.paused = false;
      this.emit('play');
      if (++audioPlayCount === 1) await pendingAudioPlay.promise;
    };
    delayedPlayback.play(call(1));
    await settle();
    assert.equal(delayedPlayback.viewState().loading, true);
    delayedPlayback.play(call(2), 'queue');
    delayedPlayback.playQueued(delayedPlayback.viewState().queue[0]._queueEntryKey);
    await settle();
    assert.equal(delayedPlayback.viewState().current.id, 2);
    pendingAudioPlay.resolve();
    await settle();
    assert.equal(delayedPlayback.viewState().current.id, 2,
      'Late audio play completion cannot restore an interrupted queue entry');
    assert.equal(delayedPlayback.viewState().loading, false);

    const pendingContinuation = deferred();
    const continuationRequests = [];
    const continuing = make(async (url) => {
      if (!url.includes('?')) return { call: call(Number(url.split('/').at(-1)), 1000) };
      continuationRequests.push(url);
      return pendingContinuation.promise;
    }).playback;
    continuing.play(call(1, 1000), 'continue');
    await settle();
    const pendingAdvance = continuing.next();
    await settle();
    assert.equal(continuationRequests.length, 1, 'Next must await an in-progress continuation request');
    pendingContinuation.resolve({ calls: [call(0, 999), call(1, 1000), call(2, 1000), call(3, 1001)], next_cursor: null });
    await pendingAdvance;
    await settle();
    assert.equal(continuing.viewState().current.id, 2, 'Continuation must exclude the anchor and older calls');
    assert.deepEqual(continuing.viewState().queue.map((row) => row.id), [3]);
    assert.match(continuationRequests[0], /sort=asc/);

    const canceledContinuation = deferred();
    const cancellation = make(async (url) => url.includes('?') ? canceledContinuation.promise : { call: call(1) }).playback;
    cancellation.play(call(1), 'continue');
    await settle();
    cancellation.clearQueue();
    canceledContinuation.resolve({ calls: [call(2)], next_cursor: null });
    await settle();
    assert.deepEqual(cancellation.viewState().queue, [], 'Cleared continuation results must not repopulate the queue');
    assert.equal(cancellation.viewState().current.id, 1);

    const delayedLiveStop = deferred();
    const canceledStart = make(async () => ({ call: call(1) }), { stopLiveAudio: () => delayedLiveStop.promise }).playback;
    canceledStart.play(call(1));
    await settle();
    canceledStart.clearQueue();
    delayedLiveStop.resolve();
    await settle();
    assert.equal(canceledStart.viewState().current, null, 'Clearing while transport is loading cannot resurrect a cleared call');
    assert.equal(canceledStart.viewState().playing, false);

    const sharedRequests = [];
    let sourceMode = 'talker_alias';
    const sharing = make(async (url) => {
      sharedRequests.push(url);
      if (url.endsWith('/2')) throw new Error('Recording unavailable');
      return { call: call(Number(url.split('/').at(-1))) };
    }, { getSourceNameDisplay: () => sourceMode }).playback;
    assert.equal(await sharing.loadSharedQueue(new URLSearchParams('recording_queue=3,2,1')), true);
    assert.deepEqual(sharing.viewState().queue.map((row) => row.id), [3, 1], 'Shared queue must preserve URL order');
    assert.equal(sharing.viewState().playing, false, 'Opening a shared URL must never autoplay');
    assert.match(sharing.viewState().status, /1 calls are unavailable/);
    assert.match(sharing.queueHref(), /recording_queue=3%2C1/);
    const beforeInvalid = sharedRequests.length;
    assert.equal(await sharing.loadSharedQueue({ recording_queue: '1,x,2' }), false);
    assert.equal(await sharing.loadSharedQueue({ recording_queue: Array.from({ length: 101 }, (_, i) => i + 1).join(',') }), false);
    assert.equal(sharedRequests.length, beforeInvalid, 'Invalid or unbounded queue links must perform no fetches');
    const loadingShared = deferred();
    const cancelShared = make(() => loadingShared.promise).playback;
    const pendingShared = cancelShared.loadSharedQueue({ recording_queue: '1' });
    cancelShared.reset();
    loadingShared.resolve({ call: call(1) });
    assert.equal(await pendingShared, false);
    assert.deepEqual(cancelShared.viewState().queue, [], 'Permission reset must invalidate pending shared queue results');

    const richCall = { ...call(8), end_ms: 31_000, size_bytes: 88_000, timeslot: 1,
      system_name: 'GCRCN', system_key: 'p25:bee00:49f',
      wacn: 0xBEE00, system_id: 0x49F, rfss_id: 10, site_id: 11, nac: 293,
      source_home_system_name: 'Home Network', target_home_system_name: 'Home Network',
      source_home_wacn: 0xBEE00, source_home_system_id: 0x4A2, source_home_id: 1863924,
      target_home_wacn: 0xBEE00, target_home_system_id: 0x4A2, target_home_id: 1201,
      source_entity_ref: { key: 'source' }, target_entity_ref: { key: 'target' },
      channel_name: 'County North', channel_id: 'channel-7', channel_entity_ref: { key: 'channel' },
      audio_from: { system_name: 'Receiving Network', wacn: 0xBEE00, system_id: 0x4A2, rfss_id: 1, site_id: 3 },
      also_received_on: [{ wacn: 0xBEE00, system_id: 0x4A2, rfss_id: 1, site_id: 4 }],
      patch_members: [{ kind: 'talkgroup', id: 1202, home_system_name: 'Member Home Network', home_wacn: 0xBEE00,
        home_system_id: 0x4A2, home_identity_id: 1202, entity_ref: { key: 'member' } }] };
    const details = node('div');
    sharing.renderDetails(details, richCall);
    const rendered = text(details);
    for (const field of ['Recording ID', 'Ended', 'File size', 'Timeslot', 'Source home WACN', 'Target home identity',
      'Received site identities', 'Winning site WACN', 'Patch member identities', 'Member 1 home identity', 'BEE00',
      'GCRCN', 'Source home system name', 'Target home system name', 'Home Network',
      'Winning site system name', 'Receiving Network', 'Member 1 home system name', 'Member Home Network']) {
      assert.ok(rendered.includes(field), `Recording detail must include ${field}`);
    }
    assert.ok(descendants(details).some((child) => child.attributes?.get('href') === '/entity/member'),
      'Patch member identities must preserve available drilldown links');
    const detailFact = (name) => {
      for (const list of descendants(details).filter((child) => child.tagName === 'dl')) {
        const index = list.children.findIndex((child) => child.tagName === 'dt' && child.textContent === name);
        if (index >= 0) return text(list.children[index + 1]).trim();
      }
      return null;
    };
    for (const [name, expected] of Object.entries({
      WACN: '0xBEE00 (781824)', SysID: '0x49F (1183)', RFSS: '0x0A (10)',
      'Site ID': '0x0B (11)', NAC: '0x125 (293)',
      'Source home WACN': '0xBEE00 (781824)', 'Source home system': '0x4A2 (1186)',
      'Target home WACN': '0xBEE00 (781824)', 'Target home system': '0x4A2 (1186)',
      'Winning site WACN': '0xBEE00 (781824)', 'Winning site SysID': '0x4A2 (1186)',
      'Winning site RFSS': '0x01 (1)', 'Winning site ID': '0x03 (3)',
      'Received site 1 ID': '0x04 (4)',
      'Member 1 home WACN': '0xBEE00 (781824)', 'Member 1 home system': '0x4A2 (1186)',
      Timeslot: '1', 'Source home identity': '1863924', 'Target home identity': '1201'
    })) {
      assert.equal(detailFact(name), expected,
        `Recording ${name} must retain its identity with the appropriate display format`);
    }

    const primaryFact = (recording, name) => {
      sharing.renderDetails(details, recording);
      const facts = details.firstElementChild.children;
      const index = facts.findIndex((child) => child.tagName === 'dt' && child.textContent === name);
      return text(facts[index + 1]).trim();
    };
    const localRadio = { ...call(9), system_key: 'p25:bee00:348',
      source_home_wacn: 0xBEE00, source_home_system_id: 0x348, source_home_id: 1863924 };
    assert.equal(primaryFact(localRadio, 'Source'), 'Radio 1863924',
      'Confirmed local recording radios must not repeat their WACN and SysID');
    const namedSource = { ...localRadio, source_alias: 'Engine 4', source_ota_alias: 'ENG 4' };
    assert.equal(primaryFact(namedSource, 'Source'), 'ENG 4 · Radio 1863924',
      'Recording source summaries prefer the latest OTA alias and retain the radio ID');
    assert.equal(primaryFact(namedSource, 'Latest OTA name'), 'ENG 4',
      'The explicit latest OTA fact remains available regardless of display preference');
    sourceMode = 'source_alias';
    assert.equal(primaryFact(namedSource, 'Source'), 'Engine 4 · Radio 1863924');
    sourceMode = 'both';
    assert.equal(primaryFact(namedSource, 'Source'), 'Engine 4 · ENG 4 · Radio 1863924');
    assert.equal(primaryFact({ ...namedSource, source_ota_alias: ' engine 4 ' }, 'Source'),
      'Engine 4 · Radio 1863924', 'Recording names deduplicate across case and surrounding spaces');
    sourceMode = 'talker_alias';
    assert.equal(primaryFact({ ...namedSource, source_ota_alias: '' }, 'Source'), 'Engine 4 · Radio 1863924');
    assert.equal(primaryFact({ ...localRadio, source_home_id: 12345 }, 'Source'),
      'Radio 12345 (Working ID 1863924)', 'A local radio retains the permanent and different working numbers');
    const foreignRadio = { ...localRadio, source_home_system_id: 0x4A2 };
    assert.equal(primaryFact({ ...foreignRadio, source_home_system_name: 'Home Network' }, 'Source'),
      'Radio Home Network · 1863924', 'Foreign recording radios use their friendly home system name');
    assert.equal(primaryFact(foreignRadio, 'Source'), 'Radio BEE00.4A2.1863924',
      'An unnamed foreign recording radio must retain its full home address');
    assert.equal(primaryFact({ ...foreignRadio, serving_system_key: null }, 'Source'), 'Radio 1863924',
      'Captured unknown receiving context must suppress a home prefix despite a retained routing key');
    assert.equal(primaryFact({ ...foreignRadio, source_home_id: null }, 'Source'), 'Radio 1863924',
      'An incomplete saved home address must not imply a permanent radio ID');
    const { rememberSystemNames } = await import(labelsUrl);
    rememberSystemNames({ radio_system_key: 'p25:bee00:4a2', system_name: 'Home Network' });
    assert.equal(primaryFact(foreignRadio, 'Source'), 'Radio Home Network · 1863924',
      'Recording labels can reuse home names already returned by an authorized read');
    const directRadio = { ...foreignRadio, call_type: 'DIRECT', talkgroup_id: null, talkgroup_alias: null,
      destination_radio_id: 71, target_home_wacn: 0xBEE00, target_home_system_id: 0x4A2, target_home_id: 12345 };
    assert.equal(primaryFact(directRadio, 'Target'), 'Direct to Radio Home Network · 12345 (Working ID 71)',
      'Direct call destinations follow the same permanent and Working ID display rule');
    assert.equal(primaryFact({ ...directRadio, destination_radio_ota_alias: 'Foreign destination OTA' }, 'Target'),
      'Direct to Foreign destination OTA', 'Direct destinations show their OTA name when no configured Alias exists');
    assert.equal(primaryFact({ ...directRadio, destination_radio_alias: 'Configured destination',
      destination_radio_ota_alias: 'Foreign destination OTA' }, 'Target'), 'Direct to Configured destination',
    'Direct destination configured Aliases retain precedence over OTA names');
    const memberFacts = (members) => {
      sharing.renderDetails(details, { ...richCall, patch_members: members });
      return descendants(details).filter((element) => element.tagName === 'dl').flatMap((list) =>
        list.children.filter((element) => element.tagName === 'dt').map((term) => ({
          name: term.textContent, detail: text(list.children[list.children.indexOf(term) + 1]).trim()
        })));
    };
    const otaMember = { kind: 'radio', id: 401, ota_alias: 'Foreign member OTA',
      home_wacn: 2, home_system_id: 2, home_identity_id: 777, entity_ref: { key: 'member' } };
    const otaMemberFacts = memberFacts([otaMember]);
    assert.equal(otaMemberFacts.find((fact) => fact.name === 'Patch members').detail, 'Foreign member OTA · 00002.002.777 (Working ID 401)',
      'Patch summaries show the OTA name and complete member identity with its observed Working ID');
    assert.equal(otaMemberFacts.find((fact) => fact.name === 'Member 1 alias').detail, 'Foreign member OTA',
      'Patch member details expose the OTA name in the existing alias slot');
    assert.equal(memberFacts([{ ...otaMember, alias: 'Configured member' }])
      .find((fact) => fact.name === 'Member 1 alias').detail, 'Configured member',
    'Patch configured Aliases retain precedence over OTA names');
    sharing.renderDetails(details, directRadio);
    assert.ok(text(details).includes('Source home WACN') && text(details).includes('Target home identity'),
      'Complete recording identifiers remain available in the detail disclosures');
    const transcript = node('div');
    sharing.renderTranscript(transcript, { ...richCall, transcription: { status: 'failed' } });
    assert.ok(!text(transcript).includes('Retry transcription'), 'Non-administrators cannot retry transcription');
    const admin = make(async () => ({ status: 'pending' }), { isPrimaryAdmin: () => true }).playback;
    admin.renderTranscript(transcript, { ...richCall, transcription: { status: 'failed' } });
    assert.ok(text(transcript).includes('Retry transcription'));
    assert.doesNotMatch(source, /node\('section', 'recordings-player'\)/, 'Recordings must not mount a competing dock');
  } finally {
    global.Audio = originalAudio;
  }
}

main().catch((error) => {
  console.error(String(error.stack || error).replace(/data:text\/javascript;base64,[A-Za-z0-9+/=]+/g, 'recordings.js'));
  process.exitCode = 1;
});
