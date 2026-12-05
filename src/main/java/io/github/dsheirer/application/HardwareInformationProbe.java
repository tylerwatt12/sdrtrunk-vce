/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.application;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import oshi.ffm.SystemInfo;
import oshi.hardware.HWDiskStore;
import oshi.hardware.HWPartition;
import oshi.software.os.OSFileStore;

/**
 * Short-lived, read-only hardware discovery. The parent limits runtime and output and discards stderr.
 * Only explicitly selected facts are printed: never serialize OSHI objects (which include serials and paths).
 */
public final class HardwareInformationProbe
{
    private HardwareInformationProbe() {}

    public static void main(String[] arguments)
    {
        if(arguments.length != 1) return;
        try
        {
            var system = new SystemInfo();
            var hardware = system.getHardware();
            try { emit("cpu_model", hardware.getProcessor().getProcessorIdentifier().getName()); }
            catch(Exception | LinkageError ignored) { }
            try { emit("system_memory_bytes", hardware.getMemory().getTotal()); }
            catch(Exception | LinkageError ignored) { }
            try
            {
                // macOS's native total is installed capacity, including Apple unified memory. Elsewhere use
                // reported module capacities; an inaccessible SMBIOS provider must not turn usable RAM into DIMMs.
                long installed = System.getProperty("os.name", "").startsWith("Mac") ?
                    hardware.getMemory().getTotal() : hardware.getMemory().getPhysicalMemory().stream()
                        .mapToLong(memory -> memory.getCapacity()).reduce(0L, Math::addExact);
                emit("installed_memory_bytes", installed);
            }
            catch(Exception | LinkageError ignored) { }
            try
            {
                Path directory = existingDirectory(Path.of(arguments[0]));
                OSFileStore volume = volumeFor(directory, system.getOperatingSystem().getFileSystem().getFileStores());
                if(volume != null)
                {
                    emit("storage_filesystem", volume.getType());
                    List<HWDiskStore> disks = hardware.getDiskStores();
                    List<HWDiskStore> matched = disksForVolume(volume, disks);
                    List<HWDiskStore> backing = new ArrayList<>();
                    Set<String> visited = new HashSet<>();
                    for(HWDiskStore disk: matched) collectBackingDisks(disk, disks, visited, backing);
                    Set<String> models = new LinkedHashSet<>();
                    Set<String> types = new LinkedHashSet<>();
                    for(HWDiskStore disk: backing)
                    {
                        models.add(disk.getModel());
                        types.add(disk.getDiskType());
                    }
                    if(!models.isEmpty()) emit("storage_device_model", String.join(", ", models));
                    if(!types.isEmpty()) emit("storage_device_type", types.size() == 1 ? types.iterator().next() :
                        types.contains("Unknown") || types.contains("Virtual") ? "Unknown" : "Mixed");
                }
            }
            catch(Exception | LinkageError ignored) { }
        }
        catch(Exception | LinkageError ignored) { /* Unsupported platforms return no discovered fields. */ }
    }

    private static void emit(String key, Object value)
    {
        if(value == null) return;
        String safe = key.equals("cpu_model") ? ComputerInformation.safeCpuModel(String.valueOf(value)) :
            ComputerInformation.safeText(String.valueOf(value));
        if(!"Unavailable".equals(safe) && !"unknown".equalsIgnoreCase(safe) && !"0".equals(safe))
        {
            System.out.println(key + "=" + safe);
            System.out.flush(); // Preserve earlier fields if a later native query times out.
        }
    }

    private static Path existingDirectory(Path path) throws Exception
    {
        Path directory = path.toAbsolutePath().normalize();
        while(directory != null && !Files.isDirectory(directory)) directory = directory.getParent();
        if(directory == null) throw new IllegalArgumentException("No existing parent");
        return directory.toRealPath();
    }

    /** Use path components and the deepest matching mount, so /data-other never matches /data. */
    static OSFileStore volumeFor(Path directory, List<OSFileStore> volumes)
    {
        OSFileStore selected = null;
        int depth = -1;
        for(OSFileStore volume: volumes)
        {
            if(volume.getMount().isBlank()) continue;
            try
            {
                Path mount = Path.of(volume.getMount()).toAbsolutePath().normalize();
                if(directory.startsWith(mount) && mount.getNameCount() > depth)
                {
                    selected = volume;
                    depth = mount.getNameCount();
                }
            }
            catch(RuntimeException ignored) { }
        }
        return selected;
    }

    static List<HWDiskStore> disksForVolume(OSFileStore volume, List<HWDiskStore> disks)
    {
        List<HWDiskStore> result = new ArrayList<>();
        for(HWDiskStore disk: disks)
        {
            boolean match = sameDevice(volume.getVolume(), disk.getName()) ||
                sameDevice(volume.getLogicalVolume(), disk.getName());
            for(HWPartition partition: disk.getPartitions())
            {
                match |= sameDevice(volume.getVolume(), partition.getIdentification()) ||
                    sameDevice(volume.getLogicalVolume(), partition.getIdentification()) ||
                    sameMount(volume.getMount(), partition.getMountPoint());
            }
            if(match) result.add(disk);
        }
        return result;
    }

    private static boolean sameMount(String left, String right)
    {
        if(left == null || right == null || left.isBlank() || right.isBlank()) return false;
        try { return Path.of(left).toAbsolutePath().normalize().equals(Path.of(right).toAbsolutePath().normalize()); }
        catch(RuntimeException ignored) { return false; }
    }

    private static boolean sameDevice(String left, String right)
    {
        if(left == null || right == null || left.isBlank() || right.isBlank()) return false;
        if(left.equals(right)) return true;
        try { return Path.of(left).toRealPath().equals(Path.of(right).toRealPath()); }
        catch(Exception ignored) { return false; }
    }

    /** Follow OS-provided APFS/LVM/Storage Spaces relationships; never infer physical media from its bus/name. */
    static void collectBackingDisks(HWDiskStore disk, List<HWDiskStore> disks, Set<String> visited,
                                    List<HWDiskStore> result)
    {
        if(!visited.add(disk.getName())) return;
        var stores = disk.getBackingStores();
        if(stores.isEmpty() || stores.get().isEmpty())
        {
            result.add(disk);
            return;
        }
        boolean unresolved = false;
        for(String entry: stores.get())
        {
            boolean found = false;
            for(HWDiskStore candidate: disks)
            {
                boolean match = HWDiskStore.StoreKind.DISK.matches(entry) &&
                    HWDiskStore.StoreKind.DISK.nameOf(entry).equals(candidate.getName());
                if(HWDiskStore.StoreKind.PARTITION.matches(entry))
                    match |= candidate.getPartitions().stream().anyMatch(partition ->
                        HWDiskStore.StoreKind.PARTITION.nameOf(entry).equals(partition.getIdentification()));
                if(match)
                {
                    found = true;
                    collectBackingDisks(candidate, disks, visited, result);
                }
            }
            unresolved |= !found;
        }
        // Unknown/file-backed relationships retain the reported virtual device rather than claiming its host media.
        if(unresolved) result.add(disk);
    }
}
