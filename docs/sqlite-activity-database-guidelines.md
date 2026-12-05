# SQLite Activity Database Guidelines

This is a technical reference for maintaining VCE's statistics, activity history, site state, and web data. It explains
how to keep storage bounded and queries responsive during continuous receiving. For setup, backups, and everyday
use, start with the [documentation guide](README.md) and [portable startup and storage guide](portable-startup-and-storage.md).

Activity storage uses a bounded queue and background writer. Real-time receiver callbacks never wait for SQLite.
The database may grow for months on small computers, so storage, background write cost, and query cost are product
constraints.

## Schema growth

Add storage for a concrete feature and query, reusing an existing summary/identity where it represents the same fact.
Explain ownership, retention/deletion and the indexed access path. For high-volume events or indexes, estimate row/byte
growth and inspect a representative `EXPLAIN QUERY PLAN`; small configuration changes do not require a capacity study.
Avoid speculative/audit rows when existing counters answer the user question. Clear meanings and migration boundaries
are governed by [Database Migration Contract](database-migration.md).

## Support-report storage diagnostics

Every support report includes `database_diagnostics` in `report.json`; selecting application details also includes
the same object in `application-and-computer.json`. Configuration and Activity file sizes and WAL sizes are separate
byte measurements. The older `database_size_bytes` application field still means the configuration file only.

Activity diagnostics include SQLite version, journal mode, logical page count/size and reusable freelist space.
These distinguish main-file allocation, physical WAL footprint, logical database size and reusable pages; none is an
exact live-event byte count. WAL file size alone does not identify how many frames still need checkpointing.
`detailed_events` and `trunked_identity_call_buckets` each report oldest/newest timestamps, their elapsed span and
the oldest observation's age at sampling. Buckets use their hour-start timestamps. A span describes endpoints,
not continuous coverage, an exact row count, or the age of lifetime summaries. Empty history is distinct from an
unavailable read. These global bounds do not establish one selected talkgroup's history.

The allowlisted `statistics_status` entries retain their recorded values and update times. In particular,
`retention_days` is the setting used by the last recorded cleanup, and deleted-row counts describe that bounded pass.
They are not proof that the current contents cover that many days.

Collection runs on the report worker, using read-only WAL-aware connections, a one-second SQL progress deadline
and a 100 ms busy timeout. Boundary queries seek the existing time indexes in both directions with `LIMIT 1`.
A missing index yields unavailable bounds instead of a scan. No event count, integrity scan, database copy,
checkpoint, maintenance operation, personal path or raw SQLite error is included. File/WAL sizes are separate
filesystem samples and may change while the receiver writes; timestamp bounds share one short read snapshot.

## Prefer Aggregates Over Full Events

- Put lifetime totals in the existing entity summary row when the website only needs a current total.
- Put time-series totals in bounded hourly or other coarse buckets. Add counters to an existing bucket when the key and
  retention semantics match.
- Keep individual detailed events optional, disabled by default, and retention-bound. Summary collection must not
  depend on detailed history being enabled.
- Store a full event only when users need to retrieve that specific event as a row. A chart, total, ratio, or health
  indicator is not sufficient justification for full events.
- Do not persist transient states such as pending work, retry attempts, or terminal outcomes unless a named user-facing
  diagnostic requires them and no existing global operational counter provides it.

## Compact Representation

- Use `INTEGER` category codes backed by stable Java enums/mappings for actions, event types, target kinds, protocols,
  channel roles, and similar bounded categories. Do not repeat category names in hot tables.
- Use integers for epoch milliseconds, frequencies in hertz, identifiers, counts, and booleans (`0`/`1`). Avoid text
  encodings of numeric values.
- Normalize repeated radio-system, saved-channel, group-identity, radio, and alias identities. Reference their compact integer
  key from high-volume tables.
- Store descriptive text once in the appropriate identity/configuration table. Do not copy channel names, aliases,
  decoder names, or formatted labels into every event or bucket.
- Do not store JSON, serialized Java objects, raw decoded messages, audio payloads, or arbitrary metadata maps in the
  activity database without an explicit approved retrieval requirement.
- Use `NULL` for genuinely unknown optional values. Do not add multiple status strings that can be derived from one
  compact code or timestamp.
- Prefer composite natural keys and `WITHOUT ROWID` for high-volume aggregate tables when the composite key is the
  lookup path. Use synthetic event IDs only when individual event retrieval requires them.

## Index Discipline

- Add an index only for a demonstrated query path. Each index increases database size, WAL traffic, checkpoint work,
  migration time, and write amplification.
- Avoid indexes whose leading columns duplicate an existing primary key or index. Prefer one index that supports the
  actual owner, filters, time range, and ordering used by the website.
- Use partial indexes when a query targets a sparse state and the predicate is stable.
- Never add indexes merely to silence a theoretical concern. Test the real query against representative row counts.

## Write-Path Rules

- Decoder, tuner, recording, and streaming threads must never perform SQLite work directly.
- Route activity records, including best-effort P25 Working-ID observations, through the bounded statistics queue and
  single background writer. Live Working-ID assignments stay in receiver memory and never wait for SQLite.
- Batch related writes in one transaction and use atomic upserts for counters and summaries.
- A single observed call/output must increment each intended aggregate once. Patch-group fan-out, retries, or provider
  delivery attempts must not multiply the original-call count.
- Use the migration/upgrade contract in [Database Migration Contract](database-migration.md). The bundled migrator
  owns existing-schema changes; runtime only validates. Ordinary owned-profile upgrades create no extra recovery copy;
  retained internal external-source import helpers keep their separate source-preservation safeguards.

## Website Query Rules

- Bound every time range, page size, result count, and chart point count on the server.
- Aggregate in SQL and return only fields rendered by the client. Avoid `SELECT *` on high-volume tables.
- Key trunked identities by their owning radio system and channel-owned facts by their saved channel. A group or radio
  number alone is not globally unique.
- Keep chart payloads coarse and predictable. Zero-fill missing buckets in the bounded API response rather than storing
  empty database rows.
- Use summaries and buckets for dashboard totals, charts, and directory activity. Do not scan unrelated detailed
  history. Historical Alias evidence paths below document their bounded, indexed fallback when compact evidence is
  unavailable.

### Shared Activity message definitions (application format 60)

`activity_message_type` is the single bounded catalogue used by existing Activity pages for friendly labels,
meanings and implemented protocol support. Its composite primary key keeps action and decoder-event numeric
codes in separate namespaces. Format 60 introduced 35 action definitions and 78 event definitions containing no received messages,
radio identities or message payloads and add no rows per receiving hour. The maximum seeded text per definition
is a 64-character name, an 80-character label and a 512-character explanation, plus bounded integer support and
sort fields. Those 113 definitions remain for the database lifetime, independently of detailed-event retention; format 81 adds the one definition described below.

The resolved Activity view seeks each definition by its `(definition_kind,code)` primary key; existing page
time/owner indexes and pagination still bound history reads. A whole-catalogue read returns only these 113 rows,
without another index, network lookup or receiver callback. Fresh creation and the bundled Application Migrator
seed definitions; runtime reads and validation do not overwrite database-owned friendly wording. New command
counters extend the five existing identity, relationship and signaling summary/bucket tables, adding no history or new aggregation table. Old
counters and generic historical message types retain their meaning; exact command/response distinctions apply
to new reception only. Existing retention and deletion policies remain unchanged.

### Emergency alarm acknowledgments (application format 81)

A standard P25 network acknowledgment explicitly naming the emergency alarm request uses event code 79,
`EMERGENCY_ALARM_ACKNOWLEDGED`, and the existing Emergency action. Ordinary acknowledgments retain their
existing event/action codes. The distinct event identifies a network acknowledgment, not a directly observed
button press, emergency voice call or cancellation. It is available to existing Emergency filters and alert
rules, and its message type remains independently selectable. No talkgroup is inferred from its target radio.
The current bounded catalogue has 35 actions and 79 events (114 definitions). The adjacent migration widens
only two event-code CHECKs and adds one definition, preserving historical rows/counters and existing labels.
No new table, column, index, raw message or row-per-hour cost is introduced; existing retention and writer
queue bounds apply. Legacy generic ACK rows are not retrospectively reclassified.

### Complete-call tone evidence (format 55)

New completed-call tone evidence annotates the exact original Activity call row. Its `CALL` action and event types
such as `CALL_GROUP` retain their existing meanings, as do its owner, RF carrier frequency, identities and counters. The optional
detailed-history writer adds one `receiver_activity_tone_sequence` context and 1–32 ordered
`receiver_activity_tone` facts to that parent. It creates no standalone `TONE` event. Older standalone `TONE` rows
remain readable with their original parent IDs; the upgrade neither reparents them nor guesses historical call links.

A producer-issued, process-local call token connects the original accepted call and its completed audio result.
The background writer holds bounded call receipts and early results, publishing receipt changes only after SQLite
commits. Tokens are never stored in SQLite. Missing, expired, mismatched or uncollected parents produce no tone
annotation; there is no frequency, talkgroup or timestamp fallback. Alerts consume completed results independently
of Activity collection and recording policy. This association creates no recording link and forces no recording.

The context uses stable integer source/method categories, optional P25 phase and epoch milliseconds. Each ordered
fact stores zero, one or two integer millihertz frequencies, a bounded symbol when applicable, duration, optional
offset and optional integer-millionth evidence score. Unknown encoded frequencies, offsets and confidence remain
unknown. DMR/NXDN and analog results do not acquire a P25 phase. Linked audio segments can append compatible,
ordered evidence to their one original parent within the same 32-fact bound. No JSON, raw message, audio or
process-local call identifier is stored in these tables. Tone evidence changes no call, signaling, presence or Alias
totals.

At `R` newly annotated calls per hour, storage adds at most `R` contexts and `32R` facts per hour, without another
parent event. For `H` retained hours this is at most `33RH` additional rows. The fact payload has at most seven
integers plus a 64-character ASCII symbol; the context has eight bounded integers. Existing normalized parent keys
supply names, aliases and identity context without duplication.

The Has tones filter uses an indexed context-primary-key existence check before pagination. Existing Activity
owner/type/time/ID indexes select the bounded page; batches of at most 500 selected IDs then seek the context
integer primary key and fact `(event_id,ordinal)` primary key. Existing larger bounded pages use successive batches. No secondary tone index is needed. Ordered fact reads require no
history-wide sort. Friendly-name filters, Alias enrichment and drilldowns use the original call context.

Retention deletes tone facts, then empty contexts, then eligible parent events within the existing 256-row statement
and 1,000-row pass limits. Scoped deletion counts both child levels in its bounded plan. Reset Stats clears children
before parents. The separate Managed Recordings catalog follows recording ownership and deletion independently.

P25 Phase 1 PCM uses method 3 (`p25_pcm_ambe_tone_v2`) for single tones. Analog AM/NBFM PCM uses method 4
(`analog_pcm_tone_v1`) for nominal single tones and waveform DTMF symbols with their two standard frequencies.
P25 Phase 1 single tones use the predefined AMBE nominal frequencies. Analog single tones use the admitted AMBE,
QCII and Plectron nominal paging frequencies. Exact halfway cases choose the lower frequency. Existing method-1 measured values and method-2 encoded metadata retain their original stored
values. Encoded digital evidence remains distinct from waveform inference. CTCSS is solely an analog channel
squelch control; it creates no tone facts, Activity evidence or alert facts.

Application format 55 and Managed Recordings catalog format 9 admit method 4 while preserving prior tone evidence.
Absent analog CTCSS configuration means disabled; existing channel settings are preserved. Runtime startup validates
the current schema and settings without performing migrations. Application format 57 and catalog format 10 expand
only the admitted method-4 nominal paging identities. Their adjacent semantic migrations change no DDL or historical
tone value; P25 Phase 1 method 3, encoded metadata, waveform DTMF, storage bounds, queries and retention are unchanged.

### Accepted Activity call length (application format 59)

Every Activity table displays the observed length of its individual accepted call when that timing is known.
Hourly totals and identity summaries cannot provide an individual call boundary. The existing detailed
`receiver_activity_event` row therefore owns one nullable integer `duration_ms`; no new row, table, registry or
pending queue is introduced. Non-call events and unknown historical lengths remain NULL. Known lengths come only
from shared accepted call timing, without using recording length, the next row, or cross-table time matching.

P25 completion enriches its existing exact tracker receipt. DMR/NXDN conventional completion already owns both
accepted boundaries. Completed trunked DMR/NXDN and conventional analog timing update only existing rows by their
canonical source-call reference and existing channel or radio-system ownership. Completion changes neither call counts nor source identity,
and a later identity update cannot reset known timing. All SQLite work remains on the existing bounded writer
worker; decoder callbacks do not perform database work.

At R retained detailed calls per hour, the field adds at most R populated integers per hour, or 8,760 × R at the
maximum 365-day retention. It adds no index entry and follows the same retained-row deletion and clear operations.
SQLite integer payloads occupy up to eight bytes plus record-header overhead; page occupancy and WAL behavior,
rather than that payload bound alone, determine allocated size. Historical records are not rewritten with guessed
values. Existing owner/time page bounds and the sparse exact source-call index bound reads and completion updates;
no unindexed history scan, sort key, extra index or cross-database join is added. Migration and runtime tests verify
exact preservation, null/zero/value meanings and the indexed update plan.

### Exact Activity, alert and recording connections (application format 58 / catalog format 11)

The site needs the exact Activity rows and saved audio that caused a call alert, and the saved audio associated with
one Activity event. A shared talkgroup, channel or time interval cannot prove that relationship: simultaneous receiver
copies and split recordings make it many-to-many. Existing totals, hourly buckets and normalized radio identities
cannot identify the original call. The storage therefore retains only its exact opaque source UUID, without copying
audio, transcripts, notification text, radio identities or process-local token strings.

The main database adds one nullable `source_call_uuid` to `receiver_activity_event` and `topic_alert_message`.
Both fields admit only canonical lowercase UUIDs. The sparse `idx_receiver_activity_event_source_call` and
`idx_topic_alert_message_source_call` indexes contain only populated references. Unknown historical references remain
NULL; non-call events and alerts need no invented source. The separate recording catalog adds
`recording_source(call_id,source_call_uuid)` with that composite primary key, `WITHOUT ROWID, STRICT`, a cascading
recording foreign key, and the reverse cover `idx_recording_source_uuid(source_call_uuid,call_id)`. A recording keeps
at most 128 distinct source references. Duplicate inserts do not create more relationships.

At R accepted detailed call rows per hour, Activity adds at most R populated fields and index entries per hour, or
8,760 × R at the maximum 365-day retention. Existing unlinked rows are not rewritten or indexed. Alert fields follow
the existing latest-2,000 plus at-most-2,000 protected-message bound, independently of Activity retention. At C retained
recordings, the catalog contains at most 128 × C relationships, ordinarily only the actual receiver copies associated
with that recording. Each reference is 36 ASCII bytes plus SQLite record and index overhead. Main rows duplicate only
the UUID in their one sparse index; each catalog relationship repeats only the UUID and compact recording key in its
primary key and reverse cover. Audio and transcript storage are unchanged, and no call registry, diagnostic history,
pending-link table or reconciliation queue is added. Page occupancy, key widths and WAL determine the allocated size;
these payload figures are not a complete database-size forecast.

An isolated SQLite 3.51.0 fixture used the exact event definition and all existing event indexes with 100,000
minimal call rows. At 20% and 100% populated references, the new field and sparse index added 1,818,624 and
8,806,400 allocated bytes, approximately 91 and 88 bytes per linked event in those samples. The source index alone
used 1,003,520 and 5,013,504 bytes. Twenty-one warm 100-UUID lookups had median times of 0.064 and 0.083 ms.
One committed 100,000-row insertion measured 919 ms for the prior layout, 1,013 ms at 20% linked and 1,173 ms at
100% linked. These are synthetic single-insertion measurements with parent foreign-key enforcement disabled;
they exclude wide populated fields, other table writes, the receiver queue and checkpoint scheduling, and do not
predict a production throughput percentage. UUID byte counts and relationship bounds remain the planning contract.

An isolated catalog fixture with the exact format-11 source table, both key structures, 100,000 mapping rows,
and minimal recording parents used 9,031,680 additional allocated bytes beyond the empty table/index baseline,
approximately 90 bytes per mapping row. In SQLite 3.51.0 with WAL and NORMAL synchronization, 25 warm runs had
median times of 0.84 ms for 100 source lookups, 14.5 ms to insert and commit 1,000 mappings, 6.1 ms to delete and
commit 1,000 mappings, and 20.8 ms to delete 1,000 minimal recording parents with cascading mappings. These samples
exclude full recording metadata, audio-file deletion, concurrent readers, and production checkpoint scheduling;
they are an isolated storage/read/write check, not an application latency forecast.

For a bounded displayed page, known UUIDs use equality or bounded IN seeks after normal Activity/recording filtering
and pagination. Representative plans report `SEARCH receiver_activity_event USING COVERING INDEX
idx_receiver_activity_event_source_call (source_call_uuid=?)`, the equivalent alert index seek, and
`SEARCH recording_source USING COVERING INDEX idx_recording_source_uuid (source_call_uuid=?)`. Recording-to-source
reads use the table primary key `(call_id,source_call_uuid)`. Catalog lookups accept at most 100 requested source
references and return at most 100 recordings per reference; reverse queries return at most 128 references per
recording. Related-content requests accept those 128 references, partition catalog reads into batches of at most
100, and return at most 100 rows from each dataset.
They do not scan unrelated detailed history or join the two SQLite files. Shared source references survive a restart
because each dataset stores its own reference when it writes its existing row. Real-time receiver callbacks still do
no SQLite work.

Activity pruning, explicit clears and event deletion remove the field and sparse index entry with their existing
parent row. Alert retention removes its own reference with the message. Recording deletion cascades its catalog
relationships. None of those operations requires the other database to exist, and deleting one dataset never deletes
another's surviving content. The local site applies its existing permissions when resolving destinations. Notification
delivery credentials and proxied notifications gain no recording access. The adjacent migrations create no old links,
preserve existing rows and allocators, and have exact-schema, populated-fixture, query-plan, constraint, rollback and
retry coverage. Runtime startup only validates the supported current formats.

### Alias Editor large-list indexes

The web Alias Editor never builds a whole-list activity snapshot. SQLite applies the selected Alias List, search, and
configuration or activity filters first, sorts the complete matching result, and returns only the requested page.
There is no candidate-count ceiling on Activity browsing. `alias_activity_summary` keeps one fixed-size row per Alias
for the sortable call, signaling, and first/last-seen values; page and export requests never rebuild it from retained
identity history.

The background statistics writer updates this projection after it accepts an observation. It uses the saved channel's
currently assigned, protocol-compatible Alias List and the normal exact-before-range matcher precedence. Reassigning
a channel changes attribution for later observations without moving or deleting earlier counters. Appearance,
routing, and imported metadata edits preserve the row; changing the matcher resets it, and a new or cloned Alias starts
without observed activity. The format-19-to-20 Application Migrator performs the only full reconstruction, seeding the
projection from retained compact activity where it can still determine an owner.

The global **Reset Stats** action clears every Alias Activity counter and immediately reseeds one empty row per Alias.
A channel-only statistics clear does not try to subtract that channel's historical contribution from durable Alias
counters because the projection deliberately keeps no per-channel attribution ledger.

AM and NBFM call attribution is captured at squelch-open using the same exact-before-range Alias lookup as audio
policy. The immutable observation carries the saved channel, Alias List, protocol, assigned number, and matching
Alias IDs and matcher signatures to the background writer. It does not re-read the channel's current assignment.
An explicit `alias_activity_summary.last_reset_ms` rejects observations from before a matcher change or Alias reset.
These metrics cover assigned talkgroup matchers; other analog signaling matchers remain unsupported.

`alias_list_analog_activity_summary` stores one row per received list/channel/protocol/assigned-number combination.
Its fixed counters record accepted calls, calls unmatched at the time, recordings, and streams, with first/last call
times. The list-first primary key serves list totals and Discover, and a channel-first index serves source clearing.
Rows grow with distinct configured assignments that receive calls, rather than every transmission or elapsed hour.
They are retained until a statistics clear or deletion of their saved channel or Alias List; detailed Activity
retention does not prune them. List totals count each accepted call once, independently of how many aliases match.
Discover compares these received numbers with current exact/range definitions, so adding an alias resolves a current
gap without changing historical unmatched counts. Channel reassignment leaves earlier observations with their
original list. Channel-only clearing removes these per-channel rows but preserves lifetime individual Alias counters;
`configuration_channel.analog_activity_reset_ms` prevents late callbacks from restoring the cleared rows. No analog
history is inferred at migration, and no per-call attribution ledger or synthetic radio-system identity is created.

`idx_alias_list_id(alias_list_id, id)` provides deterministic whole-list/export order, while
`idx_alias_list_name_sort(alias_list_id, lower(coalesce(name, '')), id)` serves normal name browsing. List-first
matcher, identity-type, group, and displayed-value indexes serve the other sortable Alias fields. The summary's
list-first indexes serve Calls, Signaling, and Last Seen sorts. Dedicated list-first partial range indexes serve the
prospective writer's range winner lookup and bounded page enrichment. Exact page enrichment seeks the existing
protocol/value/list keys. Both page lookups start with the requested identity/list pairs and deduplicate matching
Alias IDs before applying the loaded-rule budget. These indexes contain no time-series rows: their size follows
administrator-owned Alias
configuration, not receiver uptime.

### Canonical P25 subscribers and WUID observations

`p25_subscriber_identity` stores one normalized row for an exact home WACN, home System ID, and assignable subscriber
ID. It is the shared target for qualified radio-directory rows and explicit canonical Alias matchers; an ordinary
local radio number alone never creates or attaches one. Growth follows distinct proven subscriber tuples and
administrator-created canonical aliases, not message rate. Each row is four integers plus the primary-key and unique
tuple indexes, with no repeated formatted text. A bounded retention task removes only rows that are no longer
referenced by the radio directory, Working-ID observation history, or an Alias. Tuple resolution uses the unique
`(home_wacn, home_system_id, subscriber_id)` index; reverse Alias and directory lookups use
`idx_alias_p25_subscriber_identity` and the partial `idx_radio_system_identity_p25_subscriber` index.

Format 45 gives matching home-system observations one radio-summary owner. Number-only P25 observations use the
receiving WACN/System as their storage scope while remaining unqualified until real subscriber evidence arrives.
Learning that same home tuple and subscriber number enriches the existing row. The migration consolidates existing
safe duplicates and their references; conflicting retained foreign Working-ID evidence is kept unresolved rather
than attributed by number. There is no new table, index, event type or mapping layer, and no whole-history scan in
normal receiver processing. New ordinary observations always use the receiving-home key, while unresolved old
history retains its own local key. Both are reached through existing indexed lookups. The existing resolved Activity
view exposes the actual stored owner key, independently of whether explicit subscriber proof has arrived.
Consolidation preserves accepted historical aggregate credits. Individual old logical-call keys are not retained,
so the migration cannot subtract overlapping source/target credits safely; system and site totals stay unchanged.
New logical calls credit a shared source/target radio owner once.

Configured local-ID aliases remain usable after a home-system row gains its canonical reference: same-system,
same-number ordinary evidence is valid alongside explicit Working-ID evidence. Foreign-home subscriber alias
lookups still require their actual observed Working ID. Readers, deletion and recording labels use the same scoped
identity lookup, including old local links, so display labels never decide database ownership.

`p25_wuid_assignment_observation_summary` keeps one bounded aggregate for each observed
`(radio_system_id, working_id, p25_subscriber_identity_id)` relationship. It records first and last observation,
registration and affiliation counts, last evidence, and nullable saved-channel provenance. It never claims that a
relationship is current and is never read by the decoder. Reuse and reassignment legitimately leave several
historical pairs. Admission is capped at 500,000 pairs per radio system and ordinary activity retention removes old
rows in indexed batches. The table starts empty on upgrade; legacy radio numbers are never guessed into it.
Repeated messages update the existing pair, so new rows per hour equal newly observed distinct pairs rather than the
message rate. An isolated 10,000-pair SQLite sample with millisecond timestamps and all three indexes occupied
1,294,336 bytes (about 129 bytes per pair), projecting roughly 62 MiB at the per-system cap. This is a planning
estimate rather than a hard byte limit: integer widths, page occupancy, the shared subscriber directory, and WAL
traffic add variable cost. Several received systems each have their own pair cap.

The live decoder registry is bounded, process-local state. Accepted registration establishes a mapping, accepted
affiliation can refresh an exact mapping, and deregistration clears it. Decoder reads remain fixed-cost and database
or statistics-queue loss can only lose history. A new app process deliberately starts with no Working-ID mappings and
relearns them from new signaling.

### Historical P25 alias evidence

Talkgroup and radio pages first use existing compact call, affiliation, presence, and identity-member evidence to
find the saved channel's Alias List and observed address. Some retained identities have no usable compact evidence,
so their labels need a detailed-event fallback. Format 33 adds only
`idx_receiver_activity_event_source_working_evidence(source_identity_summary_id, channel_id, source_observed_working_id)`
with the predicate `source_identity_summary_id IS NOT NULL AND source_observed_working_id > 0`.

The source fallback splits ordinary local-address identities from canonical subscribers before seeking events.
The canonical branch uses `SEARCH event USING COVERING INDEX idx_receiver_activity_event_source_working_evidence
(source_identity_summary_id=?)`. Its index contains every required event value and excludes historical observations
whose missing working address makes them unusable. The ordinary branch retains the source/time index; target
evidence and compact summaries remain unchanged. This does not add a summary, retain extra events, copy text, or
infer a working address from a local radio number.

There is one index entry per retained detailed event with a positive source working address. New entries per hour
equal qualifying accepted detailed events, and worst-case cardinality equals all retained source-linked detailed
events. At the maximum 365-day retention, an observed rate of R qualifying events per hour projects 8,760 × R entries.
Detailed history remains optional. Retention, explicit statistics clears, event deletion, and attribution updates
maintain the index through the existing background writer and SQLite transactions.

An isolated 293,531-event projection contained 315 qualifying source events; the new index occupied 12 KiB, about
39 bytes per qualifying entry including page overhead. At 1,000 qualifying events per hour over 365 days, that sample
ratio projects approximately 326 MiB. Integer widths, page occupancy, and WAL costs vary, so neither the sample's
sparsity nor the estimate is a storage cap. The same 100-identity evidence query returned identical aliases and took
approximately 10 ms rather than 28 ms with the index and split. These are warm projection timings, not production
page timings. For that sparse canonical-source query, widening both existing source/target indexes achieved similar
query time but added roughly 6 MiB in the projection and was omitted from format 33. A second sparse working-evidence
target index had no measured benefit and remains omitted. Format 38 addresses the separate broad local/target
evidence and the historical action-ranking measurements described below.

### Covering Activity lookup replacements

Format 38 replaces four existing Activity indexes rather than retaining duplicate narrow and covering copies, and
adds one narrow event/channel projection for historical member evidence:

```sql
CREATE INDEX idx_receiver_activity_event_source_time
ON receiver_activity_event(source_identity_summary_id, observed_at_ms, id, channel_id,
    source_observed_local_id, source_observed_working_id)
WHERE source_identity_summary_id IS NOT NULL;

CREATE INDEX idx_receiver_activity_event_target_time
ON receiver_activity_event(target_identity_summary_id, observed_at_ms, id, channel_id,
    target_observed_local_id, target_observed_working_id, target_kind_code)
WHERE target_identity_summary_id IS NOT NULL;

CREATE INDEX idx_receiver_activity_event_channel_action_time
ON receiver_activity_event(channel_id, action_code, observed_at_ms DESC, id DESC,
    radio_system_id, source_identity_summary_id, source_observed_local_id);

CREATE INDEX idx_activity_event_member_identity_event
ON activity_event_identity_member(identity_summary_id, event_id, observed_local_id);

CREATE INDEX idx_receiver_activity_event_id_channel
ON receiver_activity_event(id, channel_id);
```

The identity/time indexes serve historical Alias evidence when an identity has no usable compact call, affiliation,
presence, or member evidence. Friendly-name search must consider every matching identity before sorting and paging;
a compact lifetime total cannot supply the saved channel and observed address that select the correct Alias List.
Including target kind covers the exact local-versus-Working-ID address expression without changing its meaning.
The explicit ID before added payload columns preserves newest-first time/ID order, including equal-time pagination.
Representative plans report `SEARCH event USING COVERING INDEX idx_receiver_activity_event_source_time
(source_identity_summary_id=?)` and the corresponding target index. Ordered Activity probes use these seeks without
a temporary sorting B-tree. The format-33 sparse positive-Working-ID source index remains unchanged because it avoids
examining local-only events for qualified canonical subscribers.

The saved-channel/action index serves selected-channel Activity filtering and paging. Its representative plan
reports `SEARCH event USING COVERING INDEX idx_receiver_activity_event_channel_action_time
(channel_id=? AND action_code=? AND observed_at_ms>? AND observed_at_ms<?)`. The former dashboard source-radio ranking
also used this cover, but aggregating all matching retained events remained expensive; that ranking and its API have
been removed. Dashboard totals and charts use summaries and buckets. The existing index remains unchanged for scoped
Activity reads; no schema, collection, writer, retention or receiver-callback change accompanies this removal.

The original format-38 evaluation used an isolated 300,000-event integer-only projection and returned identical
results for seven evidence, ranking, and Activity-order probes. Five warm-run medians reduced correlated unmatched source evidence from 606 ms to 35 ms,
target local/Working-ID CASE evidence from 21 ms to 1.2 ms, and an action-slice radio grouping from 24 ms to 6.4 ms.
These are SQL projection timings, not full production-page results. The source and target ordered probes retained
their time/ID seek without a temporary sort. Placing payload columns before the implicit ID instead would require a
temporary tree for the last ordering term, which is why format 38 makes the ID explicit.

All three indexes contain at most one entry per qualifying retained detailed event; the source and target indexes
still exclude events without that identity role. New entries per hour equal qualifying accepted detailed events per
hour, and maximum 365-day retention projects at most 8,760 × R entries per index for R accepted events per hour.
The synthetic replacements grew from 14.2 MB to 20.5 MB, adding 6.3 MB across the three indexes, approximately 21 bytes
per event at that sample's role distribution. Additional sampled cost was about 10 bytes per source entry, 11 per
target entry, and 7 per channel/action entry. An all-roles-present planning estimate is roughly 28 additional bytes
per event, or 234 MiB at 1,000 events per hour for 365 days. Integer widths and page occupancy vary; these are estimates,
not storage caps. No descriptive text is duplicated. Existing retention, explicit clears, and event deletion maintain
all entries through the background writer's transactions.

In the same synthetic projection, three committed 10,000-event WAL insertion samples increased median transaction
time from 49 ms to 61 ms and generated WAL from 8.7 MB to 10.8 MB. Those samples contain only these replacements and
the sparse Working-ID index, so their roughly 26% time and 25% WAL increases cannot predict the complete receiver
writer's cost. The measured read benefit justifies replacing the existing indexes for these demonstrated paths;
receiver queues and checkpoints still require operational verification. Fresh schema creation uses the covering DDL,
the adjacent 37-to-38 Application Migrator rebuilds these three indexes and the member index below, adds one narrow
event/channel index, and reports four rebuilt plus one added index. Prior formats keep exact frozen definitions.
No runtime startup repair or migration is added.

Historical member evidence retrieves the address recorded for each identity-member relationship and the saved
channel that chooses its Alias List. It contributes alongside compact call, affiliation, and presence evidence;
only identities lacking all usable compact evidence reach the detailed source/target fallback. The existing member identity/event index finds the right member rows but does not
cover their address. Its replacement appends the address after both primary-key columns, preserving ordering and
identity uniqueness. The narrow event-ID/channel index is an explicit exception to the duplicate-leading-key rule:
the integer event primary key locates a row but requires a wide event-table page fetch to obtain its saved channel.
This secondary index supplies that projection directly. It does not replace the unique `(id, radio_system_id)` key
used by member foreign keys. Queries select the demonstrated covering event path explicitly; merely creating the
index did not reliably make SQLite choose it.

A separate SQLite 3.51.0 projection used 1,000,000 wide events, 771,824 total member rows, and 101 requested group
identities containing 471,824 members across four channels. The largest requested group contained 181,599 members.
The complete distinct evidence lookup returned the same 1,212 identity/channel/address triples. Three warm-run
medians improved from 964 ms to 452 ms with both covering seeks, about 2.1 times faster. Plans report
`SEARCH member USING COVERING INDEX idx_activity_event_member_identity_event (identity_summary_id=?)` followed by
`SEARCH event USING COVERING INDEX idx_receiver_activity_event_id_channel (id=?)`. The distinct projection still
requires its temporary deduplication tree. These are complete SQL evidence projections with explicit hints,
not production page timings; both variants passed quick and foreign-key checks.

The member replacement added 2,105,344 bytes across 771,824 members, about 2.7 additional bytes per member in that
sample. The new event/channel index occupied 13,885,440 bytes, about 14 bytes per event. Each has at most one entry
per existing corresponding row. New entries per hour equal accepted retained events or accepted member rows; the
existing patch-member limit is 64 talkgroups per event. At maximum 365-day retention and R accepted events per hour,
the event projection has at most 8,760 × R entries and the member index at most 64 × 8,760 × R entries. These bounds
retain no extra events or memberships. Integer widths and page occupancy affect actual bytes. Existing retention,
explicit clears, and event deletion through the unchanged foreign keys remove both indexes' entries automatically.

Three committed insertion samples in that projection each added 10,000 events and 7,715 members. Median transaction
time increased from 35 ms to 46 ms, about 33%, and median WAL from 4.19 MB to 4.86 MB, about 16%. These samples isolate
the member/event indexes and parent keys; they do not contain the full receiver index set, writer queue or checkpoint
schedule. Their storage and write cost is the measured tradeoff for eliminating the demonstrated wide-row fetches,
and cannot be added to the percentages from the separate three-index projection above to predict production cost.

### Covering channel-local evidence (format 39)

Format 38's covered member/event join still revisits one event-index leaf for each retained member. Sorting those
lookups and increasing a connection's page cache did not remove the demonstrated large-request cost. Format 39
stores the existing parent observation channel on each member and retains the format-38 identity/event cover for
Activity paging. An additional cover groups historical channel/address evidence:

```sql
CREATE UNIQUE INDEX idx_receiver_activity_event_id_channel
ON receiver_activity_event(id, channel_id);

CREATE INDEX idx_activity_event_member_identity_channel_local
ON activity_event_identity_member(identity_summary_id, channel_id, observed_local_id);

CREATE INDEX idx_p25_site_call_identity_identity_address
ON p25_site_call_identity_bucket(identity_summary_id, observed_local_id, channel_id)
WHERE observed_local_id > 0;
```

The event/channel definition replaces the prior non-unique index rather than adding another event index.
Member `channel_id` is a positive, non-null integer copied from the exact parent. The composite foreign key
`(event_id, channel_id)` enforces that relationship alongside the existing event/owner and identity/owner/kind keys.
Neither runtime attribution path changes an event's observation channel. Both member insertion paths already
have that channel, so they add no lookup or work on the real-time decode path. Saved-channel reassignment does
not change retained ownership; no new foreign key binds the member to the channel's current system generation.

For bounded Alias evidence, `identity_summary_id IN (SELECT ... FROM requested)` and a nested `SELECT DISTINCT`
use the grouped member cover before the outer UNION. The DISTINCT subquery is necessary: placing DISTINCT on
the UNION arm alone let SQLite remove it and scan repeated evidence. The new address cover instead serves exact
identity/address equality and inclusive range bounds, with named Alias candidates compared before channel/list
lookups. Search still matches the complete scoped set before ordering and paging, and the old compact-before-detail,
canonical/local-address and assigned-list ownership rules remain unchanged.

A fresh SQLite 3.51.0 integer projection compared the final two-member-index design with format 38 on 1,000,000
wide events and 771,824 member rows. The 101 requested identities contained 471,824 members. The covered parent
join took 451.39 ms warm; nested DISTINCT inside UNION took 1.034 ms and returned the same 1,212 triples, using
52 rather than thousands of progress callbacks. Original member fields, committed-insert survivors and bounded
retention survivors matched exactly, foreign-key checks passed, wrong channels were rejected, and parent deletion
cascaded. These are isolated synthetic measurements, not complete production page timings.

The stored channel added 2,215,936 bytes to that member table; the new grouped cover used 12,050,432 bytes.
The existing member/event index sizes were unchanged. Each new member-index entry corresponds to an existing
member, and each positive call-address entry to an existing compact-call bucket. They retain no additional rows
and are removed by the same bounded retention and explicit-clear operations. Integer width and page occupancy
affect real storage; the existing limit of 64 patch members per event still bounds membership growth.

Three committed synthetic insertion samples each added 10,000 events and 7,715 members. The final two-member-index
and composite-FK design changed median time from 43.19 to 161.72 ms and WAL from 5.27 to 15.87 MB. A bounded
1,000-event/1,000-member retention pass changed 12.82 to 21.65 ms and WAL 2.10 to 4.97 MB. These fixtures exclude
the new compact-call address index, the rest of the receiver index set, background queues and checkpoint scheduling;
the percentages cannot be added to the earlier format-38 measurements or treated as a production writer forecast.
A separate 440,000-bucket negative-address fixture returned identical matches and changed the original name filter
from 156.8 to 5.51 ms with the address cover; exact/range plans used identity and address bounds. Full copied-data
route measurements and receiver continuity checks remain required operational evidence.

### Positive detailed address covers (format 40)

With format 39's compact bucket and member covers, configured-name search still spent substantial time proving
that detailed source/target addresses did not match. Format 40 adds two partial indexes with a different second
key from Activity's time order:

```sql
CREATE INDEX idx_receiver_activity_event_source_identity_address
ON receiver_activity_event(source_identity_summary_id, source_observed_local_id, channel_id)
WHERE source_identity_summary_id IS NOT NULL AND source_observed_local_id > 0;

CREATE INDEX idx_receiver_activity_event_target_identity_address
ON receiver_activity_event(target_identity_summary_id, target_observed_local_id, channel_id)
WHERE target_identity_summary_id IS NOT NULL AND target_observed_local_id > 0;
```

Every search using these covers includes identity equality and a positive observed address. Exact name candidates
seek address equality; range candidates seek inclusive address bounds. Namespace/compact-suppression checks keep
their original Boolean rules and saved-channel/list ownership. Activity paging keeps its existing time/ID indexes;
canonical Working-ID Alias evidence keeps its separate sparse cover. No runtime write path changes.

The current Alias resolver also uses the source address cover for ordinary local-address fallback. Its positive
address predicate makes the partial index eligible and all three selected event columns are covered. Historical
migration consensus keeps the old source/time path, and canonical Working-ID or mixed target evidence retains
its existing index so a positive Working ID with a null local address remains usable.

A 440,000-event negative-address fixture using the format-38 time covers changed 38.9 ms / 6.24 million VM steps
to 7.04 ms / 80,000 VM steps with the new address covers. Exact/range plans and 174 ordered comparisons against
the original predicate passed. These isolate predicate work rather than measuring complete page latency.

A separate bounded fresh projection used the exact event table and all 17 existing explicit event indexes, with
20%, 60% and 100% assigned-positive observations plus null, zero and unattributed positives. Three committed
10,000-row insertion samples had baseline/new median times of 168.18/175.40, 185.68/184.58 and 185.25/199.93 ms.
Bounded 1,000-row deletion medians were 15.75/26.78, 20.59/18.95 and 23.21/46.73 ms. Single late-attribution samples
were noisy and do not establish a steady-state cost. Original row digests matched after every insert, attribution
and deletion. The new indexes held 14,800/40,400/66,000 qualifying entries and occupied 0.266/0.715/1.152 MiB,
about 18.31–18.82 bytes per entry. Integer width and page occupancy affect real storage.

Each event can contribute at most one source and one target entry; null/zero addresses and missing identity owners
contribute none. At maximum 365-day retention and R retained events per hour, each index has at most 8,760 × R
entries. Existing retention and explicit clears remove them automatically. The fixture excludes parent foreign-key
lookups, member/summary writes and checkpoint time and ran while other tests were active; these figures are
synthetic event costs and cannot predict receiver latency or be added to earlier migration percentages. The
Application Migrator adds exactly these two indexes, preserving frozen format-39 DDL and all retained contents.

### Target-type and channel-frequency Activity covers (format 41)

Two existing Activity filters could still traverse a busy identity or channel before finding the requested events.
A secondary target identity plus event type needs that exact combination; an action-first index cannot provide its
seek when the action predicate only excludes grants. A saved channel plus frequency needs the frequency seek before
applying optional LCN and timeslot predicates. Hourly counters cannot return these individual event IDs and cursor
positions. Format 41 adds two covers for the existing detailed Activity rows:

```sql
CREATE INDEX idx_receiver_activity_event_target_event_type_time
ON receiver_activity_event(target_identity_summary_id, event_type_code,
    observed_at_ms DESC, id DESC, radio_system_id, action_code)
WHERE target_identity_summary_id IS NOT NULL;

CREATE INDEX idx_receiver_activity_event_channel_frequency_time
ON receiver_activity_event(channel_id, frequency_hz, observed_at_ms DESC, id DESC,
    lcn_band, lcn_number, timeslot, radio_system_id, action_code)
WHERE frequency_hz IS NOT NULL;
```

The first plan seeks `(target_identity_summary_id=? AND event_type_code=?)`; the second seeks
`(channel_id=? AND frequency_hz=?)`. Both are covering candidate lookups, and their explicit descending time/ID
prefix preserves equal-time ordering before the payload columns. The target cover supplies the residual system and
non-grant predicates. The channel cover supplies LCN, timeslot, system and action predicates without fetching each
event. SQLite chooses the demonstrated indexes with unchanged candidate SQL; no additional selection heuristic or
population probe is introduced. Existing role/time, system/type, channel/time, frequency/time, encrypted and other
indexes remain intact for their own filter and ordering paths, including forward polling.

A fresh SQLite 3.51.0 target projection kept the exact event table and all 19 existing explicit event indexes. It
started with 101,000 events, including a busy target with 80,000 observations mostly of other types, rare target event
types, the same types on unrelated targets, timestamp ties and 1,000 unattributed positive observations. Three-sample
medians for the matching target/type query changed from 24.99 to 0.044 ms, a backward cursor from 31.52 to 0.046 ms,
and an empty subtype from 20.11 to 0.015 ms. Matching query work fell from approximately 561,000 to 1,000–2,000 VM
operations with 1,000-operation sampling. Ordered candidate rows matched exactly. These measure candidate selection rather than full page latency.

That target fixture committed three additional 10,000-event batches, attributed 1,000 pending rows, then deleted
three batches of 1,000 events. Complete ordered event-row digests matched after every operation. Baseline/new median
insertion time was 754.54/830.44 ms and deletion time was 311.57/492.84 ms; one late-attribution batch measured
71.79/87.22 ms. The additional index occupied 5.742 MiB for 128,000 qualifying entries, approximately 47 bytes per
entry or 44.9 MiB per million entries at those integer widths and page occupancy. Parent foreign-key lookups and
other receiver writes were excluded, and checkpoints ran outside timed commits. Concurrent test work and cache
pressure limit interpretation of the three-sample timing differences.

A separate channel/frequency projection started with 40,000 events, including 12,000 observations on one channel
with only 120 known frequencies. Five-sample medians for an empty channel/frequency lookup changed from 1.469 to
0.016 ms, a matching lookup from 1.321 to 0.038 ms, and a missing LCN from 1.269 to 0.007 ms. Ordered rows matched
for all four queries, including another channel. Three committed 1,000-event insertion samples had baseline/new
medians of 9.97/11.07 ms, and row digests matched after inserts and a bounded 1,000-event deletion. The new index
occupied 1,990,656 bytes for 31,120 qualifying entries, approximately 64 bytes per entry or 61 MiB per million at
that distribution. This fixture used the exact event table and old indexes while excluding parent foreign-key
lookups and other receiver writes; its committed-write timing used SQLite's default checkpoint settings.

Each cover has at most one entry per qualifying retained event. The target predicate includes all target-linked
events, including rows with an unknown event type or a zero local address; it is not limited to rare event types.
The frequency predicate excludes unknown frequencies while retaining events whose LCN or timeslot is unknown.
Accepted detailed events and later attribution maintain these entries through the background writer. For R accepted
events per hour, maximum 365-day retention bounds each index at 8,760 × R entries. Existing retention, explicit
statistics clears and event deletion remove entries automatically. No descriptive text or additional event history
is stored, and no runtime write path changes.

These independent projections measure added event-index cost, not the complete receiver writer or checkpoint
schedule. Their timings and storage estimates cannot be added to earlier migration percentages or treated as fixed
byte caps. The Application Migrator adds exactly these two indexes; every prior table/index definition, retained row,
relationship and allocator is preserved. Formats 35, 36 and 37 remain frozen, and startup does not migrate them.

### Covering target identity cleanup (format 42)

SQLite generates its own child lookup when deleting an identity referenced by a composite foreign key. The explicit
retention query's index hint does not govern that separate lookup. Approximate planner statistics can give a system
and a target identity the same estimated event count, making a system-only index look competitive. The previous
target/time cover includes target kind but lacks the system value needed to check the complete foreign key.

Format 42 replaces that existing index, appending one integer after every previous ordering and payload column:

```sql
CREATE INDEX idx_receiver_activity_event_target_time
ON receiver_activity_event(target_identity_summary_id, observed_at_ms, id, channel_id,
    target_observed_local_id, target_observed_working_id, target_kind_code, radio_system_id)
WHERE target_identity_summary_id IS NOT NULL;
```

The implicit check compares `target_identity_summary_id`, `radio_system_id` and `target_kind_code`. Its representative
plan is `SEARCH receiver_activity_event USING COVERING INDEX idx_receiver_activity_event_target_time
(target_identity_summary_id=?)`, including when sampled target and system estimates tie. The existing target/type
cover lacks target kind, and system-first indexes cannot seek an identity within the system. Widening the existing
target/time cover supplies all three foreign-key values without another index. Its identity/time/ID prefix still
serves ordered Activity and historical Alias evidence without a temporary sorting tree. Source lookups and all
other index definitions remain unchanged.

There is still at most one entry per retained target-linked detailed event. Unattributed events remain outside the
partial index; no additional observation, summary, relationship or descriptive text is stored. At R qualifying
events per hour, maximum 365-day retention projects at most 8,760 × R entries. The extra integer's serialized width,
record header and page occupancy determine the storage increase, so it is not a fixed byte cap. Insertions and late
attribution maintain one larger existing index entry through the background writer rather than adding another
index operation; retention and explicit clears remove those entries with their events. The migration rebuild cost
scales with retained target-linked events. A separate fresh synthetic projection using the complete event-index
set and 50,000 integer-only events added 112 KiB of database allocation and approximately 1.1% WAL. Six alternating
insertion samples with 1,250-row transactions showed no measured slowdown. This sample does not establish a
throughput guarantee or include the complete receiver queues, summary work and checkpoint schedule.
Focused SQLite tests verify the implicit plan under tied estimates,
unchanged event ordering, current-evidence protection, complete application-row and allocator preservation, and
rollback/retry after an interrupted populated index build. These are correctness and query-plan checks, not a
complete receiver throughput forecast. Only fresh current creation and the adjacent Application Migrator apply
the replacement; formats 38 through 41 keep their frozen seven-column definition and startup remains validation-only.

### Identity retention lookup

Format 37 adds `idx_trunked_logical_identity_identity(identity_summary_id, radio_system_id, identity_kind_code)`
to the existing logical-call identity bucket table. Both the retention descendant probe and SQLite's exact
identity foreign-key check use an identity-first `SEARCH` through this index. The migration analyzes this table
once so the planner can compare populated index selectivity for the implicit foreign-key lookup after upgrade. The existing system/time primary key
and time-first dashboard index cannot seek that identity without scanning the system's complete bucket history.
Detailed-event source and target probes remain separate seeks through their existing identity indexes.

There is one index entry per existing logical-call identity bucket, with no additional observations or duplicated
names. New entries per hour equal newly populated system/hour/role/identity tuples. With R such tuples per hour,
365-day retention gives at most 8,760 × R entries. Ordinary retention and explicit saved-data cleanup remove entries
with their bucket rows; upserts maintain the index on the background writer. A 50,000-row synthetic sample using
wide system and identity integers occupied 1,138,688 bytes (about 22.8 bytes per row), projecting about 21 MiB for a
981,975-row table. Integer widths, page occupancy, and WAL traffic vary; this is a planning estimate.

Routine cleanup also has a 1,000-row pass cap, a 256-row statement cap, a 250 ms SQLite execution budget per
statement, and a one-second execution budget per pass. SQLite interruption rolls back only the current standalone
statement; earlier completed batches stay committed. The fair cursor advances past a deferred task, and follow-up
passes wait at least five seconds so ingestion and user saves can acquire the writer. These execution budgets
protect receiver continuity; they do not replace the index-backed lookup paths.

### Recording voice quality (catalog format 12)

The Call quality tab and recording Quality search use the selected recorded audio copy's existing voice-decoder
measurements. Summary buckets and current control-channel health cannot provide those individual recording facts.
Six nullable integer columns on the existing `recording_call` row retain decoded, repeated, concealed and estimated
missing frames plus FEC errors and protected bits. The four frame counters are known together only when an observed
frame exists. The two FEC counters are known together only when the protected-bit count is positive. Measured zero
and unavailable remain distinct; the two measurement groups have independent availability.

Voice decode percentage is `100 * decoded / (decoded + repeated + concealed + missing)` and FEC correction percentage
is `100 * errors / protected_bits`. These are derived from stored counters, not separately persisted scores. They
describe the recorded winner rather than combined sites or control-channel reception. Existing recording metadata,
identities, exact links, paths, transcripts and tones retain their meanings. New measurements follow recording
creation and deletion independently of Activity retention. At R retained recordings per hour for H hours, the fields
add at most 6RH populated integers and no extra rows. Each integer uses up to eight payload bytes plus record-header
overhead; actual page allocation and WAL usage vary with values and occupancy. There is no separate quality history,
duplicated text, new table or additional index.

Numeric quality limits and measurement availability are applied in the shared SQL candidate query before each
ordered stream's limit. Existing time and owner indexes bound searches and maintain chronological pagination;
recording files are not opened during filtering or detail lookup. Representative-volume query-plan tests check
time-index searches without a temporary sort. Numeric limits exclude unavailable measurements. The adjacent catalog
migration preserves every existing row, index and relationship and leaves historical measurements NULL, without
reading files or inferring old quality. SQLite may validate existing rows while adding the column constraints.
Normal startup validates only; existing catalogs are changed exclusively by the bundled Application Migrator.

### Receiver status alert history

The `receiver_health_incident` table retains the lifecycle of recent Receiver status alerts so a debug report that
includes the SQLite database also includes the issue name, affected scope, explanation, suggested next check, and
open or resolved times. Existing hourly statistics cannot reconstruct those alert-specific fields or their lifecycle.

Rows are written only when an alert opens, changes severity or title, or resolves. A healthy receiver writes zero rows
per hour. Even if an alert repeatedly clears and reopens, the table retains no more than 200 occurrences. Each row has
at most 9,048 bytes of bounded UTF-8 text plus integer, row, and unique-index overhead, so the retained raw text is
bounded below 1.8 MiB and normal usage is much smaller. Lifecycle changes update the same occurrence row, and the
oldest rows are deleted in the same background-writer transaction after the limit is exceeded.

The unique `(process_started_at_ms, occurrence_id)` index supports lifecycle upserts. The integer primary key supports
newest-first reads and pruning without another index. Representative-volume tests require `EXPLAIN QUERY PLAN` for
`ORDER BY id DESC LIMIT 200` to use the primary-key order without a temporary B-tree.

### Topic notification history and delivery (application format 79)

The notification service owns six bounded tables: topics, rules, destinations, topic memberships, alert messages,
and delivery attempts. It is independent of optional Activity collection and recording policy. Receiver callbacks
only offer detached observations to a 1,024-entry non-blocking queue. The alert worker alone matches rules and writes
SQLite. Slow network delivery never runs on a receiver callback or on that matching worker.

`notification_destination` stores one stable ID, display name, enabled state, connector name and bounded typed
configuration. Browser destinations contain only their own Web Push endpoint, subscription keys, management-token
hash and expiry state. Email destinations contain one address; Pushover destinations contain one user or group key.
A recipient is never represented by repurposing a browser endpoint or a hosted-service identifier. There are at
most 1,000 destinations, 256 topics and 512 rules. Administrator-owned destinations may route to hidden topics;
browser self-subscriptions and public alert history require topic visibility. Topic enablement controls matching,
and the master alert switch is independent of each connector's delivery switch.

The destination ID is the primary lookup key. The partial unique browser-token expression index supports exact
self-service ownership without exposing token hashes or recipient configuration through public responses.
`notification_membership(destination_id,topic_id)` owns each route once. Its reverse
`(topic_id,destination_id)` index supplies fanout for one matched topic without reading other topics or Activity.
Browser renewal preserves its destination and topic choices. An exact comparison of old subscription material
prevents a late expiry response from disabling a renewed browser. Editing a named recipient cancels its existing
unsent work before changing where new notifications go. Disabling a destination, removing its topic membership or
deleting it likewise cancels unsent work. Deleting it does not delete the message history.

An emitted alert stores one immutable message snapshot containing its rule/topic names, title, body and selected
popup action. Each chosen destination gets one small delivery row referencing that message. At R emitted alerts and
D destinations per alert per hour, this writes R messages and R × D delivery rows. The system retains the newest
2,000 messages plus messages protected by unsent work, at most 2,000 pending/retry deliveries, and at most 20,000
retained delivery rows and protected recipient rows. Unsent work expires after one hour; terminal delivery rows and
unprotected old messages are pruned by their existing bounds. Message source-call references, action fields and
recording readiness keep their existing ownership and do not add another notification queue or history stream.

One shared dispatcher owns retries, expiry and outcomes for SMTP, Pushover and Direct browser Web Push. Connector
workers use the same stored queue independently so a slow SMTP connection does not hold browser or Pushover sends.
The partial pending index leads with `(connector,next_at_ms,id)` for due work on one connector. The
`(destination_id,id)` index supports destination cleanup and latest operator-visible delivery outcomes. History
paging retains its topic/time index and message-primary-key seek; exact recording/Activity connections retain the
sparse source-call index. Provider acceptance means accepted for delivery, not proof that a person read the message.

The adjacent format-78-to-79 migration preserves topics, rules, message text/actions/source references, Direct IDs,
management ownership, topic choices, VAPID keys and pending Direct work. It replaces only the bounded destination,
membership and delivery tables and their indexes. The alert message b-tree and every Activity table/index remain
unchanged. Temporary workspace therefore follows bounded configuration/notification data, not retained Activity.
Delivery IDs and the allocator high-water mark survive, including when the old delivery table is empty.

Hosted subscriptions, registration credentials and temporary enrollment tables are retired. Pending hosted work is
cancelled locally; accepted historical outcomes remain identified as retired hosted delivery. Migration makes no
network request, cannot recall a notification already accepted by the old service, and never resends old hosted
messages through a newly configured connector. SMTP and Pushover begin disabled. Direct delivery retains its prior
enabled selection and private VAPID material. Existing configuration/history pair identity and both format markers
are updated only by the bundled Application Migrator. Runtime startup validates without migration or repair.

## Verification

Use existing tests for changed ownership, aggregation/duplicate suppression, bounded queries and actual access paths.
Check representative query plans when filters/indexes or high-volume reads change. Persisted-format changes follow
[Database Migration Contract](database-migration.md) for version/step/fixture, preservation and integrity/refusal tests;
query-only changes do not require repeating every migration route. Preserve CI's schema-drift guard.
Explain material storage/query tradeoffs and verification gaps with the change rather than adding a parallel framework.

### Configuration-independent activity ownership (format 63)

Receiver Activity and administrator configuration use separate matching SQLite files. Historical `receiver_channel`
and `radio_system` owners no longer reference configuration through foreign keys. Channel context is stored once
per historical owner, and Alias summaries retain their activity identity plus Alias and Alias List labels. Removing
configuration performs no history scan or purge. Receiver callbacks continue offering bounded work to the existing
background activity writer; no database, filesystem, UI, or network work enters the callback.

Scheduled retention owns detached data. Expired detailed rows and dependent buckets are removed first. Historical
owners and detached conventional/Alias/analog lifetime summaries become eligible only when expired, no longer
configured, and no retained descendants remain. Active configuration protects its lifetime totals. Independent
configuration and subscriber dictionaries are read through a read-only attachment; complete subscriber tuples,
not integer keys from the other file, resolve cross-store identity. Matcher changes advance the configured Alias
activity identity and reset boundary, while rename and route edits preserve them.

Eight targeted indexes support those new expiry candidates and descendant probes:

```sql
CREATE INDEX idx_receiver_channel_statistics_reset_retention ON receiver_channel_statistics_reset(reset_at_ms,configuration_id);
CREATE INDEX idx_receiver_channel_retention ON receiver_channel(last_seen_ms,id);
CREATE INDEX idx_alias_activity_retention ON alias_activity_summary(coalesce(last_evidence_ms,updated_at_ms),alias_id);
CREATE INDEX idx_conventional_summary_retention ON conventional_activity_summary(last_seen_ms,channel_id,frequency_hz,timeslot);
CREATE INDEX idx_alias_analog_retention ON alias_list_analog_activity_summary(last_seen_ms,alias_list_id,channel_configuration_id,protocol_code,assigned_talkgroup);
CREATE INDEX idx_trunked_radio_affiliation_channel ON trunked_radio_affiliation(channel_id);
CREATE INDEX idx_trunked_radio_presence_clear_channel ON trunked_radio_channel_presence_clear(channel_id);
CREATE INDEX idx_p25_wuid_assignment_observation_channel ON p25_wuid_assignment_observation_summary(last_channel_id) WHERE last_channel_id IS NOT NULL;
```

The first five index compact reset/owner/summary rows rather than detailed events. The remaining three have one entry
per existing affiliation, presence-clear, or channel-attributed assignment row. They add no observations or copied
names, and ordinary writes/retention maintain them on the existing background writer. At R new retained rows per
hour, time-retained indexes have at most 8,760 × R entries under maximum 365-day retention; owner/summary entries
follow the retained owner/context count and active configuration. Active lifetime summaries remain intentionally
protected. Query-plan tests require indexed expiry seeks and channel-first descendant probes, avoiding a scan of
all active history for each detached owner. Actual index widths and page occupancy determine disk growth; there is
no fixed bytes-per-row guarantee.

Fresh creation and the adjacent Application Migrator use the same exact role schemas and profile identity. Migration
rebuilds only compact owners/summaries, extracts configuration, and adds these indexes; retained detailed-event pages
and indexes remain in their original file. Startup validates both exact fingerprints and their shared identity before
enabling WAL. It never repairs, creates a missing companion, or finishes an interrupted activation.


`receiver_channel_statistics_reset` stores an explicit saved-channel UUID and reset time. Clearing a channel writes
that marker and removes its observed owner/history without inserting a fabricated observation or advancing its
first-seen time. Fresh reception begins a real owner at its observation time. Scheduled retention expires reset
markers only when their configuration is gone and their reset time is older than the selected cutoff; active
configuration keeps its boundary. The cutoff index has one entry per explicit reset marker, with no event copies.


### Explicit Activity encryption state (application format 69)

Detailed `receiver_activity_event` rows store one integer `encryption_state`: 0 unknown, 1 clear, or 2 encrypted.
It replaces the binary `encrypted` field without adding a table, row, retained evidence stream, or per-call registry.
Absence of encryption evidence never establishes clear status. Algorithm and key fields remain optional,
independently validated details. Exact-call updates enrich status or details without recounting the call.

The adjacent Application Migrator preserves every event ID, child relationship, allocator, configuration row and
summary counter. Existing positive flags and explicitly encrypted event subtypes retain encrypted status; other
historical negative flags become unknown because they do not prove clear reception. The migration reconstructs no
missing evidence and deletes no Activity. New reception uses the existing shared call-state model.

Three existing partial encryption indexes retain their lookup columns with the `encryption_state = 2` predicate.
No index is added. Clear and unknown filters use the existing owner/time paths before bounded cursor paging.
The integer remains compact, with unchanged history growth and retention. Migration reuses the format-59-to-60
guarded constraint-update procedure and a native column rename, preserving the event table and unaffected indexes.
It updates only encryption values needing conversion and replaces the three encryption indexes and resolved view.
Planner statistics sample only those indexes. Rollback journals, index growth and index-build sorting still require
temporary workspace; capacity planning budgets that separately from recovery copies and the free-space margin.
SQLite work remains on the bounded background writer; callbacks publish detached status without waiting for storage.

### Call-owned P25 voice updates (application format 70)

New P25 voice tracker observations enrich one accepted `CALL` through its existing exact process-local token.
The first tracker broadcast supplies a full immutable snapshot even when the start facts are unchanged; later
material changes and completion supply updates. The original event ID, start time and source-call UUID remain
stable. Source and target qualification, observed working addresses, patch members, compatible missing RF/site
context, encryption and final duration belong to that existing call. Conflicting owners, resources or qualified
participants cannot reattribute it. Newer full snapshots own current facts; delayed final timing can fill a missing
duration without restoring stale metadata.

The existing bounded writer receipts retain accepted facts and a separate observation clock for directory,
relationship and Alias freshness. These metadata updates create no additional call or signaling credit. Raw
voice `ACTIVE` observations no longer enter statistics; data channel activity, grants and independent signaling
keep their existing paths. Recording, streaming, notification and live diagnostic observers remain independent.

The adjacent semantic migration preserves every historical row, child, reference, counter, allocator, index b-tree
and planner statistic. It changes only the format metadata, without scanning or rewriting retained history. It
does not infer old call associations, subtract old Active counts or compact the file. Existing retention frees
expired pages for reuse. No table, column, index or persisted call registry is added, and runtime startup remains
validation-only.

### Carrier BSI (application format 73)

`p25_site_bsi` stores the confirmed callsign and nullable last actual BSI reception time for one saved site,
frequency and source (0 control announcement, 1 voice reception). Generic channel activity cannot supply this time
or distinguish the sources. Repeated BSI updates its existing record; it adds no per-message or hourly history.
Unknown reception times remain NULL. Fresh/Historical is a display calculation with a one-hour freshness window;
aging alone never erases the learned name.

There are at most two rows per learned frequency per retained saved-site owner. New rows per hour equal newly
learned frequency/source pairs, rather than BSI message rate; a fixed inventory stops growing. Each row has three
integer key fields, at most eight callsign characters and one optional timestamp, roughly 40 bytes of payload plus
SQLite record/page overhead. The WITHOUT ROWID primary key is the only index, and serves the bounded frequency-page
lookup as `SEARCH p25_site_bsi USING PRIMARY KEY (channel_id=? AND frequency_hz=?)`. No retained call scan is needed.
Site deletion/retention cascades to BSI; frequency and summary clears explicitly remove it. Ordinary detailed-event
retention is independent. Writes use the existing background writer and never run on decoder callbacks.

The adjacent migration rewrites only the two compact channel tables while removing duplicated callsign columns,
transfers known BSI-tag times without guessing missing ones, and renames CWID tags and the bundled Alias icon to BSI.
It preserves call tables, their indexes and planner statistics. Admitted paired upgrades containing only this step
and bounded configuration changes reserve eight times the allocated pages of the four affected channel/tag tables
and their indexes, plus twice the configuration footprint, 64 MiB settings/schema slack and twice any existing
Activity journal/WAL bytes. This operational allowance covers changed-page rollback/COW, new BSI and tag rows, and
the ordered-insert sort; the separate 5 GiB free-space headroom is unchanged. Each named `dbstat` equality selects
that compact b-tree before traversing its pages, including overflow. It does not visit detailed-event or unrelated
index pages, count historical rows, or create another database copy. Plans with genuine history conversions or
unavailable page statistics retain the conservative complete-pair allowance. Tests cover exact prior/current
signatures, preservation, rollback/retry, source separation, stale/cached/blank evidence, indexed owner/frequency
lookup, compact-inventory growth and independence from detailed-event growth.


### P25 denial reasons (application format 74)

Detailed `receiver_activity_event` rows carry nullable `denial_reason_code` (the transmitted 0–255 integer) and
`denial_reason_vendor_specific` (0 standard, 1 vendor-specific). The pair belongs to the same denial event; neither
an action label nor a summary can preserve it. The display resolves a readable reason from these two facts. Both
remain NULL on older entries and other event kinds. There is no extra event, text copy, table or reason index.

At R retained detailed events per hour the maximum 365-day setting retains at most 8,760R pairs of fields.
New non-denial records add approximately two record-header bytes; a populated pair adds the raw reason payload
(usually one or two bytes) while SQLite's 0/1 flag encoding needs no payload. Record-header expansion and page fill
can add overhead. Existing rows are not rewritten merely to materialize NULLs. No speculative reason filtering index
is added: current owner/time indexes serve the same bounded Activity pages and pruning deletes the fields with their
parent. The writer receives detached scalar facts on the existing background queue; no database lookup or write is
added to receiver callbacks.

The adjacent migration first normalizes a creation-only table-header clause through the existing guarded,
layout-preserving helper, then appends the two nullable INTEGER columns natively without new CHECKs. Their exact
authoritative checks are installed through that same unchanged-layout guard before the transaction can commit.
Every historical record reads NULL for both appended fields and therefore satisfies both new checks. This reaches
the same physical columns and persisted constraints as native checked additions without their implicit full-history
quick_check passes. The existing resolved view is extended. No event or index pages are rewritten or scanned. The small schema
rollback pages and existing configuration allowance own the temporary workspace; no full history copy or additional
recovery backup is required. Tests cover exact source/target fingerprints, preserved event/index root pages,
transactional rollback and unchanged-source retry, old NULL values, paired-value constraints and SQLite integrity.


### P25 regroup type (application format 75)

The existing current and summary P25 site patch rows each store one integer `regroup_type`. Its values are 0 unknown,
1 two-way patch, or 2 one-way simulselect. Those meanings come from decoded regroup commands. Existing historical rows remain
unknown because their previous fields did not retain the distinction. Membership, ownership, times and counters keep
their meanings. There is no new history stream, table or index, and ordinary site retention continues to own the rows.

Each retained group adds one small integer field to its current and summary records. Native column additions retain
table/index pages and avoid an Activity-history rewrite. Constraint validation may read the two compact patch tables.
Temporary workspace covers schema rollback pages and the existing bounded configuration allowance, with free-space
headroom budgeted separately. The adjacent migration preserves rows and supports transactional rollback and retry.
Queries retain the existing saved-channel and group keys. Decoder callbacks continue handing off to the existing
bounded background writer without database work.
