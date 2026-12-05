/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.application;

import static org.junit.jupiter.api.Assertions.*;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import oshi.hardware.HWDiskStore;
import oshi.hardware.HWPartition;
import oshi.software.os.OSFileStore;

class HardwareInformationProbeTest
{
    @Test void choosesDeepestMountWithoutConfusingSiblingDirectories()
    {
        Path root = Path.of("build", "volumes").toAbsolutePath();
        OSFileStore outer = volume(root.toString(), "/dev/outer");
        OSFileStore inner = volume(root.resolve("data").toString(), "/dev/inner");
        assertSame(inner, HardwareInformationProbe.volumeFor(root.resolve("data/database"), List.of(inner,outer)));
        assertSame(outer, HardwareInformationProbe.volumeFor(root.resolve("data-other/database"), List.of(inner,outer)));
    }

    @Test void matchesMountedPartitionsAndDeviceAliasesWithoutChoosingAnotherDisk()
    {
        OSFileStore volume = volume(Path.of("build", "disk-volume").toAbsolutePath().toString(), "/dev/partition1");
        HWDiskStore other = disk("/dev/disk2", List.of(), Optional.empty());
        HWPartition partition = new HWPartition("/dev/partition1", "partition1", "test", "private-uuid", 10, 0, 0, volume.getMount());
        HWDiskStore correct = disk("/dev/disk1", List.of(partition), Optional.of(List.of()));
        assertEquals(List.of(correct), HardwareInformationProbe.disksForVolume(volume, List.of(other,correct)));
        assertTrue(HardwareInformationProbe.disksForVolume(volume("/network", "//server/share"), List.of(other,correct)).isEmpty());
    }

    @Test void followsLayeredBackingStoresAndDeduplicatesSharedPhysicalDevices()
    {
        HWDiskStore physical = disk("physical", List.of(new HWPartition("physical-part", "p", "test", "", 10,0,0,"")), Optional.of(List.of()));
        HWDiskStore layer = disk("layer", List.of(), Optional.of(List.of("partition:physical-part", "disk:physical")));
        List<HWDiskStore> results = new ArrayList<>();
        HardwareInformationProbe.collectBackingDisks(layer, List.of(layer,physical), new HashSet<>(), results);
        assertEquals(List.of(physical), results);
        HWDiskStore virtual = disk("virtual", List.of(), Optional.of(List.of("file:/private/image")));
        results.clear();
        HardwareInformationProbe.collectBackingDisks(virtual, List.of(virtual,physical), new HashSet<>(), results);
        assertEquals(List.of(virtual), results, "A file-backed virtual disk cannot claim the host's physical media");
    }

    private static OSFileStore volume(String mount, String device)
    { return proxy(OSFileStore.class, Map.of("getMount",mount,"getVolume",device,"getLogicalVolume","")); }
    private static HWDiskStore disk(String name, List<HWPartition> partitions, Optional<List<String>> backing)
    { return proxy(HWDiskStore.class, Map.of("getName",name,"getPartitions",partitions,"getBackingStores",backing)); }
    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Map<String,Object> values)
    {
        return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(self,method,args) -> {
            if(method.getName().equals("equals")) return self == args[0];
            if(method.getName().equals("hashCode")) return System.identityHashCode(self);
            if(method.getName().equals("toString")) return type.getSimpleName()+values.getOrDefault("getName","");
            return values.getOrDefault(method.getName(), "");
        });
    }
}
