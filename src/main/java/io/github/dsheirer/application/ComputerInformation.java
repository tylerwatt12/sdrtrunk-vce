/*
 * *****************************************************************************
 * Copyright (C) 2026 Dennis Sheirer
 * *****************************************************************************
 */
package io.github.dsheirer.application;

import io.github.dsheirer.database.SdrTrunkDatabasePath;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Allowlisted application and computer facts shared by administrator status and support reports. Static discovery
 * is lazy and cached; callers invoke snapshot only on their observer workers, never on receiver callbacks. No host,
 * account, serial, network identity, JVM arguments, or installation paths are exported.
 */
public final class ComputerInformation
{
    private static final String UNAVAILABLE = "Unavailable";
    private static final int MAXIMUM_TEXT_LENGTH = 256;
    private static final int MAXIMUM_COMMAND_BYTES = 16 * 1024;
    private static final long COMMAND_TIMEOUT_MILLISECONDS = 10_000;
    private static final ComputerInformation CURRENT = new ComputerInformation(new SystemProbe(),
        () -> ManagementFactory.getRuntimeMXBean().getUptime());
    private final Probe mProbe;
    private final LongSupplier mUptime;
    private volatile CachedDiscovery mHardware;

    ComputerInformation(Probe probe, LongSupplier uptime)
    {
        mProbe = probe;
        mUptime = uptime;
    }

    public static ComputerInformation current()
    {
        return CURRENT;
    }

    public Map<String,Object> snapshot()
    {
        return snapshot(SdrTrunkDatabasePath.getDatabasePath());
    }

    public Map<String,Object> snapshot(Path database)
    {
        return snapshot(database, false);
    }

    /** A user-requested support report may retry unavailable discovery without polling native hardware again. */
    public Map<String,Object> refresh(Path database)
    {
        return snapshot(database, true);
    }

    private Map<String,Object> snapshot(Path database, boolean refresh)
    {
        Path directory = database.toAbsolutePath().normalize().getParent();
        CachedDiscovery cached = mHardware;
        boolean sameDirectory = cached != null && cached.directory().equals(directory);
        if(!sameDirectory || refresh)
        {
            synchronized(this)
            {
                cached = mHardware;
                sameDirectory = cached != null && cached.directory().equals(directory);
                if(!sameDirectory || refresh)
                {
                    Discovery result = mProbe.hardware(directory);
                    Map<String,Object> facts = new LinkedHashMap<>(parseHardware(result.output()));
                    // Preserve independently successful earlier observations when a user-requested recheck fails.
                    if(sameDirectory)
                        cached.facts().forEach((key, value) -> {
                            if(UNAVAILABLE.equals(facts.get(key))) facts.put(key, value);
                        });
                    cached = new CachedDiscovery(directory, Map.copyOf(facts), discoveryStatus(result, facts));
                    mHardware = cached;
                }
            }
        }
        LinkedHashMap<String,Object> information = new LinkedHashMap<>(cached.facts());
        information.put("hardware_detection_status", cached.status());
        String osName = safeText(mProbe.property("os.name"));
        information.put("application", safeText(ApplicationInfo.getDisplayName()));
        information.put("version", safeText(ApplicationInfo.getVersion()));
        information.put("update_track", safeText(ApplicationInfo.getUpdateTrack()));
        information.put("update_build", safeText(ApplicationInfo.getUpdateBuild()));
        information.put("build_timestamp", safeText(ApplicationInfo.getBuildTimestamp()));
        information.put("operating_system", osName);
        information.put("operating_system_version", safeText(mProbe.property("os.version")));
        information.put("architecture", safeText(mProbe.property("os.arch")));
        information.put("processors_available", positive(mProbe.processors()));
        information.put("jvm_memory_limit_bytes", positive(mProbe.heapLimitBytes()));
        information.put("java_version", safeText(mProbe.property("java.version")));
        information.put("java_vendor", safeText(mProbe.property("java.vendor")));
        information.put("application_uptime_ms", Math.max(0L, mUptime.getAsLong()));
        return Map.copyOf(information);
    }

    private static String discoveryStatus(Discovery discovery, Map<String,Object> facts)
    {
        if(!"completed".equals(discovery.status())) return discovery.status();
        if(facts.values().stream().allMatch(UNAVAILABLE::equals)) return "unavailable";
        return facts.values().stream().anyMatch(UNAVAILABLE::equals) ? "partial" : "available";
    }

    private static final List<String> HARDWARE_TEXT_FIELDS = List.of(
        "cpu_model", "storage_device_model", "storage_device_type", "storage_filesystem");
    private static final List<String> HARDWARE_MEMORY_FIELDS = List.of(
        "installed_memory_bytes", "system_memory_bytes");

    static Map<String,Object> parseHardware(String output)
    {
        Map<String,String> supplied = new LinkedHashMap<>();
        if(output != null)
        {
            for(String line: output.split("\\R"))
            {
                int separator = line.indexOf('=');
                if(separator > 0) supplied.put(line.substring(0, separator), line.substring(separator + 1));
            }
        }
        Map<String,Object> facts = new LinkedHashMap<>();
        for(String key: HARDWARE_TEXT_FIELDS)
        {
            String value = supplied.get(key);
            facts.put(key, key.equals("cpu_model") ? safeCpuModel(value) : safeText(value));
        }
        String type = String.valueOf(facts.get("storage_device_type"));
        if(!List.of("SSD", "HDD", "Removable", "Virtual", "Mixed").contains(type))
            facts.put("storage_device_type", UNAVAILABLE);
        for(String key: HARDWARE_MEMORY_FIELDS) facts.put(key, positive(parsePositiveLong(supplied.get(key))));
        return Map.copyOf(facts);
    }

    static String safeText(String value)
    {
        if(value == null || value.isBlank()) return UNAVAILABLE;
        String text = value.strip();
        if(text.length() > MAXIMUM_TEXT_LENGTH || text.contains("/") || text.contains("\\") ||
            text.contains("@") || text.contains("://") || text.chars().anyMatch(Character::isISOControl))
        {
            return UNAVAILABLE;
        }
        return text;
    }

    static String safeCpuModel(String value)
    {
        if(value == null || value.length() > MAXIMUM_TEXT_LENGTH) return UNAVAILABLE;
        // Intel brand strings commonly end in "@ 2.40GHz". Permit that clock suffix without allowing addresses.
        String withoutClockMarker = value.replaceFirst("(?i)(?<=\\s)@(?=\\s*\\d+(?:\\.\\d+)?\\s*[GM]Hz\\s*$)", "");
        return UNAVAILABLE.equals(safeText(withoutClockMarker)) ? UNAVAILABLE : value.strip();
    }

    private static long parsePositiveLong(String value)
    {
        try
        {
            return Math.max(0L, Long.parseLong(value == null ? "" : value.strip()));
        }
        catch(NumberFormatException exception)
        {
            return 0;
        }
    }

    private static Object positive(long value)
    {
        return value > 0 ? value : UNAVAILABLE;
    }

    record Discovery(String output, String status) {}
    private record CachedDiscovery(Path directory, Map<String,Object> facts, String status) {}

    interface Probe
    {
        String property(String name);
        Discovery hardware(Path directory);
        int processors();
        long heapLimitBytes();
    }

    static final class SystemProbe implements Probe
    {
        @Override public String property(String name)
        {
            try { return System.getProperty(name); }
            catch(SecurityException exception) { return null; }
        }

        @Override public int processors() { return Runtime.getRuntime().availableProcessors(); }
        @Override public long heapLimitBytes() { return Runtime.getRuntime().maxMemory(); }

        @Override public Discovery hardware(Path directory)
        {
            Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
            return command(List.of(java.toString(), "--enable-native-access=ALL-UNNAMED",
                "-Dlogback.configurationFile=hardware-probe-logback.xml", "-cp", System.getProperty("java.class.path"),
                HardwareInformationProbe.class.getName(), directory.toString()), COMMAND_TIMEOUT_MILLISECONDS);
        }

        Discovery command(List<String> arguments, long timeoutMilliseconds)
        {
            Process process = null;
            AtomicReference<byte[]> output = new AtomicReference<>();
            Thread reader = null;
            String status = "unavailable";
            try
            {
                process = new ProcessBuilder(arguments).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                Process running = process;
                reader = new Thread(() -> {
                    try(InputStream stream = running.getInputStream())
                    {
                        ByteArrayOutputStream captured = new ByteArrayOutputStream();
                        byte[] chunk = new byte[1024];
                        int count;
                        while(captured.size() <= MAXIMUM_COMMAND_BYTES && (count = stream.read(chunk)) != -1)
                        {
                            captured.write(chunk, 0, count);
                            output.set(captured.toByteArray());
                        }
                    }
                    catch(Exception exception) { /* A failed probe cannot affect reception. */ }
                }, "computer information output");
                reader.setDaemon(true);
                reader.start();
                if(process.waitFor(timeoutMilliseconds, TimeUnit.MILLISECONDS))
                    status = process.exitValue() == 0 ? "completed" : "unavailable";
                else status = "timed_out";
            }
            catch(InterruptedException exception)
            {
                Thread.currentThread().interrupt();
            }
            catch(Exception exception) { /* Report discovery as unavailable. */ }
            finally
            {
                if(process != null && process.isAlive())
                {
                    // OSHI may be waiting for a platform utility. Release this helper's descendants as well.
                    List<ProcessHandle> descendants = process.descendants().toList();
                    descendants.reversed().forEach(ProcessHandle::destroyForcibly);
                    // Give the helper's process reaper a chance to collect children before terminating their parent.
                    try
                    {
                        java.util.concurrent.CompletableFuture.allOf(descendants.stream()
                            .map(ProcessHandle::onExit).toArray(java.util.concurrent.CompletableFuture[]::new))
                            .get(250, TimeUnit.MILLISECONDS);
                    }
                    catch(InterruptedException exception) { Thread.currentThread().interrupt(); }
                    catch(Exception ignored) { /* Termination has already been requested for every child. */ }
                    process.destroyForcibly();
                    try { process.waitFor(500, TimeUnit.MILLISECONDS); }
                    catch(InterruptedException exception) { Thread.currentThread().interrupt(); }
                }
                if(reader != null)
                {
                    try { reader.join(500); }
                    catch(InterruptedException exception) { Thread.currentThread().interrupt(); }
                }
            }
            byte[] bytes = output.get();
            if(bytes != null && bytes.length > MAXIMUM_COMMAND_BYTES) return new Discovery(null, "unavailable");
            return new Discovery(bytes == null ? null : new String(bytes, StandardCharsets.UTF_8), status);
        }
    }
}
