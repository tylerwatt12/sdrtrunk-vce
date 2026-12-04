/* Copyright (C) 2026 Dennis Sheirer. Licensed under GPL-3.0-or-later. */
package io.github.dsheirer.alias;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.dsheirer.alias.id.AliasID;
import io.github.dsheirer.alias.id.dcs.Dcs;
import io.github.dsheirer.alias.id.esn.Esn;
import io.github.dsheirer.alias.id.radio.Radio;
import io.github.dsheirer.alias.id.radio.RadioRange;
import io.github.dsheirer.alias.id.radio.P25Subscriber;
import io.github.dsheirer.alias.id.status.UnitStatusID;
import io.github.dsheirer.alias.id.status.UserStatusID;
import io.github.dsheirer.alias.id.talkgroup.StreamAsTalkgroup;
import io.github.dsheirer.alias.id.talkgroup.Talkgroup;
import io.github.dsheirer.alias.id.talkgroup.TalkgroupRange;
import io.github.dsheirer.alias.id.tone.TonesID;
import io.github.dsheirer.identifier.tone.AmbeTone;
import io.github.dsheirer.identifier.tone.Tone;
import io.github.dsheirer.identifier.tone.ToneSequence;
import io.github.dsheirer.module.decode.dcs.DCSCode;
import io.github.dsheirer.protocol.Protocol;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Reader;
import java.io.Writer;
import java.util.*;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;

/** Fixed configuration-only CSV formats. No database IDs, credentials, or activity data. */
public final class AliasTransferCsv
{
    public enum Format { VCE, RADIOREFERENCE }
    /**
     * Import requests are still bounded as untrusted administrator input.  This is deliberately independent of
     * export size: database-backed exports use {@link StreamingWriter} and have no row or byte ceiling.
     */
    public static final int MAX_BYTES = 128 * 1024 * 1024;
    public static final int MAX_IMPORT_ROWS = 100_000;
    public static final List<String> VERSION_3_HEADERS = List.of("format_version", "alias_list", "name", "description", "group",
        "color", "icon", "matcher_type", "protocol", "value", "minimum", "maximum", "text", "tones",
        "home_wacn", "home_system_id", "subscriber_id",
        "record_enabled", "scan_lists", "streaming_destinations", "stream_as_talkgroup");
    public static final List<String> HEADERS = java.util.stream.Stream.concat(VERSION_3_HEADERS.stream(),
        java.util.stream.Stream.of("record_mbe", "transcribe_recordings")).toList();
    public static final List<String> VERSION_2_HEADERS = List.of("format_version", "alias_list", "name",
        "description", "group", "color", "icon", "matcher_type", "protocol", "value", "minimum", "maximum",
        "text", "tones", "record_enabled", "scan_lists", "streaming_destinations", "stream_as_talkgroup");
    public static final List<String> VERSION_1_HEADERS = List.of("format_version", "name", "description", "group",
        "color", "icon", "matcher_type", "protocol", "value", "minimum", "maximum", "text", "tones",
        "record_enabled", "scan_lists", "streaming_destinations", "stream_as_talkgroup");
    public static final List<String> RR_HEADERS = List.of("Decimal", "Hex", "Alpha Tag", "Mode", "Description",
        "Tag", "Category");
    private static final ObjectMapper JSON = new ObjectMapper();

    private AliasTransferCsv() {}

    public static List<AliasImportService.Input> read(String csv, Format format, AliasListDefinition list)
    {
        if(csv == null || csv.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_BYTES)
            throw new IllegalArgumentException("CSV exceeds " + (MAX_BYTES / (1024 * 1024)) + " MiB");
        return read(new StringReader(csv), format, list);
    }

    /** Parses a caller-size-bounded character stream without first copying the complete CSV into a String. */
    public static List<AliasImportService.Input> read(Reader reader, Format format, AliasListDefinition list)
    {
        Objects.requireNonNull(reader, "CSV reader cannot be null");
        List<AliasImportService.Input> rows = new ArrayList<>();
        try(CSVParser parser = CSVFormat.RFC4180.builder().setHeader().setSkipHeaderRecord(true).get()
            .parse(new BomStrippingReader(reader)))
        {
            List<String> expected = format == Format.VCE ? HEADERS : RR_HEADERS;
            boolean version1 = format == Format.VCE && parser.getHeaderNames().equals(VERSION_1_HEADERS);
            boolean version3 = format == Format.VCE && parser.getHeaderNames().equals(VERSION_3_HEADERS);
            boolean version2 = format == Format.VCE && parser.getHeaderNames().equals(VERSION_2_HEADERS);
            if(!parser.getHeaderNames().equals(expected) && !version1 && !version2 && !version3)
                throw new IllegalArgumentException("CSV columns do not match a " +
                    (format == Format.VCE ? "VCE alias" : "RadioReference talkgroup") +
                    " export. Keep the exported header row unchanged and save as comma-separated CSV.");
            for(CSVRecord row: parser)
            {
                if(rows.size() >= MAX_IMPORT_ROWS)
                    throw new IllegalArgumentException(
                        "CSV must contain at most 100,000 aliases. Split it into smaller files and try again");
                try
                {
                    if(!row.isConsistent()) throw new IllegalArgumentException("Column count does not match header");
                    if(format == Format.RADIOREFERENCE)
                    {
                        Protocol protocol = switch(list.getFamily())
                        {
                            case P25 -> Protocol.APCO25;
                            case DMR -> Protocol.DMR;
                            case NXDN -> Protocol.NXDN;
                            default -> throw new IllegalArgumentException("RadioReference talkgroups require a P25, DMR, or NXDN list");
                        };
                        String mode = row.get("Mode");
                        if(!Set.of("A", "D", "T", "M", "AE", "Ae", "DE", "De", "TE", "Te").contains(mode))
                            throw new IllegalArgumentException("Unsupported RadioReference Mode");
                        Alias alias = new Alias(row.get("Alpha Tag"));
                        alias.setDescription(row.get("Description"));
                        alias.setGroup(row.get("Category"));
                        alias.setMatchIdentifier(new Talkgroup(protocol, Integer.parseInt(row.get("Decimal"))));
                        rows.add(new AliasImportService.Input(alias, true, true, mode.endsWith("E"), null, null, null));
                    }
                    else
                    {
                        String requiredVersion = version1 ? "1" : version2 ? "2" : version3 ? "3" : "4";
                        if(!row.get("format_version").equals(requiredVersion))
                            throw new IllegalArgumentException("Unsupported format_version");
                        String sourceAliasList = version1 ? null : optional(unescape(row.get("alias_list")));
                        if(!version1 && (sourceAliasList == null || sourceAliasList.isBlank() || sourceAliasList.length() > 256))
                            throw new IllegalArgumentException("alias_list is empty or exceeds 256 characters");
                        Alias alias = new Alias(unescape(row.get("name")));
                        alias.setDescription(optional(unescape(row.get("description"))));
                        alias.setGroup(optional(unescape(row.get("group"))));
                        alias.setIconName(optional(unescape(row.get("icon"))));
                        alias.setColor(Integer.parseInt(row.get("color")));
                        alias.setMatchIdentifier(matcher(row));
                        Map<String,String> canonical = fields(alias, sourceAliasList, List.of(), List.of());
                        for(String column: List.of("matcher_type", "protocol", "value", "minimum", "maximum", "text",
                            "tones", "home_wacn", "home_system_id", "subscriber_id"))
                        {
                            String submitted = !row.isMapped(column) ? "" :
                                column.equals("text") ? unescape(row.get(column)) : row.get(column);
                            if(!canonical.get(column).equals(submitted))
                                throw new IllegalArgumentException("Noncanonical or inapplicable matcher field: " + column);
                        }
                        alias.setRecordable(bool(row.get("record_enabled"), "record_enabled"));
                        if(!version1 && !version2 && !version3)
                        {
                            alias.setRecordMbe(bool(row.get("record_mbe"), "record_mbe"));
                            alias.setTranscribeRecordings(bool(row.get("transcribe_recordings"), "transcribe_recordings"));
                        }
                        if(!row.get("stream_as_talkgroup").isEmpty())
                        {
                            int id = Integer.parseInt(row.get("stream_as_talkgroup"));
                            if(id < StreamAsTalkgroup.MINIMUM_VALUE || id > StreamAsTalkgroup.MAXIMUM_VALUE)
                                throw new IllegalArgumentException("Invalid stream_as_talkgroup");
                            alias.setStreamTalkgroupAlias(new StreamAsTalkgroup(id));
                        }
                        rows.add(new AliasImportService.Input(alias, false, true, false,
                            names(row.get("scan_lists")), names(row.get("streaming_destinations")), sourceAliasList));
                    }
                }
                catch(Exception exception)
                {
                    throw new IllegalArgumentException("CSV row " + (row.getRecordNumber() + 1) + ": " + exception.getMessage(), exception);
                }
            }
        }
        catch(java.io.IOException | java.io.UncheckedIOException exception)
        {
            throw new IllegalArgumentException("Invalid CSV: check quoting and record structure", exception);
        }
        if(rows.isEmpty()) throw new IllegalArgumentException("Select a CSV containing at least one alias");
        Set<String> sourceLists = rows.stream().map(AliasImportService.Input::sourceAliasList)
            .filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        if(sourceLists.size() > 1)
            throw new IllegalArgumentException("VCE CSV rows must identify one source alias_list");
        return List.copyOf(rows);
    }

    private static final class BomStrippingReader extends java.io.PushbackReader
    {
        private boolean mStarted;

        private BomStrippingReader(Reader reader)
        {
            super(reader, 1);
        }

        @Override
        public int read(char[] buffer, int offset, int length) throws java.io.IOException
        {
            if(!mStarted)
            {
                mStarted = true;
                int first = super.read();

                if(first >= 0 && first != '\uFEFF')
                {
                    unread(first);
                }
            }

            return super.read(buffer, offset, length);
        }

        @Override
        public int read() throws java.io.IOException
        {
            char[] value = new char[1];
            return read(value, 0, 1) < 0 ? -1 : value[0];
        }
    }

    private static AliasID matcher(CSVRecord row)
    {
        Protocol protocol = row.get("protocol").isEmpty() ? null : Protocol.valueOf(row.get("protocol"));
        return switch(row.get("matcher_type"))
        {
            case "P25_SUBSCRIBER_IDENTITY" -> new P25Subscriber(hexInteger(row, "home_wacn", 5),
                hexInteger(row, "home_system_id", 3), integer(row, "subscriber_id"));
            case "TALKGROUP" -> new Talkgroup(protocol, integer(row, "value"));
            case "TALKGROUP_RANGE" -> new TalkgroupRange(protocol, integer(row, "minimum"), integer(row, "maximum"));
            case "RADIO_ID" -> new Radio(protocol, integer(row, "value"));
            case "RADIO_ID_RANGE" -> new RadioRange(protocol, integer(row, "minimum"), integer(row, "maximum"));
            case "STATUS" -> { UserStatusID id = new UserStatusID(); id.setStatus(integer(row, "value")); yield id; }
            case "UNIT_STATUS" -> { UnitStatusID id = new UnitStatusID(); id.setStatus(integer(row, "value")); yield id; }
            case "DCS" -> { Dcs id = new Dcs(); id.setDCSCode(DCSCode.valueOf(row.get("text"))); yield id; }
            case "ESN" -> { Esn id = new Esn(); id.setEsn(unescape(row.get("text"))); yield id; }
            case "TONES" -> {
                List<Tone> tones = new ArrayList<>();
                for(String value: row.get("tones").split(";", -1))
                {
                    String[] parts = value.split(":", -1);
                    if(parts.length != 2 || tones.size() >= 64) throw new IllegalArgumentException("Invalid tones");
                    int duration = Integer.parseInt(parts[1]);
                    AmbeTone tone = AmbeTone.valueOf(parts[0]);
                    if(duration < 1 || duration > 50 || !AmbeTone.ALL_VALID_TONES.contains(tone))
                        throw new IllegalArgumentException("Invalid tone or duration");
                    tones.add(new Tone(tone, duration));
                }
                yield new TonesID(new ToneSequence(tones));
            }
            default -> throw new IllegalArgumentException("Unsupported matcher_type");
        };
    }

    public static Map<String,String> fields(Alias alias, String aliasList, Collection<String> scans,
                                             Collection<String> streams)
    {
        Map<String,String> row = new LinkedHashMap<>();
        HEADERS.forEach(header -> row.put(header, ""));
        row.put("format_version", "4");
        row.put("alias_list", text(aliasList));
        row.put("name", text(alias.getName()));
        row.put("description", text(alias.getDescription()));
        row.put("group", text(alias.getGroup()));
        row.put("color", String.valueOf(alias.getColor()));
        row.put("icon", text(alias.getIconName()));
        row.put("record_enabled", String.valueOf(alias.isRecordable()));
        row.put("record_mbe", String.valueOf(alias.isRecordMbe()));
        row.put("transcribe_recordings", String.valueOf(alias.isTranscribeRecordings()));
        row.put("scan_lists", json(scans.stream().sorted().toList()));
        row.put("streaming_destinations", json(streams.stream().sorted().toList()));
        row.put("stream_as_talkgroup", alias.getStreamTalkgroupAlias() == null ? "" :
            String.valueOf(alias.getStreamTalkgroupAlias().getValue()));
        AliasID id = alias.getMatchIdentifier();
        row.put("matcher_type", id.getType().name());
        switch(id)
        {
            case P25Subscriber value -> {
                row.put("home_wacn", String.format(Locale.ROOT, "%05X", value.getHomeWacn()));
                row.put("home_system_id", String.format(Locale.ROOT, "%03X", value.getHomeSystemId()));
                row.put("subscriber_id", Integer.toString(value.getSubscriberId()));
            }
            case TalkgroupRange value -> { row.put("protocol", value.getProtocol().name()); row.put("minimum", "" + value.getMinTalkgroup()); row.put("maximum", "" + value.getMaxTalkgroup()); }
            case Talkgroup value -> { row.put("protocol", value.getProtocol().name()); row.put("value", "" + value.getValue()); }
            case RadioRange value -> { row.put("protocol", value.getProtocol().name()); row.put("minimum", "" + value.getMinRadio()); row.put("maximum", "" + value.getMaxRadio()); }
            case Radio value -> { row.put("protocol", value.getProtocol().name()); row.put("value", "" + value.getValue()); }
            case UserStatusID value -> row.put("value", "" + value.getStatus());
            case UnitStatusID value -> row.put("value", "" + value.getStatus());
            case Dcs value -> row.put("text", value.getDCSCode().name());
            case Esn value -> row.put("text", text(value.getEsn()));
            case TonesID value -> row.put("tones", String.join(";", value.getToneSequence().getTones().stream()
                .map(tone -> tone.getAmbeTone().name() + ":" + tone.getDuration()).toList()));
            default -> throw new IllegalArgumentException("Unsupported matcher");
        }
        return row;
    }

    static List<String> identity(Alias alias)
    {
        Map<String,String> fields = fields(alias, "", List.of(), List.of());
        return List.of("matcher_type", "protocol", "value", "minimum", "maximum", "text", "tones", "home_wacn",
                "home_system_id", "subscriber_id").stream()
            .map(fields::get).toList();
    }

    public static String write(List<Map<String,String>> rows)
    {
        try
        {
            StringWriter writer = new StringWriter();
            try(StreamingWriter csv = streamingWriter(writer))
            {
                for(Map<String,String> row: rows)
                {
                    csv.write(row);
                }
            }
            return writer.toString();
        }
        catch(java.io.IOException exception) { throw new IllegalArgumentException("Unable to write CSV", exception); }
    }

    /**
     * Opens a VCE CSV writer that emits each alias immediately.  Callers can target a buffered file writer so the
     * complete export is never accumulated in the Java heap.
     */
    public static StreamingWriter streamingWriter(Writer writer) throws java.io.IOException
    {
        return new StreamingWriter(writer);
    }

    public static final class StreamingWriter implements AutoCloseable
    {
        private static final Set<String> ESCAPED_TEXT_COLUMNS =
            Set.of("alias_list", "name", "description", "group", "icon", "text");
        private final CSVPrinter mPrinter;
        private final String[] mValues = new String[HEADERS.size()];
        private long mRowCount;

        private StreamingWriter(Writer writer) throws java.io.IOException
        {
            Objects.requireNonNull(writer, "CSV writer cannot be null").write('\uFEFF');
            mPrinter = new CSVPrinter(writer, CSVFormat.RFC4180.builder()
                .setHeader(HEADERS.toArray(String[]::new)).get());
        }

        public void write(Map<String,String> row) throws java.io.IOException
        {
            Objects.requireNonNull(row, "CSV row cannot be null");

            for(int index = 0; index < HEADERS.size(); index++)
            {
                String header = HEADERS.get(index);
                mValues[index] = ESCAPED_TEXT_COLUMNS.contains(header) ? escape(row.get(header)) :
                    text(row.get(header));
            }

            mPrinter.printRecord((Object[])mValues);
            mRowCount++;
        }

        public long rowCount()
        {
            return mRowCount;
        }

        public void flush() throws java.io.IOException
        {
            mPrinter.flush();
        }

        @Override
        public void close() throws java.io.IOException
        {
            mPrinter.close();
        }
    }

    private static int integer(CSVRecord row, String field) { return Integer.parseInt(row.get(field)); }
    private static int hexInteger(CSVRecord row, String field, int width)
    {
        String value = row.get(field);
        if(value.length() != width || !value.matches("[0-9A-F]{" + width + "}"))
        {
            throw new IllegalArgumentException(field + " must be " + width +
                " uppercase hexadecimal digits");
        }
        return Integer.parseInt(value, 16);
    }
    private static boolean bool(String value, String field)
    {
        if(!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) throw new IllegalArgumentException(field + " must be true or false");
        return Boolean.parseBoolean(value);
    }
    public static List<String> names(String value)
    {
        if(value.isEmpty()) return List.of();
        try
        {
            var tree = JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value);
            if(!tree.isArray()) throw new IllegalArgumentException("Names must be a JSON array");
            for(var element: tree) if(!element.isTextual()) throw new IllegalArgumentException("Assignment names must be strings");
            List<String> names = JSON.convertValue(tree, new TypeReference<List<String>>() {});
            if(names == null || names.size() > 500 || names.stream().anyMatch(name -> name == null || name.isBlank()) ||
                new HashSet<>(names).size() != names.size()) throw new IllegalArgumentException("Invalid or duplicate names");
            return List.copyOf(names);
        }
        catch(java.io.IOException exception) { throw new IllegalArgumentException("Names must be a JSON array, e.g. [\"Dispatch\"]"); }
    }
    private static String json(Object value)
    {
        try { return JSON.writeValueAsString(value); }
        catch(java.io.IOException exception) { throw new IllegalArgumentException(exception); }
    }
    private static String text(String value) { return value == null ? "" : value; }
    private static String optional(String value) { return value.isEmpty() ? null : value; }
    // VCE formats escape apostrophes as well as spreadsheet formulas so decoding is unambiguous.
    private static String escape(String value)
    {
        return value != null && !value.isEmpty() && "'=+-@\t\r\n".indexOf(value.charAt(0)) >= 0 ? "'" + value : text(value);
    }
    private static String unescape(String value) { return value.startsWith("'") ? value.substring(1) : value; }
}
