# Web API v1

This reference is for people connecting scripts, dashboards, or other tools to VCE. It explains the resources,
identifiers, access rules, and response limits used by the web interface. For listening and receiver setup, start
with the [documentation guide](README.md) or [browser listening guide](browser-listening-and-scan-lists.md).

> **Release scope:** This document describes the current `main` and Nightly interface. Numbered Alpha builds may omit
> newer endpoints or website features; use the documentation shipped with the installed Alpha.

All supported web API routes begin with `/api/v1`. Earlier unversioned read, export, live, and call-audio paths are
not registered.

## JSON contract

Successful object responses use:

```json
{"data": {}}
```

Collections put rows in `data` and bounded paging information in `meta`:

```json
{"data": [], "meta": {"limit": 100, "offset": 0, "total_count": 0, "has_more": false}}
```

Compound resources name each result set inside `data`. For example, a channel frequency-band response uses
`home_bands`, while patch groups use `groups`, `talkgroups`, and `radios`.

Errors have one shape:

```json
{"error": {"code": "invalid_parameter", "message": "limit must be between 1 and 500", "status": 400, "field": "limit"}}
```

Field names and query parameters are `snake_case`. Unknown parameters, malformed UTF-8, unsupported
sort fields, ambiguous identifiers, and invalid booleans are rejected. Repeated parameters are rejected except where
a resource explicitly accepts them, such as `scan_list_id` on the browser call feed. Path segments are decoded once.
A literal `+` remains a plus, and encoded separators are rejected.

Responses include `X-Sdrtrunk-Web-Revision` when the listener serves a versioned web client. The browser uses this
header on its existing API requests to detect a deployed update, including responses that require authentication.
API clients can ignore it; it does not version the API or its data.

## Identity model

The API has two top-level radio resources:

- A **radio system** groups trunked P25, DMR, or NXDN activity. Its public identifier is the opaque
  `radio_system_key`. It is stable within this receiver profile, not a worldwide identifier. Clients must not parse
  it, build one from labels, or compare keys from separate installations as if they shared a global namespace.
- A **channel** is one saved receiver configuration, whether trunked or conventional. Its public identifier is the
  saved channel's canonical lowercase UUID in `configuration_id`.

Trunked talkgroup, patch-group, and radio identities use an opaque `identity_key` inside one radio system, so their
detail paths include both it and `radio_system_key`. The numeric native and observed-local IDs are display facts, not
selectors. Conventional group and radio observations belong to one saved channel and are exposed
only under `/channels/{configuration_id}`. The same number on another system or channel is a different identity. A
channel's user-facing name, configured site label, Alias List, and frequency are properties of that channel; they are
not radio-system identity.

Canonical P25 subscriber rows expose a permanent `canonical_identity` object containing `wacn`, `system_id`, and
`subscriber_id`. `observed_working_id` is present only when the decoder explicitly observed a temporary Working ID,
including the valid case where it numerically equals the permanent Subscriber ID. A missing Working ID must not be
inferred from the permanent identity or from an ordinary local radio number.

Cross-channel grouping is deliberately limited to identities the decoder can prove: P25 uses WACN plus System ID;
standard DMR Tier III uses model (`tiny`, `small`, `large`, or `huge`) plus Network ID; and NXDN Type-C uses location
category (`global`, `regional`, or `local`) plus System ID. Capacity Plus, Connect Plus, Capacity Max, Hytera Tier III,
unknown DMR variants, incomplete DMR/NXDN observations, and NXDN Type-D remain scoped to one saved channel. A timeslot
is channel/resource context, never radio-system identity. Clients must continue treating every `radio_system_key` as
opaque even when these native facts are also displayed.

Resources can include an explicit `entity_ref` for browser navigation:

```json
{"kind": "channel", "key": "00000000-0000-0000-0000-000000000072"}
```

```json
{"kind": "talkgroup", "radio_system_key": "p25:bee00:49f", "identity_key": "v1-g-bee00-49f-56735"}
```

Valid kinds are `radio_system`, `channel`, `talkgroup`, `patch_group`, and `radio`. Consumers should use `kind`
instead of guessing a resource type from whichever fields happen to be present.

## Read resources

| Resource | Purpose |
| --- | --- |
| `GET /api/v1/status` | Server, database, logging, and live-stream status. |
| `GET /api/v1/me/preferences` | The signed-in user's bounded browser preference document and revision. |
| `GET /api/v1/dashboard` | Bounded call and source activity, top identities, and the last-seen time. |
| `GET /api/v1/dashboard/main` | Shared current signal quality and configured system/channel cards for Main. Includes names, aliases, navigation references and confirmed display frequencies; omits history, rankings and export-only fields. |
| `GET /api/v1/quality` | Current quality across a bounded channel page. Global requests cannot include history. |
| `GET /api/v1/identities` | Bounded directory of recently active talkgroups, patch groups, and radios. |
| `GET /api/v1/alias-lists` | Paged Alias List catalog. |
| `GET /api/v1/alias-lists/{id}/observed-group-identities` | Paged talkgroup/patch-group discovery, or received AM/NBFM assigned numbers, for one Alias List. |
| `GET /api/v1/aliases` | Paged Alias catalog and bounded activity metrics. |
| `GET /api/v1/aliases/{id}` | One Alias and its bounded activity breakdown. |
| `GET /api/v1/scan-lists` | Published Scan Lists available to the signed-in browser listener. |
| `GET /api/v1/radio-systems` | Paged radio systems. Use the system's channels resource for its saved channels. |
| `GET /api/v1/radio-systems/{radio_system_key}` | One radio system and its summary. |
| `GET /api/v1/radio-systems/{radio_system_key}/channels` | Paged saved channels assigned to the radio system. |
| `GET /api/v1/radio-systems/{radio_system_key}/group-identities` | Paged talkgroups and patch groups. |
| `GET /api/v1/radio-systems/{radio_system_key}/group-identities/{identity_key}` | One group identity. |
| `GET /api/v1/radio-systems/{radio_system_key}/group-identities/{identity_key}/activity` | Bounded activity history for one group identity. |
| `GET /api/v1/radio-systems/{radio_system_key}/radios` | Paged radio identities. |
| `GET /api/v1/radio-systems/{radio_system_key}/radios/{identity_key}` | One radio identity. |
| `GET /api/v1/radio-systems/{radio_system_key}/talker-aliases` | Paged latest over-the-air talker aliases. |
| `GET /api/v1/radio-systems/{radio_system_key}/relationships` | Paged radio-to-group or group-to-radio relationships. |
| `GET /api/v1/radio-systems/{radio_system_key}/issi` | P25 ISSI summary for one radio system. |
| `GET /api/v1/radio-systems/{radio_system_key}/issi/current-state` | Current receiver learning state, snapshot age, source count, and confirmation time. |
| `GET /api/v1/radio-systems/{radio_system_key}/issi/current-assignments` | Paged current confirmed working-ID assignments, with permanent identities, friendly names, and observation sources. |
| `GET /api/v1/radio-systems/{radio_system_key}/issi/recent-changes` | Bounded process-local assignment changes, including clears, expiration, and receiving gaps. |
| `GET /api/v1/radio-systems/{radio_system_key}/issi/subscribers` | Paged canonical P25 subscriber identities and best-effort Working-ID observation history. |
| `GET /api/v1/radio-systems/{radio_system_key}/issi/foreign-systems` | Paged foreign WACN/System pairs discovered from canonical subscriber/call evidence or advertised band plans. |
| `GET /api/v1/radio-systems/{radio_system_key}/issi/frequency-bands` | Paged ISSI-advertised foreign-system band plans, with saved-channel provenance. |
| `GET /api/v1/channels` | Paged saved trunked and conventional channels. |
| `GET /api/v1/channels/{configuration_id}` | One saved channel and its summary. |
| `GET /api/v1/channels/{configuration_id}/frequencies` | Paged learned or configured frequencies for a trunked channel. |
| `GET /api/v1/channels/{configuration_id}/group-identities` | Paged group identities from channel-owned observations. Trunked channels also accept a time range. Shared native DMR/NXDN systems return an empty channel collection; use the radio-system resource for their system-wide identities. |
| `GET /api/v1/channels/{configuration_id}/radios` | Paged radio identities from channel-owned observations. Shared native DMR/NXDN systems return an empty channel collection; use the radio-system resource for their system-wide identities. |
| `GET /api/v1/channels/{configuration_id}/quality` | Current and bounded historical control-channel quality. |
| `GET /api/v1/channels/{configuration_id}/frequency-bands` | Effective P25 home band plan for that saved channel. |
| `GET /api/v1/channels/{configuration_id}/neighbors` | Paged RF-site neighbors learned by that channel. |
| `GET /api/v1/channels/{configuration_id}/patch-groups` | Bounded P25 patch groups and members learned by that channel. |
| `GET /api/v1/activity` | Cursor-paged detailed activity. |
| `GET /api/v1/activity/live/seed` | Shared complete current P25 affiliations. |
| `GET /api/v1/activity/actions` | Activity action totals for a selected time range. Dashboard access is required. |
| `GET /api/v1/activity/radios` | Paged source-radio counts for an activity category and time range. Radio access is required. |
| `GET /api/v1/calls/feed` | Live-edge, cursor-based completed-call announcements for selected Scan Lists. |
| `GET /api/v1/calls/{id}/audio` | WAV audio for one call still in the shared bounded ring. |
| `GET /api/v1/recordings/status` | Recording mode, catalog availability, and whether indexed recordings exist. |
| `GET /api/v1/recordings/calls` | Cursor-paged Managed Recordings search. |
| `GET /api/v1/recordings/calls/{id}` | One indexed recording, its current labels, and transcription status or stored text. |
| `GET /api/v1/recordings/calls/{id}/audio` | Audio for one indexed Managed Recording. |
| `GET /api/v1/listen/map` | Bounded receiver-observed locations and ten-point track histories. |
| `GET /api/v1/listen/map/icons/{slug}` | One allowlisted bundled map icon. |
| `GET /api/v1/diagnostics/tuners` | Passive tuner diagnostic targets. Administrator access is required. |
| `GET /api/v1/receiver-health` | Bounded receiver-health snapshot. Administrator access is required. |

The administrator health snapshot's `computer` object and support reports share hardware facts. `cpu_model`
identifies the processor; `installed_memory_bytes` is reported physical memory capacity, `system_memory_bytes`
is total RAM usable by the OS, and `jvm_memory_limit_bytes` is VCE's separate heap ceiling. Installed capacity
can be unavailable when the OS does not expose memory modules without extra permissions.
`storage_device_model`, `storage_device_type` and `storage_filesystem` describe the volume backing the paired
configuration and Activity databases. Media type is reported as SSD, HDD, Removable, Virtual, Mixed, or
Unavailable; unsupported or unresolved device mappings are not guessed. Serial numbers and filesystem paths
are excluded. `hardware_detection_status` is `available`, `partial`, `timed_out`, or `unavailable`.
Hardware discovery is cached during normal polling. Preparing a support report refreshes discovery with a
ten-second deadline and retains independently successful earlier fields if a recheck fails. Unavailable facts
use the string `Unavailable`; memory values, when available, are integer bytes.

Common statistics collection parameters are `limit`, `offset`, `q`, `sort`, and `direction`. `limit` defaults to 100
and must be between 1 and 500; `offset` must be between 0 and 100,000. Detailed activity uses the positive `before_id` cursor.
Every database materializer also has a 20,000-row emergency ceiling. Normal endpoint and export limits are lower.

### Radio-system directory

The complete channel collection is always available at
`/api/v1/radio-systems/{radio_system_key}/channels`. Radio-system responses report every distinct Alias List assigned
to their channels. A radio system never selects one arbitrary Alias List as its owner. A system-level identity Alias
is returned only when every applicable channel Alias List resolves to the same effective Alias; a conflict leaves the
Alias blank. Channel resources resolve Aliases through that exact channel's `alias_list_id`.

P25 radio systems also advertise an `issi` capability. The ISSI overview and its `subscribers`, `foreign-systems`,
and `frequency-bands` collections are radio-system resources. Foreign-system and band-plan rows retain the saved
channel that supplied each observation, but clients browse them through the radio system's ISSI paths instead of
mixing them into channel neighbors or the channel's home band plan.
An ISSI subscriber learned from mapping evidence can appear before the activity directory has a detail row; that
subscriber omits `entity_ref` until a navigable radio detail exists. Working-ID history is not current decoder state:
the live mapping is process-local and is relearned from new signaling after every app start.

The browser opens **System → ISSI → Current Assignments** by default. Assignments belong to the serving WACN and
System ID; the displayed channel, RFSS, and site identify where the evidence was heard. They do not prove a radio's
present location or that it is transmitting. **History** retains best-effort observations and never repopulates the
receiver's current mapping. **Recent Changes** is a bounded list for this receiver process, not a permanent audit.

The current collections accept `q`, `configuration_id`, `roaming_only`, `home_wacn`, `home_system_id`, `subscriber_id`,
`sort`, `direction`, `limit`, and `offset`. Identity filters use decimal values and an exact home-system tuple.
Search includes friendly system, channel, and Alias names before pagination. A source filter selects the channel
that supplied the evidence. History subscribers also accept `configuration_id`. Band plans accept `q`,
`configuration_id`, `sort`, and `direction`; foreign-system totals accept `q`, `sort`, and `direction` for their
system-wide aggregation. Current assignment sorts are
`canonical_identity`, `working_id`, `confirmed_at`, `expires_at`, `evidence`, and `alias`; recent-change sorts are
`canonical_identity`, `working_id`, `changed_at`, `change`, and `alias`.

Receiver-wide and system-wide invalidation notices remain visible when other Recent Changes filters are applied.
They carry `invalidation_scope` and no subscriber tuple. They describe all mappings affected by that notice.

`snapshot_at_ms` is the time of the shared background sample; `confirmed_at_ms` is the time of actual accepted
registration or affiliation evidence. `snapshot_stale` explicitly marks an unavailable or old sample. Current state
is `learning`, `current`, `needs_confirmation`, or `stopped` (no current observation for this system). A stale view
reports zero current assignments and separately counts `retained_assignment_count` for the displayed prior sample.
Current assignment and Recent Changes pages include `meta.current_state` from the same receiver snapshot as their
rows. Clients can use that state directly without combining it with a separately fetched snapshot.
A complete receiving gap invalidates that serving
system's assignments; another continuously observed source for the same system can preserve them. A source with
no valid control observations for 60 seconds is treated as a receiving gap, independently of the protocol's WUID
lease. Fresh signaling must confirm identities again. Friendly names are display labels; exact system and radio
keys remain the selectors.

The browser's **Radio Directory** uses the saved channel collection so trunked and conventional channels appear in
one read-only view with their current running or stopped status. `GET /api/v1/identities` supplies its companion
**Identities** page. It accepts `range`, `limit`, and `offset`, reuses the existing compact activity summaries and
Alias resolution, and reports `candidate_limit_reached` when the selected range is too broad for an exhaustive view.
It does not create a separate identity or activity store.

### Channels and protocol features

The channel directory accepts `type` and `protocol` filters and reports a `channel_kind` of `trunked` or
`conventional`. Protocol-specific child resources are advertised in the channel's `capabilities`; unsupported
features are false or absent. There is no separate conventional information architecture.

AM and NBFM use the channel as the primary user-facing identity. Their configured numeric destination can still be
returned as target metadata because it participates in Alias and Scan List routing, but it must not be presented as
the identity controlled by Hold or Avoid. Conventional P25, DMR, and NXDN can expose real group identities. DMR rows
also preserve timeslot context.

Channel group and radio collections accept `q`, `sort`, `direction`, `limit`, and `offset`; search includes the
numeric ID and the Alias assigned by that exact channel's Alias List. Trunked group collections additionally accept
`range=1h|6h|24h|7d|30d`. Conventional group collections use their stored summaries and reject `range` instead of
silently ignoring it. P25 has channel-owned site call buckets. Incomplete DMR/NXDN systems that remain scoped to one
saved channel also have channel-owned totals because their fallback radio-system key belongs only to that channel.
Once DMR or NXDN has a native identity shared by multiple saved channels, its compact identity buckets are
system-wide: channel group/radio collections are empty and `capabilities.group_identities` is false rather than
relabeling those system totals as observations from one channel.

P25 channel details can include `p25_decoder_mode` (`C4FM` or `CQPSK`), NAC, RFSS, and RF site facts when known.
DMR channel details can include tier/model, color code, LCN, and timeslot facts. NXDN channel details can include
Type-C/Type-D address-domain, RAN, channel number, and location-category facts. These are facts about observations on
the saved channel, not alternate channel identifiers. Canonical DMR model/Network ID and NXDN location category/System
ID come from the assigned `radio_system`, so those stable system fields remain present even when no optional site
snapshot exists.

P25 uses its native WACN and System ID to join the same radio system across saved channels. Standard DMR Tier III joins
channels only after both its model and Network ID are known. NXDN Type-C joins channels only after both its location
category and System ID are known. The unsupported and incomplete cases listed in the identity model remain
saved-channel-scoped.

Quality history accepts `range`, `points`, and `include_history`. `points` must be between 60 and 360. Historical
points require a channel-specific request.

### Activity and affiliations

`GET /api/v1/activity/actions` accepts `range=1h|6h|24h|7d|30d`. Its metadata includes `range`, `from_ms`, `to_ms`,
and `total_observation_count`. The response omits `CONTINUE`. Totals use compact hourly buckets and share a prepared
response for up to two seconds per range.

`GET /api/v1/activity/radios` accepts `range`, required `action`, and normal `limit`/`offset` paging. It groups every
retained matching event before paging; rows remain separate by trunked system/subscriber or conventional channel/radio.
Summary buckets supply `action_observation_count`; retained detail supplies `retained_observation_count`,
`identified_observation_count`, `unknown_source_observation_count` and `total_count`. Summary totals can exceed retained
detail after pruning, and all metadata remains available on an empty page. Matching concurrent requests share the
prepared response for up to two seconds. `CALL`, `CONTINUE` and `TONE` are excluded from this signaling breakdown.

`GET /api/v1/activity` retains its newest-first `before_id` paging contract. It also supports a history-consumer mode
with comma-separated canonical `actions`, `after_id`, and optional `watermark_id`. Forward mode orders rows by
ascending insertion ID and returns `next_after_id`, `watermark_id`, and `has_more`. The first request uses
`after_id=0` and omits `watermark_id`; follow-on pages send the returned watermark so concurrent inserts cannot enter
that snapshot. On its final page, `next_after_id` advances to the watermark. A later poll starts from that cursor and
omits the old watermark. Forward pages include `reset_required`. It is normally false; true means the supplied cursor
is newer than the current Activity store, such as after a database replacement, and the consumer must discard that
cursor and rebuild its selected history window. Filtered and forward reads require `radio_system_key` or
`configuration_id`. `action` and `actions` are mutually exclusive. This mode reads the existing retained Activity table.
Forward paging pins insertion IDs; it does not detect later changes to an existing event. The P25 Visualizer uses
`projection=p25_visualizer` for compact, global P25 trunked history with action/time filters before paging. This
projection supports forward cursors without an owner filter. Its current affiliations and live appends are described below.

Activity rows expose `encryption_state` as `clear`, `encrypted`, or `unknown`, replacing the former Activity
`encrypted` boolean. `encryption=all|clear|encrypted|unknown` filters that exact state before pagination. Clear
requires explicit clear evidence; missing encryption confirmation is unknown. Encrypted signaling can establish
encrypted status without identifying the algorithm or key; those optional details are reported independently.
Recorded event subtypes retain their original message meaning. Other resources keep their existing encryption fields.

P25 denial rows include optional `denial_reason_code` (the received integer, 0–255),
`denial_reason_vendor_specific` (a boolean selecting the Motorola-specific reason lookup when true), and
`denial_reason_display` (a readable description resolved from those facts). The numeric reason is preserved even
for reserved or user/system-defined values. Earlier rows and events without decoded denial information have null
reason fields. The existing `DENIAL` action and event subtype retain their filtering meanings.

Owner-scoped Activity reads also accept `has_tones=true`, independently of `action` and `event_type`.
The tone filter applies before cursor paging. A call containing tones keeps its original classification, such as
`CALL` / `CALL_GROUP`, and includes an optional `paging_tone_summary` with ordered frequencies or DTMF symbols,
durations, known offsets, source, and method. Historical standalone `TONE` rows remain readable. CTCSS receive
squelch does not produce tone summaries or Activity entries.

Radio-system radio and relationship pages accept `affiliated=true|false` and optional `configuration_id`. Both
filters are applied before paging. A relationship request must include `radio_identity_key` or
`group_identity_key`. The opaque key includes whether a group is a talkgroup or patch group; clients must not parse
or construct it. Patch groups are never current affiliations.

Authoritative channel-local registration or affiliation evidence is returned in a nullable `presence` object. Its
owner is the saved channel, identified by `configuration_id`; it can also include RF protocol facts such as RFSS and
Site ID. Calls, grants, aliases, and generic last-seen traffic do not create authoritative presence.

## Protocol presentation

Persisted resource protocols are lowercase: `am`, `p25`, `dmr`, `nxdn`, or `nbfm`. Live records can also use other
decoder-specific protocol labels. Database integer codes and internal surrogate row IDs are not part of the API.

- Radio-system summary counts distinguish group identities, ordinary talkgroups, and patch groups.
- DMR and NXDN variants use names such as `tier_iii`, `capacity_plus`, `type_c`, and `type_d`. DMR model and Network
  ID, or NXDN location category and System ID, can describe a proven native radio system without becoming a key that
  clients construct.
- NXDN Type-D identities keep their decimal value and can add a formatted display value.
- `capabilities` is the authoritative feature list. Do not infer support from protocol alone.

## Exports

CSV exports use `GET /api/v1/exports/{dataset}.csv`. Supported datasets are:

- `aliases`
- `alias-list`
- `signal-health`
- `radio-system-group-identities`
- `radio-system-radios`
- `radio-system-talker-aliases`
- `channels`
- `channel-frequencies`
- `channel-group-identities`
- `channel-radios`
- `channel-neighbors`
- `channel-quality`

One export runs at a time. General reporting exports stop at 10,000 rows or 16 MiB. The importable `alias-list.csv`
export instead requires a positive `list` and `scope=all` or `scope=filtered`. The filtered scope accepts the Alias
catalog filters, applies them to the complete result, and has no row limit. Importable alias rows are always written
in ascending durable alias-ID order, independent of the table's presentation sort. The export is prepared in bounded
database batches and downloaded from a validated temporary spool. Radio-system exports use
`radio_system_key`; channel exports use `configuration_id`. Radio-system radio exports also accept `affiliated` and
`configuration_id`. Talker-alias exports contain only radios with a nonblank over-the-air alias. Alias catalog reads
and `aliases.csv` require administrator Alias access.

For `channel-radios.csv`, canonical P25 subscriber rows leave the ambiguous legacy `observed_local_id` column blank;
only `observed_working_id` represents an explicitly observed Working ID. Ordinary P25 radio rows retain their local
number in `observed_local_id` and leave `observed_working_id` blank.

## Live data

Pages share one multiplexed connection per browser document:

- `GET /api/v1/live/multiplex?client_id={uuid}` opens the framed stream.
- `POST /api/v1/live/multiplex/control` replaces that client's subscriptions using a monotonically increasing
  `revision` and a `subscriptions` object.

Subscription names are `channel_activity`, `decode_events`, `decode_messages`, `channel_diagnostics`,
`tuner_diagnostics`, `frequency_audio`, and `p25_activity`. Their numeric topic IDs are respectively 1 through 7; topic 0 is
transport control. Parameters use `snake_case`. Channel-owned subscriptions use `configuration_id`.
`decode_messages` also requires positive `frequency_hz`; `timeslot` is supported by decoder events and channel
diagnostics, not decoder messages. `channel_activity` accepts an empty parameter object, an optional
`subscription_id`, and `markers: true` for compact tuner-marker rows.

`p25_activity` requires Radio activity access and a UUID `subscription_id`. Register it before requesting the
native baseline or the first history page. Its `source_change` boundary includes `subscription_id`, opaque
`source_epoch`, native `sequence`, published history `watermark_id`, `history_generation`, `server_time_ms`,
`traffic_grant_age_out_milliseconds`, `collection_enabled`, and `available`. The shared history cursor is initialized before this boundary is sent. A service restart or
detected database replacement changes the epoch. Replace a saved database with the receiver stopped, then restart
it afterward. Use the fresh boundary time for clock alignment.

`GET /api/v1/activity/live/seed` requires an active `p25_activity` subscription. Optional `refresh=true` requests an
explicit user Refresh; ordinary startup and reconnect omit it. The `data` object contains `source_epoch`, `sequence`,
`affiliations`, `available`, `captured_at_ms`, `traffic_grant_age_out_milliseconds`, and `collection_enabled`.
The receiver prepares one plain/gzip response shared by viewers. `captured_at_ms` describes that snapshot, not a clock sample.

`affiliations` contains all authoritative current P25 associations, keyed by `(radio_system_key, radio_identity_key)`.
Each row includes `talkgroup_identity_key`, `configuration_id`, `confirmed_at_ms`, identity facts, and available
Alias/system names. Associations remain present independently of the saved-history window or detailed Activity
collection. Explicit logout, retention, corrections, and site clears update this map. Absence from a complete map
must not be replaced with an older saved JOIN observation.

Topic 7 `p25_state_delta` contains `source_epoch`, `base_sequence`, `sequence`, `affiliations`, `removed_radio_keys`,
`available`, `collection_enabled`, `traffic_grant_age_out_milliseconds`, `part`, and `parts`. Native upserts fully
replace rows by their composite key; removed keys contain `radio_system_key` and `radio_identity_key`. Parts are
zero-based transport chunks: apply the complete batch only when its base matches the last complete native sequence.
Buffer native deltas during seed loading, replace the native map, discard revisions at or below the seed sequence,
and apply contiguous newer batches. The server installs the shared seed before broadcasting its delta. There is
no total-row, system-count, or P25 dataset-byte cutoff.

Saved history uses the ordinary action/time-filtered forward Activity pages at one fixed watermark. Fold each page
into the graph and discard the raw page; continue until `has_more:false`. Meanwhile `activity_append` carries
`source_epoch`, `history_generation`, `after_id`, `rows`, `next_after_id`, and `watermark_id` independently of the
native sequence. Each append covers the verified cursor span `(after_id, next_after_id]`, including empty filtered
progress. Split frames chain their spans. Apply rows above the initial history watermark; a forward gap requires
cursor catchup before later appends are applied. New routine traffic does not remove older history.
`activity_reset` contains `source_epoch`, `watermark_id`, and the processed `history_generation` after committed
maintenance. A changed generation, including on reconnect or resync, reloads the selected historical scope while
preserving the native map. Same-generation reconnects use cursor catchup. Forward paging does not report
in-place changes to existing event IDs.

One shared reader polls the committed history edge and current affiliations while viewers are connected. It drains
new history in pages and enriches native changes once, away from receiver processing. Native updates continue when
Activity collection is off. A first native-read failure returns 503; a later failure retains the previous complete map
and publishes `available:false`. Recover native gaps through a full native seed and history gaps through its cursor
or a selected-scope reload. A source-epoch change resets both. Closing the view releases shared read demand.

The framed envelope is version 2. Metadata topics use bounded FIFOs; dense diagnostic topics use replaceable
latest-value slots. Slow clients can lose stale diagnostic frames or be disconnected, but never apply backpressure to
receiver processing. Decoder events and messages are live-only and do not preload history. Known bounded loss emits
`live_gap` and resumes at the live edge.

For stateful `channel_activity`, loss in the receiver-to-model ingress, subscriber queue, or transport queue emits
`live_gap` followed by a fresh authoritative `snapshot`. Active rows in that first post-gap snapshot restore current
presentation conservatively without proving uninterrupted continuity or replaying a key-up: a dropped burst boundary
can make an apparently active transmission uncertain.

Channel activity is published as one shared batch at most every 200 ms. An initial `snapshot` contains `revision`
and `tables`; its revision is a published batch boundary. Subsequent `activity_batch` events contain:

```json
{"base_revision":10,"revision":14,"changes":[{"operation":"upsert","table_id":"channel-id","replace":false,"rows":[{"key":"row-key"}]}]}
```

Each batch has one global revision pair. Apply it only when `base_revision` matches the current snapshot or batch
revision and `revision` is greater. Validate every change before committing the batch, then advance the revision
once. Revisions may skip values when receiver updates are coalesced. On a mismatch, obtain an authoritative
snapshot; do not apply a partial batch.

An `upsert` change has `table_id` and `replace`. With `replace: false`, optional `rows` fully replace changed rows
by `key`; optional `removed_row_keys` remove rows, and optional `row_order` specifies the complete resulting order.
Optional `table` replaces table metadata and never contains `rows`. With `replace: true`, `table` contains full
metadata, `rows` contains the complete row baseline, and `row_order` lists every row key. This establishes first
coverage and replaces a truncated baseline. A `remove` change has `table_id` and `replace: false` and removes the
table. The same contract serves full Live tables and compact tuner markers. `activity_resync` supplies an
authoritative `snapshot` at a published boundary after bounded loss. Old single-table activity event types and
the `delta` subscription parameter are not supported.

Channel-activity snapshots include `configuration_id`, protocol-neutral system/site/channel display labels, explicit
navigation references, protocol facts, a proven `radio_system_key` when available, and structured P25 WACN, System,
RFSS, Site, and NAC observation context when decoded. Target metadata remains available for Alias and routing
consumers. The browser uses the saved channel as the primary identity for analog AM/NBFM presentation and actions.

When decoded-audio handoff has observed a physical call leg, its channel-activity row also contains `call_leg_id`,
`tx_state`, `tx_observed_at_ms`, `tx_start_ms`, `tx_last_observed_at_ms`, `tx_end_certain`,
`tx_burst_generation`, and `tx_burst_started_at_ms`. The row-owned burst fields identify a key-up within the stable
physical call leg so snapshot consumers can reject replayed activity while still recognizing a later burst on that
leg. `CALL_CREATED` is `pending`; a decoded `BURST_STARTED` or sampled `AUDIO_FRAME` is `active`; `BURST_ENDED` or a
terminal `CALL_COMPLETED` is `ended` with a certain end. Linked audio-file chunk rollover retains the same physical leg
and does not end it. A grant or active row alone never sets `tx_state=active`. If a pending/active row becomes idle or
expires without an observed audio end, it becomes `uncertain`; row aging is not presented as an over-the-air end.
When a digital row has a supported source or target identity but no catalog-proven `source_entity_ref` or
`target_entity_ref`, it carries a stable `source_identity_key` or `target_identity_key` in the same channel-scoped
`v1-local-*` form. The original `source_id`/`target_id` remains available for later canonical reconciliation.

## Browser calls and audio

`GET /api/v1/calls/feed` repeats `scan_list_id` to select up to 16 published Scan Lists. Omitting IDs selects the
published default. The optional `cursor` is a non-negative decimal string. A request without a cursor starts at the
current live edge. A request with the returned cursor waits for up to five seconds and returns at most 64 matching
calls. A cursor outside the retained range returns `reset: true`; clients must still process any calls in that
response.

Completed calls include `configuration_id`, optional `radio_system_key`, `entity_ref`, identifiers, Aliases, channel
display context, protocol facts, encryption state, `scan_list_ids`, `playback_target`, and `audio_url`.
`playback_target.kind` declares what Hold and Avoid control:

- `channel` for AM, NBFM, and other channel-scoped calls;
- `channel_timeslot` when a conventional timeslot must remain separate;
- a radio-system group target for trunked talkgroup playback.

Channel and channel-timeslot targets use the saved channel label. This keeps action wording independent from a
configured analog routing number while preserving that number elsewhere in the call metadata.
For trunked DMR, a timeslot identifies the resource carrying the call; it does not split the radio system or its
talkgroup Hold/Avoid target.

Audio is fetched from `/api/v1/calls/{id}/audio`. While a feed is active, one shared ring holds at most 512 calls or
128 MiB. Entries expire after 30 minutes and one WAV cannot exceed 16 MiB. At most 16 feed requests and 16 audio
responses are active at once. These are safety bounds, not a replay-history guarantee.

## Managed Recordings

Managed Recordings use a separate saved catalog. Its recording IDs and `/api/v1/recordings/calls/{id}/audio` URLs
belong to that catalog; the browser call feed above uses its own temporary ring and IDs. The `recordings` capability controls
catalog search, status, detail, and playback, according to the administrator's access policy.

`GET /api/v1/recordings/status` reports the selected mode and catalog availability even when the catalog is
unavailable. Search, detail, and audio requests require an available catalog. Classic recording files are not
automatically indexed by these resources.

`GET /api/v1/recordings/calls` returns a `data` object containing `calls` and an optional `next_cursor`. Pass that
cursor as `cursor` with the same filters to continue. The search returns at most 100 rows per page and uses
`sort=asc|desc`, rather than the statistics catalog's separate `sort` field and `direction`. Filters include
`from_ms`, `to_ms`, `system_key`, `channel_id`, `talkgroup_id`, `radio_id`, `protocol`, `q`, and `transcript`.
Without a time range, it searches the previous 24 hours. Labels are resolved from current Alias configuration;
`transcript` searches stored transcript text.

Browse status, searches and filter suggestions may share an identical prepared response for up to two seconds.
Exact submitted time bounds, filters and cursors remain part of the request identity. Replacement catalogs use a
separate cache, and successful recording administration updates invalidate browse responses immediately.
Concurrent distinct requests wait for the existing bounded metadata-read capacity; a prolonged busy read returns
`503 browse_busy` so the caller can retry. Audio responses and recording production do not use this browse cache.

`GET /api/v1/recordings/calls/{id}` includes a `transcription` object. Its displayed status can be `pending`,
`complete`, `failed`, `disabled`, or `too_short`; stored text is present when transcription has completed. Browsing
access does not grant recording deletion, settings changes, maintenance, or transcription retries. Those actions
require the primary administrator through `/api/v1/admin/recordings`.

## Authentication and administration

Authentication uses `GET /api/v1/auth/session`, `POST /api/v1/auth/login`, and `POST /api/v1/auth/logout`. Signed-in
users own one complete preference document at `GET, PUT /api/v1/me/preferences`. Mutations require the session CSRF
token and the capability assigned to the resource.

Authenticated browser sessions have no idle timeout or absolute time limit, so session responses do not include an
expiration timestamp. Sessions exist only in receiver memory and end when the user signs out, signs in again and a
replacement session is delivered, the account password changes, the account is deleted, the primary
administrator password is reset, the web server is disabled, or the session service shuts down. A receiver restart
therefore ends every session.

Session storage is bounded to 256 sessions with no per-account limit, and two slots are reserved for the primary
administrator. When a successful sign-in reaches an ordinary-user or global limit, the presented current session is
reused when it already belongs to that account. Otherwise, the least-recently-used eligible session is replaced.
Replacement prefers a session from the same account, then a non-primary session when ordinary-user capacity is full,
and finally a globally eligible session when the receiver-wide limit is full. The two administrator reservations are
preserved even when capacity replacement is necessary.

Central administration uses:

- `GET, POST /api/v1/admin/users`
- `PUT, DELETE /api/v1/admin/users/{username}`
- `GET, PUT /api/v1/admin/access`
- `GET, PUT /api/v1/admin/receiver-settings`
- `GET, PUT /api/v1/admin/p25-bandplan-overrides`

The fixed primary account is the only administrator account. Managed accounts always have `user` access. Creating a
managed account accepts `username` and `password`; updating one accepts only `password`.

The receiver-wide settings document currently contains only the Live traffic-row idle-delay value. That value changes
how long completed traffic remains visible in the Live presentation; it does not keep a radio call, tuner, or traffic
channel active. P25 band plan override
profiles are selected for a saved channel by `configuration_id`; their matching RF facts remain WACN, System ID, and
optional RFSS/Site ID.

Session `capabilities` is an object of booleans. The administrator access resource returns a `capabilities` array;
each entry has `id`, `display_name`, `required_tier`, `default_tier`, and `configurable`.

The `web-access` capability, displayed as **Entire web interface**, is the global minimum checked before feature
capabilities. The `radio` capability, displayed as **Radio systems and channels**, controls both radio-system and
channel pages and APIs. Setting `web-access` to `user` or `admin` protects all receiver pages, APIs, live transports,
audio, diagnostics, and exports. The static shell and `/api/v1/auth/*` remain reachable so a user can sign in.

Wire enum values are explicit and case-sensitive:

- Access tiers are `public`, `user`, and `admin`.
- Alias List families are `p25`, `dmr`, `nxdn`, and `nbfm`.
- Alias matcher types are `talkgroup`, `talkgroup_range`, `p25_subscriber_identity`, `radio`, `radio_range`,
  `user_status`, `unit_status`, `tone_sequence`, `dcs`, and `esn`. A `p25_subscriber_identity` matcher contains numeric
  `home_wacn`, `home_system_id`, and `subscriber_id` fields. The browser presents WACN and System ID in hexadecimal and
  Subscriber ID in decimal; a temporary working ID is not part of that matcher.
- Alias matcher protocols are `am`, `p25`, `dmr`, `nxdn`, `nbfm`, `fleetsync`, and `mdc1200`.

RadioReference account setup, directory browsing, and imports are web-first under
`/api/v1/admin/radioreference`. Directory reads include countries, states, counties, browse results, trunked-system
details and sites, talkgroups, and conventional categories and frequencies. Channel and talkgroup mutations use a
two-step contract:

- `POST /api/v1/admin/radioreference/imports/site/preview`
- `POST /api/v1/admin/radioreference/imports/conventional/preview`
- `POST /api/v1/admin/radioreference/imports/talkgroups/preview`
- `POST /api/v1/admin/radioreference/imports/{preview_id}/apply`

Apply consumes the exact server-held preview. Site imports create one channel with the chosen control, alternate,
selected, or complete frequency set. Conventional imports create one channel at a time and accept an optional
`alias_list_id`; when omitted, the compatible default Alias List is used. A matching saved channel is refreshed only
when system, site, channel name, and protocol all match; only its RadioReference source frequencies are replaced,
while decoder and local recording settings remain unchanged. Talkgroup updates replace RadioReference-owned name,
description, and group fields while preserving local Alias behavior.

For a listener-facing explanation of browser playback, see
[How Browser Listening and Scan Lists Work](browser-listening-and-scan-lists.md).
