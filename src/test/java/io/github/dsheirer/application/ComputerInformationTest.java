/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.application;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ComputerInformationTest
{
    private static final long GIB = 1024L * 1024L * 1024L;
    private static final Path DATABASE = Path.of("build", "isolated", "sdrtrunk.sqlite");
    private static final String COMPLETE = "cpu_model=Example CPU\ninstalled_memory_bytes=17179869184\n" +
        "system_memory_bytes=16106127360\nstorage_device_model=Example NVMe\n" +
        "storage_device_type=SSD\nstorage_filesystem=ExampleFS\n";

    @Test void platformIndependentFactsDistinguishMemoryAndCacheOnlyTheHardware()
    {
        for(String os: List.of("Windows 10", "Mac OS X", "Linux", "FreeBSD", "Other OS"))
        {
            FakeProbe probe = new FakeProbe(os, COMPLETE, "completed");
            AtomicLong uptime = new AtomicLong(1000);
            var information = new ComputerInformation(probe, uptime::get);
            assertEquals(0, probe.calls);
            var first = information.snapshot(DATABASE);
            assertEquals("Example CPU", first.get("cpu_model"));
            assertEquals(16 * GIB, first.get("installed_memory_bytes"));
            assertEquals(15 * GIB, first.get("system_memory_bytes"));
            assertEquals(2 * GIB, first.get("jvm_memory_limit_bytes"));
            assertEquals("Example NVMe", first.get("storage_device_model"));
            assertEquals("SSD", first.get("storage_device_type"));
            assertEquals("available", first.get("hardware_detection_status"));
            uptime.set(2000);
            assertEquals(2000L, information.snapshot(DATABASE).get("application_uptime_ms"));
            assertEquals(1000L, first.get("application_uptime_ms"));
            assertEquals(1, probe.calls);
        }
    }

    @Test void partialOrFailedDiscoveryNeverSubstitutesHeapForRealRam()
    {
        var partial = new ComputerInformation(new FakeProbe("Linux", "system_memory_bytes=16106127360\n", "completed"), () -> 0L)
            .snapshot(DATABASE);
        assertEquals("Unavailable", partial.get("cpu_model"));
        assertEquals("Unavailable", partial.get("installed_memory_bytes"));
        assertEquals(15 * GIB, partial.get("system_memory_bytes"));
        assertEquals("partial", partial.get("hardware_detection_status"));
        var failed = new ComputerInformation(new FakeProbe("Other", null, "completed"), () -> -1L).snapshot(DATABASE);
        assertEquals("unavailable", failed.get("hardware_detection_status"));
        assertEquals("Unavailable", failed.get("installed_memory_bytes"));
        assertEquals(2 * GIB, failed.get("jvm_memory_limit_bytes"));
        assertEquals(0L, failed.get("application_uptime_ms"));
    }

    @Test void explicitReportRefreshRetriesFailuresAndRetainsEachEarlierSuccessfulField()
    {
        FakeProbe probe = new FakeProbe("Windows 10", "cpu_model=Example CPU\n", "timed_out");
        var information = new ComputerInformation(probe, () -> 0L);
        assertEquals("timed_out", information.snapshot(DATABASE).get("hardware_detection_status"));
        probe.results.add(new ComputerInformation.Discovery("installed_memory_bytes=17179869184\n", "completed"));
        var refreshed = information.refresh(DATABASE);
        assertEquals("Example CPU", refreshed.get("cpu_model"));
        assertEquals(16 * GIB, refreshed.get("installed_memory_bytes"));
        assertEquals(2, probe.calls);
        information.snapshot(DATABASE);
        assertEquals(2, probe.calls);
        // A different data volume must not inherit a previous disk's model, type, or cached memory results.
        probe.results.add(new ComputerInformation.Discovery(null, "unavailable"));
        assertEquals("Unavailable", information.snapshot(Path.of("build", "other", "sdrtrunk.sqlite")).get("cpu_model"));
    }

    @Test void cachedStatusRemainsReadableDuringAReportRefresh() throws Exception
    {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        FakeProbe probe = new FakeProbe("Linux", COMPLETE, "completed") {
            @Override public ComputerInformation.Discovery hardware(Path directory) {
                if(calls > 0) {
                    entered.countDown();
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                    catch(InterruptedException e) { throw new RuntimeException(e); }
                }
                return super.hardware(directory);
            }
        };
        var information = new ComputerInformation(probe, () -> 0L);
        information.snapshot(DATABASE);
        probe.results.add(new ComputerInformation.Discovery(COMPLETE, "completed"));
        Thread refresh = new Thread(() -> information.refresh(DATABASE));
        refresh.start();
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(1), () ->
                assertEquals("Example CPU", information.snapshot(DATABASE).get("cpu_model")));
        } finally { release.countDown(); refresh.join(2000); }
        assertFalse(refresh.isAlive());
    }

    @Test void helperDeadlinePreservesCompletedFieldsAndReapsItsProcess() throws Exception
    {
        var probe = new ComputerInformation.SystemProbe();
        var result = probe.command(childCommand(), 1500);
        assertEquals("timed_out", result.status());
        assertEquals("Delayed CPU", ComputerInformation.parseHardware(result.output()).get("cpu_model"));
        long pid = Long.parseLong(result.output().lines().filter(line -> line.startsWith("pid="))
            .findFirst().orElseThrow().substring(4));
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        long childPid = Long.parseLong(result.output().lines().filter(line -> line.startsWith("child_pid="))
            .findFirst().orElseThrow().substring(10));
        assertFalse(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false));
        assertEquals("unavailable", probe.command(List.of("nonexistent-hardware-command-3bc858"), 100).status());
    }

    private static List<String> childCommand() throws Exception
    {
        Path java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        return List.of(java.toString(), "-cp", Path.of(ComputerInformationTest.class.getProtectionDomain()
            .getCodeSource().getLocation().toURI()).toString(), DelayedHardwareOutput.class.getName());
    }

    public static final class DelayedHardwareOutput
    {
        public static void main(String[] arguments) throws Exception
        {
            if(arguments.length > 0) { Thread.sleep(20000); return; }
            Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString(),
                "-cp", System.getProperty("java.class.path"), DelayedHardwareOutput.class.getName(), "child")
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            System.out.println("cpu_model=Delayed CPU");
            System.out.println("pid=" + ProcessHandle.current().pid());
            System.out.println("child_pid=" + child.pid());
            System.out.flush();
            child.waitFor();
        }
    }

    @Test void allowlistRejectsPrivateMalformedAndUnsupportedValues()
    {
        var facts = ComputerInformation.parseHardware(COMPLETE + "hostname=private-host\nserial_number=private-serial\n" +
            "storage_device_model=/Users/person/private\nstorage_device_type=NVMe\ninstalled_memory_bytes=-10\n");
        assertEquals(6, facts.size());
        assertFalse(facts.toString().contains("private"));
        assertEquals("Unavailable", facts.get("storage_device_model"));
        assertEquals("Unavailable", facts.get("storage_device_type"));
        assertEquals("Unavailable", facts.get("installed_memory_bytes"));
        for(String value: List.of("/Users/person/private", "C:\\Users\\person", "https://private.example",
            "person@example.com", "line\nprivate", "a".repeat(257), "person@example.com @ 2.40GHz"))
        {
            assertEquals("Unavailable", ComputerInformation.safeText(value));
            assertEquals("Unavailable", ComputerInformation.safeCpuModel(value));
        }
        assertEquals("Intel(R) Core(TM) i5-6500T CPU @ 2.50GHz", ComputerInformation.safeCpuModel("Intel(R) Core(TM) i5-6500T CPU @ 2.50GHz"));
        assertEquals("Unavailable", ComputerInformation.safeCpuModel("CPU\t@ 2.40GHz"));
        assertEquals("Unavailable", ComputerInformation.parseHardware("system_memory_bytes=9999999999999999999999\n").get("system_memory_bytes"));
    }

    private static class FakeProbe implements ComputerInformation.Probe
    {
        final ArrayDeque<ComputerInformation.Discovery> results = new ArrayDeque<>();
        final String os;
        int calls;
        FakeProbe(String os, String output, String status) { this.os = os; results.add(new ComputerInformation.Discovery(output, status)); }
        @Override public String property(String name) { return name.equals("os.name") ? os : "test"; }
        @Override public ComputerInformation.Discovery hardware(Path directory) { calls++; return results.remove(); }
        @Override public int processors() { return 8; }
        @Override public long heapLimitBytes() { return 2 * GIB; }
    }
}
