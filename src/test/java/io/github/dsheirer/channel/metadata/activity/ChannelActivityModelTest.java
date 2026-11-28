/*
 * *****************************************************************************
 * Copyright (C) 2026 Dennis Sheirer
 * *****************************************************************************
 */
package io.github.dsheirer.channel.metadata.activity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dsheirer.alias.Alias;
import io.github.dsheirer.alias.AliasListDefinition;
import io.github.dsheirer.alias.AliasListFamily;
import io.github.dsheirer.alias.AliasModel;
import io.github.dsheirer.alias.id.AliasID;
import io.github.dsheirer.alias.id.radio.Radio;
import io.github.dsheirer.alias.id.talkgroup.Talkgroup;
import io.github.dsheirer.audio.call.AudioCallEvent;
import io.github.dsheirer.audio.call.AudioCallEventType;
import io.github.dsheirer.audio.call.AudioCallId;
import io.github.dsheirer.audio.call.AudioCallSnapshot;
import io.github.dsheirer.audio.call.CallEncryptionState;
import io.github.dsheirer.audio.call.CallLegId;
import io.github.dsheirer.audio.call.VoiceCallQuality;
import io.github.dsheirer.channel.metadata.ChannelMetadata;
import io.github.dsheirer.channel.quality.ControlChannelQualitySnapshot;
import io.github.dsheirer.channel.state.State;
import io.github.dsheirer.controller.channel.Channel;
import io.github.dsheirer.controller.channel.Channel.ChannelType;
import io.github.dsheirer.identifier.IdentifierCollection;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.Role;
import io.github.dsheirer.identifier.IdentifierUpdateNotification;
import io.github.dsheirer.identifier.IdentifierUpdateNotification.Operation;
import io.github.dsheirer.identifier.configuration.AliasListConfigurationIdentifier;
import io.github.dsheirer.identifier.configuration.FrequencyConfigurationIdentifier;
import io.github.dsheirer.identifier.decoder.ChannelStateIdentifier;
import io.github.dsheirer.identifier.alias.P25TalkerAliasIdentifier;
import io.github.dsheirer.metadata.site.ProtocolSiteMetadataEvent;
import io.github.dsheirer.metadata.site.SiteMetadataEvent;
import io.github.dsheirer.metadata.site.SiteMetadataSnapshot;
import io.github.dsheirer.module.decode.am.DecodeConfigAM;
import io.github.dsheirer.module.decode.config.DecodeConfiguration;
import io.github.dsheirer.module.decode.dmr.DecodeConfigDMR;
import io.github.dsheirer.module.decode.dmr.DMRChannelMode;
import io.github.dsheirer.module.decode.dmr.channel.DMRAbsoluteChannel;
import io.github.dsheirer.module.decode.dmr.telemetry.DMRNetworkConfigurationSnapshot;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.nxdn.DecodeConfigNXDN;
import io.github.dsheirer.module.decode.nxdn.channel.ChannelFrequency;
import io.github.dsheirer.module.decode.nxdn.channel.NXDNChannelLookup;
import io.github.dsheirer.module.decode.nxdn.telemetry.NXDNNetworkConfigurationSnapshot;
import io.github.dsheirer.module.decode.p25.identifier.channel.APCO25Channel;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25RadioIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.patch.APCO25PatchGroup;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25FullyQualifiedTalkgroupIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup;
import io.github.dsheirer.identifier.patch.PatchGroup;
import io.github.dsheirer.identifier.patch.PatchGroupIdentifier;
import io.github.dsheirer.identifier.talkgroup.FullyQualifiedTalkgroupIdentifier;
import io.github.dsheirer.identifier.talkgroup.TalkgroupIdentifier;
import io.github.dsheirer.module.decode.p25.phase1.DecodeConfigP25Conventional;
import io.github.dsheirer.module.decode.p25.phase1.DecodeConfigP25Phase1;
import io.github.dsheirer.module.decode.p25.phase1.message.P25FrequencyBand;
import io.github.dsheirer.module.decode.p25.telemetry.P25NetworkConfigurationSnapshot;
import io.github.dsheirer.preference.nowplaying.NowPlayingPreference;
import io.github.dsheirer.protocol.Protocol;
import io.github.dsheirer.source.config.SourceConfigTuner;
import io.github.dsheirer.source.tuner.channel.TunerChannelSource.ReceiverAssignment;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.Test;

class ChannelActivityModelTest
{
    @Test
    void quietReceiverChangesRefreshIdleConventionalRowsWithoutSynthesizingLifecycle() throws Exception
    {
        Channel first = trunkedChannel("North", "", "", new DecodeConfigAM(), 155_730_000L);
        Channel second = trunkedChannel("South", "", "", new DecodeConfigAM(), 155_730_000L);
        ChannelMetadata firstMetadata = new ChannelMetadata(null);
        ChannelMetadata secondMetadata = new ChannelMetadata(null);
        Object firstIncarnation = new Object();
        Object secondIncarnation = new Object();
        AtomicReference<List<ChannelActivityModel.ActiveChannel>> active = new AtomicReference<>(List.of(
            new ChannelActivityModel.ActiveChannel(first, List.of(firstMetadata), firstIncarnation,
                new ReceiverAssignment("receiver-a", 155_730_000L)),
            new ChannelActivityModel.ActiveChannel(second, List.of(secondMetadata), secondIncarnation,
                new ReceiverAssignment("receiver-b", 155_730_000L))));
        AtomicInteger receiverReads = new AtomicInteger();
        try(ChannelActivityModel model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {})))
        {
            model.setActiveChannelSupplier(() -> { receiverReads.incrementAndGet(); return active.get(); });
            assertTrue(awaitCondition(() -> conventionalReceiver(model, "North", "receiver-a") &&
                conventionalReceiver(model, "South", "receiver-b"), 2, TimeUnit.SECONDS));
            assertTrue(model.getConventionalTable().getLatestSnapshot().rows().stream()
                .allMatch(row -> State.IDLE.name().equals(row.status())), "idle squelch retains the allocated receiver");

            active.set(List.of(new ChannelActivityModel.ActiveChannel(first, List.of(firstMetadata), firstIncarnation,
                    new ReceiverAssignment("receiver-c", 155_730_000L)),
                new ChannelActivityModel.ActiveChannel(second, List.of(secondMetadata), secondIncarnation,
                    new ReceiverAssignment("receiver-b", 155_730_000L))));
            assertTrue(awaitCondition(() -> conventionalReceiver(model, "North", "receiver-c"),
                2, TimeUnit.SECONDS), "a same-frequency receiver move must update without metadata or lifecycle events");

            Object replacementIncarnation = new Object();
            active.set(List.of(new ChannelActivityModel.ActiveChannel(first, List.of(firstMetadata), replacementIncarnation,
                    new ReceiverAssignment("receiver-d", 155_730_000L)),
                new ChannelActivityModel.ActiveChannel(second, List.of(secondMetadata), secondIncarnation,
                    new ReceiverAssignment("receiver-b", 155_730_000L))));
            assertTrue(awaitCondition(() -> conventionalReceiver(model, "North", null), 2, TimeUnit.SECONDS),
                "a new incarnation cannot claim a previous incarnation's activity before its lifecycle event");
            run(model, () -> model.channelStarted(first, List.of(firstMetadata), replacementIncarnation));
            assertTrue(awaitCondition(() -> conventionalReceiver(model, "North", "receiver-d"), 2, TimeUnit.SECONDS));

            active.set(List.of(new ChannelActivityModel.ActiveChannel(first, List.of(firstMetadata), replacementIncarnation,
                    new ReceiverAssignment("receiver-d", 156_000_000L)),
                new ChannelActivityModel.ActiveChannel(second, List.of(secondMetadata), secondIncarnation,
                    new ReceiverAssignment("receiver-b", 155_730_000L))));
            assertTrue(awaitCondition(() -> conventionalReceiver(model, "North", null) &&
                conventionalReceiver(model, "South", "receiver-b"), 2, TimeUnit.SECONDS),
                "a receiver observed on another RF frequency cannot be attached to the old row");

            active.set(List.of());
            assertTrue(awaitCondition(() -> conventionalReceiver(model, "South", null), 2, TimeUnit.SECONDS));
            assertEquals(2, model.getConventionalTable().getLatestSnapshot().rows().size(),
                "receiver polling cannot synthesize channel stops from a temporary missing manager mapping");
            assertEquals(2, model.getTrackedActiveChannelCount());

            Channel pending = trunkedChannel("Pending", "", "", new DecodeConfigAM(), 156_000_000L);
            int beforePending = receiverReads.get();
            active.set(List.of(new ChannelActivityModel.ActiveChannel(pending, List.of(new ChannelMetadata(null)),
                new Object(), new ReceiverAssignment("receiver-pending", 156_000_000L))));
            assertTrue(awaitCondition(() -> receiverReads.get() > beforePending + 1, 2, TimeUnit.SECONDS));
            assertEquals(2, model.getConventionalTable().getLatestSnapshot().rows().size(),
                "receiver polling cannot synthesize a channel start before its lifecycle observation");
            run(model, () -> model.channelStopped(first));
            assertEquals(1, model.getConventionalTable().getLatestSnapshot().rows().size());
        }
    }

    @Test
    void trafficSlotsShareOnlyTheirAllocatedReceiverAndReleaseOrReuseClearsCurrentOwnership() throws Exception
    {
        long controlFrequency = 139_781_250L;
        long trafficFrequency = 139_968_750L;
        Channel parent = trunkedChannel("Control", "Bus", "Site", trunkedDmrConfig(), controlFrequency);
        Channel child = new Channel("Traffic", ChannelType.TRAFFIC);
        child.setDecodeConfiguration(new DecodeConfigDMR());
        child.setSystem("Bus");
        child.setSite("Site");
        SourceConfigTuner source = new SourceConfigTuner();
        source.setFrequency(trafficFrequency);
        child.setSourceConfiguration(source);
        Object parentIncarnation = new Object();
        Object firstChildIncarnation = new Object();
        var parentActive = new ChannelActivityModel.ActiveChannel(parent, List.of(), parentIncarnation,
            new ReceiverAssignment("control-receiver", controlFrequency));
        AtomicReference<List<ChannelActivityModel.ActiveChannel>> active = new AtomicReference<>(List.of(parentActive,
            new ChannelActivityModel.ActiveChannel(child, List.of(), firstChildIncarnation,
                new ReceiverAssignment("traffic-receiver", trafficFrequency))));
        DMRAbsoluteChannel slotOne = new DMRAbsoluteChannel(838, 1, trafficFrequency, 0);
        DMRAbsoluteChannel slotTwo = new DMRAbsoluteChannel(838, 2, trafficFrequency, 0);
        DMRAbsoluteChannel unallocated = new DMRAbsoluteChannel(1, 1, controlFrequency, 0);
        try(ChannelActivityModel model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {})))
        {
            model.setActiveChannelSupplier(active::get);
            run(model, () -> {
                model.trunkedTrafficEvent(parent, child, slotOne, 1, new IdentifierCollection(),
                    DecodeEventType.CALL_GROUP, controlFrequency);
                model.trunkedTrafficEvent(parent, child, slotTwo, 2, new IdentifierCollection(),
                    DecodeEventType.CALL_GROUP, controlFrequency);
                model.trunkedTrafficEvent(parent, null, unallocated, 1, new IdentifierCollection(),
                    DecodeEventType.CALL_GROUP, controlFrequency);
            });
            assertTrue(awaitCondition(() -> trafficRows(model).stream()
                    .filter(row -> row.frequencyHz() == trafficFrequency).count() == 2 &&
                trafficRows(model).stream().filter(row -> row.frequencyHz() == trafficFrequency)
                    .allMatch(row -> "traffic-receiver".equals(row.receiverIdentity())), 2, TimeUnit.SECONDS));
            assertTrue(trafficRows(model).stream().filter(row -> row.frequencyHz() == controlFrequency)
                .allMatch(row -> row.receiverIdentity() == null),
                "an unallocated grant at the control frequency still cannot claim the control receiver");
            assertTrue(model.getSnapshotSet().tables().stream().flatMap(table -> table.rows().stream())
                .anyMatch(row -> !ChannelActivityRow.Role.TRAFFIC.name().equals(row.role()) &&
                    "control-receiver".equals(row.receiverIdentity())));

            active.set(List.of(parentActive));
            run(model, () -> model.channelStopped(child));
            assertTrue(awaitCondition(() -> trafficRows(model).stream().allMatch(row -> row.receiverIdentity() == null),
                2, TimeUnit.SECONDS), "released rows must not inherit the parent's receiver");

            Object nextChildIncarnation = new Object();
            active.set(List.of(parentActive, new ChannelActivityModel.ActiveChannel(child, List.of(),
                nextChildIncarnation, new ReceiverAssignment("replacement-receiver", trafficFrequency))));
            run(model, () -> {
                model.channelStarted(child, List.of(), nextChildIncarnation);
                model.trunkedTrafficEvent(parent, child, slotOne, 1, new IdentifierCollection(),
                    DecodeEventType.CALL_GROUP, controlFrequency);
            });
            assertTrue(awaitCondition(() -> trafficRows(model).stream().anyMatch(row ->
                row.frequencyHz() == trafficFrequency && Integer.valueOf(1).equals(row.timeslot()) &&
                    "replacement-receiver".equals(row.receiverIdentity())), 2, TimeUnit.SECONDS));
            assertTrue(trafficRows(model).stream().filter(row -> row.frequencyHz() == trafficFrequency &&
                Integer.valueOf(2).equals(row.timeslot())).allMatch(row -> row.receiverIdentity() == null),
                "reusing a pooled child cannot relabel its previously released slot");
            active.set(List.of(new ChannelActivityModel.ActiveChannel(parent, List.of(), parentIncarnation, null),
                new ChannelActivityModel.ActiveChannel(child, List.of(), nextChildIncarnation, null)));
            assertTrue(awaitCondition(() -> model.getSnapshotSet().tables().stream()
                .flatMap(table -> table.rows().stream()).allMatch(row -> row.receiverIdentity() == null),
                2, TimeUnit.SECONDS), "missing or failed sources clear every current assignment");
        }
    }

    private static boolean conventionalReceiver(ChannelActivityModel model, String channelName, String receiver)
    {
        return model.getConventionalTable().getLatestSnapshot().rows().stream().anyMatch(row ->
            channelName.equals(row.channelName()) && java.util.Objects.equals(receiver, row.receiverIdentity()));
    }

    @Test
    void audioServingProofUsesOriginalCallSourceAndRawNetworkRatherThanCurrentConfiguration() throws Exception
    {
        var model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Conventional", "County", "Site", new DecodeConfigP25Conventional(), 155_730_000L);
        var firstSite = new io.github.dsheirer.module.decode.p25.P25SiteIdentity(0xBEE00, 0x348, 1, 1);
        channel.setP25SiteIdentity(firstSite);
        var source = new io.github.dsheirer.audio.call.CallLegSource(
            io.github.dsheirer.module.decode.DecoderType.P25_CONVENTIONAL, null, "Conventional", null, 0, firstSite,
            io.github.dsheirer.module.decode.traffic.TrunkedIdentityDomain.STANDARD,
            io.github.dsheirer.configuration.ChannelConfigurationPolicy.ChannelKind.CONVENTIONAL, false,
            "p25:bee00:348");
        var metadata = new ChannelMetadata(null);
        var callId = new AudioCallId(1, 1, 0);
        var identifiers = new IdentifierCollection(List.of(FrequencyConfigurationIdentifier.create(155_730_000L),
            io.github.dsheirer.module.decode.p25.identifier.APCO25Wacn.create(0xBEE00),
            io.github.dsheirer.module.decode.p25.identifier.APCO25System.create(0x348)));
        var snapshot = new AudioCallSnapshot(callId, null, null, identifiers, Set.of(),
            1_000, 1_100, 1, 1, 1_000, 0, true, false, CallEncryptionState.CLEAR, false,
            null, null, CallLegId.from(callId), source, null);
        try
        {
            run(model, () -> model.channelStarted(channel, List.of(metadata)));
            channel.setP25SiteIdentity(new io.github.dsheirer.module.decode.p25.P25SiteIdentity(0xABCDE, 0x456, 2, 2));
            run(model, () -> model.receiveAudioCallEvent(channel,
                new AudioCallEvent(AudioCallEventType.CALL_CREATED, snapshot, null, false, 0, 0)));
            var row = model.getConventionalTable().getRows().getFirst();
            assertEquals("p25:bee00:348", row.getServingSystemKey());
            assertEquals("p25:bee00:348", model.getConventionalTable().getLatestSnapshot().rows().getFirst().servingSystemKey());
            var conflict = new AudioCallSnapshot(callId, null, null, new IdentifierCollection(List.of(
                FrequencyConfigurationIdentifier.create(155_730_000L),
                io.github.dsheirer.module.decode.p25.identifier.APCO25Wacn.create(0xABCDE),
                io.github.dsheirer.module.decode.p25.identifier.APCO25System.create(0x456))), Set.of(),
                1_000, 1_200, 1, 1, 1_200, 0, true, false, CallEncryptionState.CLEAR, false,
                null, null, CallLegId.from(callId), source, null);
            run(model, () -> model.receiveAudioCallEvent(channel,
                new AudioCallEvent(AudioCallEventType.BURST_STARTED, conflict, null, false, 0, 0)));
            assertNull(row.getServingSystemKey());
            run(model, () -> model.receiveAudioCallEvent(channel,
                new AudioCallEvent(AudioCallEventType.BURST_STARTED, snapshot, null, false, 0, 0)));
            assertNull(row.getServingSystemKey(), "Conflicting original receiver facts remain unknown for this call");

            var linkedId = new AudioCallId(1, 2, 0);
            var linked = new AudioCallSnapshot(linkedId, callId, null, identifiers, Set.of(),
                1_000, 1_300, 1, 1, 1_000, 0, true, false, CallEncryptionState.CLEAR, false,
                null, null, snapshot.callLegId(), source, null);
            run(model, () -> model.receiveAudioCallEvent(channel,
                new AudioCallEvent(AudioCallEventType.CALL_CREATED, linked, null, false, 0, 0)));
            assertNull(row.getServingSystemKey(), "A linked storage chunk retains the physical leg's conflict");

            var nextId = new AudioCallId(1, 3, 0);
            var nextSource = new io.github.dsheirer.audio.call.CallLegSource(
                io.github.dsheirer.module.decode.DecoderType.P25_CONVENTIONAL, null, "Conventional", null, 0,
                channel.getP25SiteIdentity(), io.github.dsheirer.module.decode.traffic.TrunkedIdentityDomain.STANDARD,
                io.github.dsheirer.configuration.ChannelConfigurationPolicy.ChannelKind.CONVENTIONAL, false,
                "p25:abcde:456");
            var next = new AudioCallSnapshot(nextId, null, null, conflict.identifierCollection(), Set.of(),
                2_000, 2_100, 1, 1, 2_000, 0, true, false, CallEncryptionState.CLEAR, false,
                null, null, CallLegId.from(nextId), nextSource, null);
            run(model, () -> model.receiveAudioCallEvent(channel,
                new AudioCallEvent(AudioCallEventType.CALL_CREATED, next, null, false, 0, 0)));
            assertEquals("p25:abcde:456", row.getServingSystemKey(),
                "A new physical audio leg replaces the old conflict even when metadata teardown was dropped");

            row.clearCallDetails();
            row.captureServingSystemKey(null, false, true);
            var afterGrantId = new AudioCallId(1, 4, 0);
            var afterGrant = new AudioCallSnapshot(afterGrantId, null, null, next.identifierCollection(), Set.of(),
                3_000, 3_100, 1, 1, 3_000, 0, true, false, CallEncryptionState.CLEAR, false,
                null, null, CallLegId.from(afterGrantId), nextSource, null);
            run(model, () -> model.receiveAudioCallEvent(channel,
                new AudioCallEvent(AudioCallEventType.CALL_CREATED, afterGrant, null, false, 0, 0)));
            assertNull(row.getServingSystemKey(), "First audio binding preserves a freshly captured grant conflict");
        }
        finally { model.close(); }
    }

    @Test
    void grantGroupUpgradesRetainBothRolesAndCallContextWhileDifferentHomeStartsANewCall() throws Exception
    {
        for(boolean patchTarget: List.of(false, true))
        {
            var model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
            Channel parent = trunkedChannel("Control", "County", "Site", new DecodeConfigP25Phase1(), 851_012_500L);
            parent.setP25SiteIdentity(new io.github.dsheirer.module.decode.p25.P25SiteIdentity(0xBEE00, 0x348, 1, 1));
            APCO25Channel traffic = APCO25Channel.create(0, 459);
            traffic.setFrequencyBand(new P25FrequencyBand(0, 851_006_250L, -45_000_000L, 6_250L, 12_500, 1));
            var localSource = new APCO25Talkgroup(101, Role.FROM);
            var localTarget = APCO25Talkgroup.create(1234);
            var qualifiedSource = APCO25FullyQualifiedTalkgroupIdentifier.createFromWithLocalAddress(101, 0xABCDE, 0x456, 777);
            var qualifiedTarget = APCO25FullyQualifiedTalkgroupIdentifier.createToWithLocalAddress(1234, 0xABCDE, 0x456, 5678);
            Identifier<?> plainTarget = patchTarget ? APCO25PatchGroup.create(new PatchGroup(localTarget)) : localTarget;
            Identifier<?> fullTarget = patchTarget ? APCO25PatchGroup.create(new PatchGroup(qualifiedTarget)) : qualifiedTarget;
            try
            {
                run(model, () -> model.p25TrafficGrant(parent, null, traffic,
                    new IdentifierCollection(List.of(localSource, plainTarget)), DecodeEventType.CALL_GROUP, 1_000, 1_100));
                var row = model.getTables().get(1).getRows().stream()
                    .filter(candidate -> candidate.getRole() == ChannelActivityRow.Role.TRAFFIC).findFirst().orElseThrow();
                var quality = new VoiceCallQuality(50, 0, 0, 0, 2, 47);
                row.setVoiceQuality(new AudioCallId(1, 1, 1), quality);
                run(model, () -> model.p25TrafficGrant(parent, null, traffic,
                    new IdentifierCollection(List.of(qualifiedSource, fullTarget)), DecodeEventType.CALL_GROUP, 1_000, 1_200));
                assertSame(quality, row.getVoiceCallQuality(), "Same-local group enrichment is the existing call");
                assertEquals("p25:bee00:348", row.getServingSystemKey());
                assertEquals(qualifiedSource, row.getSource());
                assertEquals(qualifiedTarget, primaryGroup(row.getTarget()));

                run(model, () -> model.p25TrafficGrant(parent, null, traffic,
                    new IdentifierCollection(List.of(localSource, plainTarget)), DecodeEventType.CALL_GROUP, 1_000, 1_300));
                assertSame(quality, row.getVoiceCallQuality());
                assertEquals(qualifiedSource, row.getSource());
                assertSame(localSource, ((FullyQualifiedTalkgroupIdentifier)row.getSource()).getRecordingIdentifier());
                assertEquals(qualifiedTarget, primaryGroup(row.getTarget()));
                assertSame(localTarget, ((FullyQualifiedTalkgroupIdentifier)primaryGroup(row.getTarget())).getRecordingIdentifier());

                var differentHome = APCO25FullyQualifiedTalkgroupIdentifier.createToWithLocalAddress(1234, 0xABCDE, 0x456, 9012);
                Identifier<?> differentTarget = patchTarget ? APCO25PatchGroup.create(new PatchGroup(differentHome)) : differentHome;
                run(model, () -> model.p25TrafficGrant(parent, null, traffic,
                    new IdentifierCollection(List.of(qualifiedSource, differentTarget)), DecodeEventType.CALL_GROUP, 1_000, 1_400));
                assertNull(row.getVoiceCallQuality(), "The same local number cannot equate two known home groups");
                assertEquals(differentHome, primaryGroup(row.getTarget()));
            }
            finally { model.close(); }
        }
    }

    @Test
    void metadataGroupUpgradesAndAbbreviatedUpdatesPreserveBothRolesAndRetainedIdleIdentity() throws Exception
    {
        var model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Conventional", "County", "Site", new DecodeConfigP25Conventional(), 155_730_000L);
        var metadata = new ChannelMetadata(null);
        var localSource = new APCO25Talkgroup(101, Role.FROM);
        var localTarget = APCO25Talkgroup.create(1234);
        var fullSource = APCO25FullyQualifiedTalkgroupIdentifier.createFromWithLocalAddress(101, 0xABCDE, 0x456, 777);
        var fullTarget = APCO25FullyQualifiedTalkgroupIdentifier.createToWithLocalAddress(1234, 0xABCDE, 0x456, 5678);
        try
        {
            run(model, () -> {
                model.channelStarted(channel, List.of(metadata));
                metadata.receive(new IdentifierUpdateNotification(localSource, Operation.ADD, 0));
                metadata.receive(new IdentifierUpdateNotification(localTarget, Operation.ADD, 0));
                metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.CALL, Operation.ADD, 0));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
            });
            var row = model.getConventionalTable().getRows().getFirst();
            var quality = new VoiceCallQuality(50, 0, 0, 0, 2, 47);
            row.setVoiceQuality(new AudioCallId(1, 1, 1), quality);
            run(model, () -> {
                metadata.receive(new IdentifierUpdateNotification(fullSource, Operation.ADD, 0));
                metadata.receive(new IdentifierUpdateNotification(fullTarget, Operation.ADD, 0));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
            });
            assertSame(quality, row.getVoiceCallQuality());
            assertEquals(fullSource, row.getSource());
            assertEquals(fullTarget, row.getTarget());
            assertNull(row.getServingSystemKey(), "Metadata alone does not invent receiving-system proof");
            run(model, () -> {
                metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.IDLE, Operation.ADD, 0));
                metadata.receive(new IdentifierUpdateNotification(localSource, Operation.ADD, 0));
                metadata.receive(new IdentifierUpdateNotification(localTarget, Operation.ADD, 0));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
            });
            assertEquals(State.IDLE, row.getState());
            assertEquals(fullSource, row.getSource());
            assertEquals(fullTarget, row.getTarget());
            assertSame(localSource, ((FullyQualifiedTalkgroupIdentifier)row.getSource()).getRecordingIdentifier());
            assertSame(localTarget, ((FullyQualifiedTalkgroupIdentifier)row.getTarget()).getRecordingIdentifier());
            assertSame(quality, row.getVoiceCallQuality());
        }
        finally { model.close(); }
    }

    private static TalkgroupIdentifier primaryGroup(Identifier<?> identifier)
    {
        return identifier instanceof PatchGroupIdentifier patch ? patch.getValue().getPatchGroup() : (TalkgroupIdentifier)identifier;
    }

    @Test
    void grantServingProofSurvivesReconfigurationAndPositiveConflictsStayUnknownUntilTheNextCall() throws Exception
    {
        var model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("Control", "County", "Site", new DecodeConfigP25Phase1(), 851_012_500L);
        var firstSite = new io.github.dsheirer.module.decode.p25.P25SiteIdentity(0xBEE00, 0x348, 1, 1);
        var nextSite = new io.github.dsheirer.module.decode.p25.P25SiteIdentity(0xABCDE, 0x456, 2, 2);
        parent.setP25SiteIdentity(firstSite);
        APCO25Channel traffic = APCO25Channel.create(0, 459);
        traffic.setFrequencyBand(new P25FrequencyBand(0, 851_006_250L, -45_000_000L, 6_250L, 12_500, 1));
        var partySource = APCO25RadioIdentifier.createFrom(501);
        var partyTarget = APCO25Talkgroup.create(1234);
        var first = new IdentifierCollection(List.of(partySource, partyTarget,
            io.github.dsheirer.module.decode.p25.identifier.APCO25Wacn.create(firstSite.wacn()),
            io.github.dsheirer.module.decode.p25.identifier.APCO25System.create(firstSite.system())));
        var next = new IdentifierCollection(List.of(partySource, partyTarget,
            io.github.dsheirer.module.decode.p25.identifier.APCO25Wacn.create(nextSite.wacn()),
            io.github.dsheirer.module.decode.p25.identifier.APCO25System.create(nextSite.system())));
        try
        {
            run(model, () -> model.p25TrafficGrant(parent, null, traffic, first, DecodeEventType.CALL_GROUP, 1_000, 1_100));
            var row = model.getTables().get(1).getRows().stream()
                .filter(candidate -> candidate.getRole() == ChannelActivityRow.Role.TRAFFIC).findFirst().orElseThrow();
            assertEquals("p25:bee00:348", row.getServingSystemKey());
            parent.setP25SiteIdentity(nextSite);
            run(model, () -> model.p25TrafficGrant(parent, null, traffic, next, DecodeEventType.CALL_GROUP, 1_000, 1_200));
            assertEquals("p25:bee00:348", row.getServingSystemKey(), "An ongoing call retains original receiving proof");
            run(model, () -> model.p25TrafficGrant(parent, null, traffic, first, DecodeEventType.CALL_GROUP, 1_000, 1_250));
            assertEquals("p25:bee00:348", row.getServingSystemKey(), "Later configuration cannot contradict original grant proof");
            run(model, () -> model.p25TrafficGrant(parent, null, traffic, first, DecodeEventType.CALL_GROUP, 2_000, 2_100));
            assertNull(row.getServingSystemKey(), "Configured and raw receiving systems disagree for this call");
            run(model, () -> model.p25TrafficGrant(parent, null, traffic, next, DecodeEventType.CALL_GROUP, 2_000, 2_200));
            assertNull(row.getServingSystemKey(), "A retained conflict cannot be repaired by current receiver context");
            run(model, () -> model.p25TrafficGrant(parent, null, traffic, next, DecodeEventType.CALL_GROUP, 3_000, 3_100));
            assertEquals("p25:abcde:456", row.getServingSystemKey());
            run(model, () -> model.channelStopped(parent));
            assertEquals(State.IDLE, row.getState());
            assertEquals("p25:abcde:456", row.getServingSystemKey());
        }
        finally { model.close(); }
    }

    @Test
    void capturesCallDetailsBeforeMutableMetadataAdvancesToIdle() throws Exception
    {
        AliasListDefinition definition = p25AliasList("County", 1);
        var source = APCO25RadioIdentifier.createFrom(1_201);
        var target = APCO25Talkgroup.create(4_400);
        var talker = P25TalkerAliasIdentifier.create("Portable 12").bindTo(source);
        Alias sourceAlias = alias("Car 12", 11, definition, new Radio(Protocol.APCO25, 1_201));
        Alias targetAlias = alias("Dispatch", 12, definition, new Talkgroup(Protocol.APCO25, 4_400));
        AliasModel aliasModel = new AliasModel();
        aliasModel.replaceCommittedConfiguration(List.of(definition), List.of(sourceAlias, targetAlias));
        ChannelActivityModel model = new ChannelActivityModel(aliasModel, new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Dispatch", "County", "North", new DecodeConfigP25Conventional(),
            155_730_000L);
        channel.setAliasListName(definition.getName());
        channel.setAliasListId(definition.getId());
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);
        metadata.receive(new IdentifierUpdateNotification(AliasListConfigurationIdentifier.create(definition.getName()),
            Operation.ADD, 1));
        run(model, () -> model.channelStarted(channel, List.of(metadata)));

        //Inject the complete call lifecycle from the activity worker's own listener callback.  The worker cannot
        //drain these observations until metadata has already advanced to IDLE/null, which makes this a deterministic
        //regression test for queueing the mutable ChannelMetadata object instead of an observation snapshot.
        AtomicBoolean injectLifecycle = new AtomicBoolean();
        model.addActivityListener(event -> {
            if(injectLifecycle.compareAndSet(true, false))
            {
                metadata.receive(new IdentifierUpdateNotification(source, Operation.ADD, 1));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
                metadata.receive(new IdentifierUpdateNotification(target, Operation.ADD, 1));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_TO);
                metadata.receive(new IdentifierUpdateNotification(talker, Operation.ADD, 1));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
                metadata.receive(new IdentifierUpdateNotification(source, Operation.REMOVE, 1));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
                metadata.receive(new IdentifierUpdateNotification(talker, Operation.REMOVE, 1));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
                metadata.receive(new IdentifierUpdateNotification(target, Operation.REMOVE, 1));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_TO);
                metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.IDLE, Operation.ADD, 1));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
            }
        });

        injectLifecycle.set(true);
        metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.CALL, Operation.ADD, 1));
        model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        assertTrue(model.awaitIdle(5, TimeUnit.SECONDS), "channel activity worker did not become idle");

        ChannelActivityRow row = model.getConventionalTable().getRows().getFirst();
        assertEquals(State.IDLE, row.getState());
        assertSame(source, row.getSource());
        assertEquals(List.of(sourceAlias), row.getSourceAliases());
        assertSame(talker, row.getTalkerAlias());
        assertSame(target, row.getTarget());
        assertEquals(List.of(targetAlias), row.getTargetAliases());
        model.close();
    }

    @Test
    void enrichesMatchingRetainedIdleCallWithoutReplacingItsIdentity() throws Exception
    {
        AliasListDefinition definition = p25AliasList("County", 1);
        AliasModel aliasModel = new AliasModel();
        aliasModel.replaceCommittedConfiguration(List.of(definition), List.of());
        ChannelActivityModel model = new ChannelActivityModel(aliasModel, new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Dispatch", "County", "North", new DecodeConfigP25Conventional(),
            155_730_000L);
        channel.setAliasListName(definition.getName());
        channel.setAliasListId(definition.getId());
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);
        metadata.receive(new IdentifierUpdateNotification(AliasListConfigurationIdentifier.create(definition.getName()),
            Operation.ADD, 1));
        var source = APCO25RadioIdentifier.createFrom(1_201);
        var target = APCO25Talkgroup.create(4_400);

        run(model, () -> {
            model.channelStarted(channel, List.of(metadata));
            metadata.receive(new IdentifierUpdateNotification(source, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
            metadata.receive(new IdentifierUpdateNotification(target, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_TO);
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.CALL, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });
        run(model, () -> {
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.IDLE, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });

        ChannelActivityRow row = model.getConventionalTable().getRows().getFirst();
        assertTrue(row.getSourceAliases().isEmpty());
        Alias sourceAlias = alias("Car 12", 11, definition, new Radio(Protocol.APCO25, 1_201));
        aliasModel.replaceCommittedConfiguration(List.of(definition), List.of(sourceAlias));
        var talker = P25TalkerAliasIdentifier.create("Portable 12").bindTo(source);
        run(model, () -> {
            metadata.receive(new IdentifierUpdateNotification(talker, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
        });

        assertEquals(State.IDLE, row.getState());
        assertSame(source, row.getSource());
        assertEquals(List.of(sourceAlias), row.getSourceAliases());
        assertSame(talker, row.getTalkerAlias());
        assertEquals("Car 12 · Portable 12", row.getSourceAliasDisplay());
        assertSame(target, row.getTarget());

        var unrelatedSource = APCO25RadioIdentifier.createFrom(9_999);
        run(model, () -> {
            metadata.receive(new IdentifierUpdateNotification(unrelatedSource, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
        });
        assertSame(source, row.getSource());
        assertEquals(List.of(sourceAlias), row.getSourceAliases());
        assertSame(talker, row.getTalkerAlias());
        model.close();
    }

    @Test
    void committedAliasColorEditRefreshesRetainedIdleSnapshotWithoutReceiverObservations() throws Exception
    {
        AliasListDefinition definition = p25AliasList("County", 1);
        Alias first = alias("Dispatch", 12, definition, new Talkgroup(Protocol.APCO25, 4_400));
        first.setColor(0xffff0000);
        AliasModel aliases = new AliasModel();
        aliases.replaceCommittedConfiguration(List.of(definition), List.of(first));
        try(ChannelActivityModel model = new ChannelActivityModel(aliases, new NowPlayingPreference(type -> {})))
        {
            Channel channel = trunkedChannel("Dispatch", "County", "North", new DecodeConfigP25Conventional(),
                155_730_000L);
            channel.setAliasListId(definition.getId());
            channel.setAliasListName(definition.getName());
            ChannelMetadata metadata = new ChannelMetadata(aliases, 1);
            run(model, () -> {
                model.channelStarted(channel, List.of(metadata));
                metadata.receive(new IdentifierUpdateNotification(APCO25Talkgroup.create(4_400), Operation.ADD, 1));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_TO);
                metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.IDLE, Operation.ADD, 1));
                model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
            });
            ChannelActivitySnapshot before = model.getConventionalTable().getLatestSnapshot();
            assertEquals(0xffff0000, before.rows().getFirst().navigation().targetAliases().getFirst().color());
            Alias replacement = alias("Dispatch", 12, definition, new Talkgroup(Protocol.APCO25, 4_400));
            replacement.setColor(0xff0000ff);
            aliases.publishCommittedConfiguration(List.of(definition), List.of(replacement), Set.of(12L), false);
            assertTrue(model.awaitIdle(5, TimeUnit.SECONDS));
            ChannelActivitySnapshot after = model.getConventionalTable().getLatestSnapshot();
            assertEquals(before.rows().getFirst().key(), after.rows().getFirst().key());
            assertEquals(before.rows().getFirst().status(), after.rows().getFirst().status());
            assertEquals(0xff0000ff, after.rows().getFirst().navigation().targetAliases().getFirst().color());
            assertEquals(0xffff0000, before.rows().getFirst().navigation().targetAliases().getFirst().color(),
                "Published scalar snapshots must not change with mutable configuration");
        }
    }

    @Test
    void dmrLiveCallsCarryAliasColorsOnBothTimeslotsForConventionalAndTrunkedChannels() throws Exception
    {
        AliasListDefinition definition = new AliasListDefinition("DMR County", AliasListFamily.DMR);
        definition.setId(1);
        Alias radio = alias("Unit 9001", 11, definition, new Radio(Protocol.DMR, 9001));
        Alias talkgroup = alias("Dispatch", 12, definition, new Talkgroup(Protocol.DMR, 4400));
        radio.setColor(0xffff0000);
        talkgroup.setColor(0xff0000ff);
        AliasModel aliases = new AliasModel();
        aliases.replaceCommittedConfiguration(List.of(definition), List.of(radio, talkgroup));
        for(boolean trunked : new boolean[] {false, true})
        {
            try(ChannelActivityModel model = new ChannelActivityModel(aliases, new NowPlayingPreference(type -> {})))
            {
                Channel channel = trunkedChannel("DMR repeater", "DMR County", "Hill",
                    trunked ? trunkedDmrConfig() : new DecodeConfigDMR(), 451_012_500L);
                channel.setAliasListId(definition.getId());
                channel.setAliasListName(definition.getName());
                for(int timeslot : new int[] {1, 2})
                {
                    var source = io.github.dsheirer.module.decode.dmr.identifier.DMRRadio.createFrom(9001);
                    var target = new io.github.dsheirer.module.decode.dmr.identifier.DMRTalkgroup(4400);
                    ChannelMetadata metadata = new ChannelMetadata(aliases, timeslot);
                    run(model, () -> {
                        if(trunked)
                        {
                            model.trunkedTrafficEvent(channel, null,
                                new DMRAbsoluteChannel(12, timeslot, 451_012_500L, 0), timeslot,
                                new IdentifierCollection(List.of(source, target)), DecodeEventType.CALL_GROUP,
                                451_012_500L);
                        }
                        else
                        {
                            model.channelStarted(channel, List.of(metadata));
                            metadata.receive(new IdentifierUpdateNotification(source, Operation.ADD, timeslot));
                            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
                            metadata.receive(new IdentifierUpdateNotification(target, Operation.ADD, timeslot));
                            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_TO);
                            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.CALL, Operation.ADD, timeslot));
                            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
                        }
                    });
                    var row = model.getSnapshotSet().tables().stream().flatMap(table -> table.rows().stream())
                        .filter(value -> "4400".equals(value.targetId()) && value.timeslot() == timeslot)
                        .findFirst().orElseThrow();
                    assertEquals("dmr", row.navigation().protocol());
                    assertEquals("Dispatch", row.targetAlias());
                    assertEquals(0xff0000ff, row.navigation().targetAliases().getFirst().color());
                    assertEquals("Unit 9001", row.sourceAlias());
                    assertEquals(0xffff0000, row.navigation().sourceAliases().getFirst().color());
                }
            }
        }
    }

    @Test
    void retainsCoherentTrunkedCallDetailsWhenSiteStops() throws Exception
    {
        AliasListDefinition definition = p25AliasList("County", 1);
        var source = APCO25RadioIdentifier.createFrom(1_201);
        var target = APCO25Talkgroup.create(4_400);
        var talker = P25TalkerAliasIdentifier.create("Portable 12").bindTo(source);
        Alias sourceAlias = alias("Car 12", 11, definition, new Radio(Protocol.APCO25, 1_201));
        Alias targetAlias = alias("Dispatch", 12, definition, new Talkgroup(Protocol.APCO25, 4_400));
        AliasModel aliasModel = new AliasModel();
        aliasModel.replaceCommittedConfiguration(List.of(definition), List.of(sourceAlias, targetAlias));
        ChannelActivityModel model = new ChannelActivityModel(aliasModel, new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("Primary", "County", "North", new DecodeConfigP25Phase1(),
            851_012_500L);
        parent.setAliasListName(definition.getName());
        parent.setAliasListId(definition.getId());
        APCO25Channel traffic = APCO25Channel.create(0, 459);
        traffic.setFrequencyBand(new P25FrequencyBand(0, 851_006_250L, -45_000_000L, 6_250L, 12_500, 1));
        IdentifierCollection identifiers = new IdentifierCollection(List.of(source, target, talker));

        run(model, () -> {
            model.channelStarted(parent, List.of());
            model.p25TrafficGrant(parent, null, traffic, identifiers, DecodeEventType.CALL_GROUP);
        });
        ChannelActivityRow row = model.getTables().get(1).getRows().stream()
            .filter(candidate -> candidate.getRole() == ChannelActivityRow.Role.TRAFFIC)
            .findFirst().orElseThrow();
        AudioCallId callId = new AudioCallId(1, 1, 1);
        VoiceCallQuality voiceQuality = new VoiceCallQuality(50, 0, 0, 0, 2, 47);
        row.setVoiceQuality(callId, voiceQuality);
        assertEquals(State.CALL, row.getState());

        run(model, () -> model.channelStopped(parent));
        assertEquals(State.IDLE, row.getState());
        assertSame(source, row.getSource());
        assertEquals(List.of(sourceAlias), row.getSourceAliases());
        assertSame(talker, row.getTalkerAlias());
        assertSame(target, row.getTarget());
        assertEquals(List.of(targetAlias), row.getTargetAliases());
        assertEquals(callId, row.getVoiceCallId());
        assertEquals(voiceQuality, row.getVoiceCallQuality());
        model.close();
    }

    @Test
    void retainsOneCoherentCompletedCallAndClearsItForTheNextCall() throws Exception
    {
        AliasModel aliasModel = new AliasModel();
        ChannelActivityModel model = new ChannelActivityModel(aliasModel, new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Dispatch", "County", "North", new DecodeConfigAM(),
            155_730_000L);
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);
        var firstSource = APCO25RadioIdentifier.createFrom(1_201);
        var firstTarget = APCO25Talkgroup.create(4_400);
        var firstTalker = P25TalkerAliasIdentifier.create("Portable 12").bindTo(firstSource);
        Alias firstSourceAlias = new Alias("Car 12");
        Alias firstTargetAlias = new Alias("Dispatch");

        run(model, () -> {
            model.channelStarted(channel, List.of(metadata));
            metadata.receive(new IdentifierUpdateNotification(firstSource, Operation.ADD, 1));
            metadata.receive(new IdentifierUpdateNotification(firstTarget, Operation.ADD, 1));
            metadata.receive(new IdentifierUpdateNotification(firstTalker, Operation.ADD, 1));
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.CALL, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });

        ChannelActivityRow row = model.getConventionalTable().getRows().getFirst();
        row.setSourceAliases(List.of(firstSourceAlias));
        row.setTargetAliases(List.of(firstTargetAlias));

        //Call teardown can remove identifiers before it publishes the IDLE state.  Those partial removals must not
        //erase individual columns from the retained completed-call snapshot.
        run(model, () -> {
            metadata.receive(new IdentifierUpdateNotification(firstSource, Operation.REMOVE, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
            metadata.receive(new IdentifierUpdateNotification(firstTalker, Operation.REMOVE, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_FROM);
            metadata.receive(new IdentifierUpdateNotification(firstTarget, Operation.REMOVE, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.USER_TO);
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.IDLE, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });

        assertEquals(State.IDLE, row.getState());
        assertSame(firstSource, row.getSource());
        assertEquals(List.of(firstSourceAlias), row.getSourceAliases());
        assertSame(firstTalker, row.getTalkerAlias());
        assertSame(firstTarget, row.getTarget());
        assertEquals(List.of(firstTargetAlias), row.getTargetAliases());

        var secondSource = APCO25RadioIdentifier.createFrom(1_202);
        var secondTarget = APCO25Talkgroup.create(4_401);
        var secondTalker = P25TalkerAliasIdentifier.create("Portable 13").bindTo(secondSource);
        run(model, () -> {
            metadata.receive(new IdentifierUpdateNotification(secondSource, Operation.ADD, 1));
            metadata.receive(new IdentifierUpdateNotification(secondTarget, Operation.ADD, 1));
            metadata.receive(new IdentifierUpdateNotification(secondTalker, Operation.ADD, 1));
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.CALL, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });

        assertEquals(State.CALL, row.getState());
        assertSame(secondSource, row.getSource());
        assertTrue(row.getSourceAliases().isEmpty());
        assertSame(secondTalker, row.getTalkerAlias());
        assertSame(secondTarget, row.getTarget());
        assertTrue(row.getTargetAliases().isEmpty());
        model.close();
    }

    @Test
    void amSnapshotsRemainUnderConventionalAcrossIdleCallIdleTransitions() throws Exception
    {
        AliasModel aliasModel = new AliasModel();
        ChannelActivityModel model = new ChannelActivityModel(aliasModel,
            new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Airport Ground", "County Airport", "Tower", new DecodeConfigAM(),
            121_900_000L);
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);
        List<ChannelActivitySnapshot> snapshots = new ArrayList<>();
        model.addActivityListener(event -> {
            if(event.operation() == ChannelActivityEvent.Operation.UPSERT &&
                "conventional".equals(event.snapshot().tableId()) && !event.snapshot().rows().isEmpty())
            {
                snapshots.add(event.snapshot());
            }
        });

        run(model, () -> {
            model.channelStarted(channel, List.of(metadata));
        });

        ChannelActivitySnapshot idle = snapshots.getLast();
        assertEquals("IDLE", idle.rows().getFirst().status());

        run(model, () -> {
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.CALL, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });

        ChannelActivitySnapshot call = snapshots.getLast();
        assertEquals("CALL", call.rows().getFirst().status());

        run(model, () -> {
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.IDLE, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });

        ChannelActivitySnapshot returnedToIdle = snapshots.getLast();
        assertEquals("IDLE", returnedToIdle.rows().getFirst().status());
        assertEquals(idle.tableId(), call.tableId());
        assertEquals(call.tableId(), returnedToIdle.tableId());
        assertEquals(idle.rows().getFirst().key(), call.rows().getFirst().key());
        assertEquals(call.rows().getFirst().key(), returnedToIdle.rows().getFirst().key());
    }

    @Test
    void startsConfiguredTrunkedDmrInSystemsImmediately() throws Exception
    {
        AliasModel aliasModel = new AliasModel();
        ChannelActivityModel model = new ChannelActivityModel(aliasModel, new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("2.2", "Bus", "Site 5", trunkedDmrConfig(), 139_781_250L);
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);

        run(model, () -> {
            model.channelStarted(parent, List.of(metadata));
        });

        assertEquals(2, model.getTables().size());
        assertTrue(model.getConventionalTable().getRows().isEmpty());

        DMRAbsoluteChannel traffic = new DMRAbsoluteChannel(838, 1, 139_968_750L, 0);
        run(model, () -> model.trunkedTrafficEvent(parent, null, traffic, 1,
            new IdentifierCollection(), DecodeEventType.CALL_GROUP, 139_781_250L));

        assertEquals(2, model.getTables().size());
        ChannelActivityTableState table = model.getTables().get(1);
        assertSame(parent, table.getOwnerChannel());
        assertEquals("DMR: Bus / Site 5 / 2.2", table.getTitle());
        assertEquals(2, table.getRows().size());

        ChannelActivityRow control = table.getRows().stream()
            .filter(row -> row.getRole() == ChannelActivityRow.Role.CURRENT_CONTROL)
            .findFirst().orElseThrow();
        ChannelActivityRow call = table.getRows().stream()
            .filter(row -> row.getRole() == ChannelActivityRow.Role.TRAFFIC)
            .findFirst().orElseThrow();
        assertEquals(139_781_250L, control.getFrequency());
        assertEquals(State.CONTROL, control.getState());
        assertEquals(139_968_750L, call.getFrequency());
        assertEquals(1, call.getTimeslot());
        assertEquals(State.CALL, call.getState());
    }

    @Test
    void expiresQuietP25TrafficAfterSnapshotProjectionFails() throws Exception
    {
        AtomicBoolean failProjection = new AtomicBoolean(true);
        AtomicInteger projectionFailures = new AtomicInteger();
        PatchGroup patch = new PatchGroup(APCO25Talkgroup.create(4_400))
        {
            @Override
            public String toString()
            {
                if(failProjection.compareAndSet(true, false))
                {
                    projectionFailures.incrementAndGet();
                    throw new ConcurrentModificationException("simulated patch projection failure");
                }
                return super.toString();
            }
        };
        patch.addPatchedTalkgroup(APCO25Talkgroup.create(4_401));

        try(ChannelActivityModel model = trafficAgeOutModel(100))
        {
            Channel parent = trunkedChannel("Primary", "County", "North", new DecodeConfigP25Phase1(),
                851_012_500L);
            APCO25Channel traffic = APCO25Channel.create(0, 459);
            traffic.setFrequencyBand(new P25FrequencyBand(0, 851_006_250L, -45_000_000L, 6_250L, 12_500, 1));
            run(model, () -> model.p25TrafficGrant(parent, null, traffic,
                new IdentifierCollection(List.of(APCO25PatchGroup.create(patch))), DecodeEventType.CALL_GROUP));

            assertEquals(1, projectionFailures.get(), "the failure must occur while projecting the grant");
            assertTrue(awaitCondition(() -> trafficRows(model).stream().anyMatch(row ->
                State.IDLE.name().equals(row.status()) && "P:4400 [4401]".equals(row.targetId())),
                2, TimeUnit.SECONDS), "the failed grant must expire and publish without another observation");
            assertTrue(model.isWorkerAlive());
        }
    }

    @Test
    void concurrentP25PatchMembershipChangePublishesAndExpiresWithoutBlockingTheWriter() throws Exception
    {
        CountDownLatch projectionStarted = new CountDownLatch(1);
        CountDownLatch releaseProjection = new CountDownLatch(1);
        AtomicBoolean blockProjection = new AtomicBoolean(true);
        TalkgroupIdentifier originalMember = new APCO25Talkgroup(4_401)
        {
            @Override
            public String toString()
            {
                if(blockProjection.compareAndSet(true, false))
                {
                    projectionStarted.countDown();
                    try
                    {
                        if(!releaseProjection.await(5, TimeUnit.SECONDS))
                        {
                            throw new AssertionError("patch projection was not released");
                        }
                    }
                    catch(InterruptedException interrupted)
                    {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                }
                return super.toString();
            }
        };
        PatchGroup patch = new PatchGroup(APCO25Talkgroup.create(4_400));
        patch.addPatchedTalkgroup(originalMember);
        CountDownLatch mutationFinished = new CountDownLatch(1);
        Thread membershipWriter = new Thread(() -> {
            try
            {
                patch.addPatchedTalkgroup(APCO25Talkgroup.create(4_402));
            }
            finally
            {
                mutationFinished.countDown();
            }
        }, "test patch membership writer");
        membershipWriter.setDaemon(true);
        AtomicReference<ChannelActivitySnapshot.Row> firstCallSnapshot = new AtomicReference<>();
        ChannelActivityModel model = trafficAgeOutModel(300);
        try
        {
            model.addActivityListener(event -> event.snapshot().rows().stream()
                .filter(row -> ChannelActivityRow.Role.TRAFFIC.name().equals(row.role()) &&
                    State.CALL.name().equals(row.status()) && row.targetId() != null)
                .findFirst().ifPresent(row -> firstCallSnapshot.compareAndSet(null, row)));
            Channel parent = trunkedChannel("Primary", "County", "North", new DecodeConfigP25Phase1(),
                851_012_500L);
            APCO25Channel traffic = APCO25Channel.create(0, 459);
            traffic.setFrequencyBand(new P25FrequencyBand(0, 851_006_250L, -45_000_000L, 6_250L, 12_500, 1));
            model.p25TrafficGrant(parent, null, traffic,
                new IdentifierCollection(List.of(APCO25PatchGroup.create(patch))), DecodeEventType.CALL_GROUP);
            assertTrue(projectionStarted.await(2, TimeUnit.SECONDS));
            membershipWriter.start();
            assertTrue(mutationFinished.await(2, TimeUnit.SECONDS),
                "membership updates must not wait for the activity formatter");
            releaseProjection.countDown();

            assertTrue(awaitCondition(() -> firstCallSnapshot.get() != null, 2, TimeUnit.SECONDS),
                "the grant snapshot must publish despite the overlapping membership change");
            assertEquals("P:4400 [4401]", firstCallSnapshot.get().targetId());
            assertTrue(awaitCondition(() -> trafficRows(model).stream().anyMatch(row ->
                State.IDLE.name().equals(row.status()) && "P:4400 [4401, 4402]".equals(row.targetId())),
                2, TimeUnit.SECONDS), "quiet traffic must expire without another grant");
            assertEquals("P:4400 [4401]", firstCallSnapshot.get().targetId(),
                "later membership and idle publication must not change the earlier snapshot");
            assertTrue(model.isWorkerAlive());
        }
        finally
        {
            releaseProjection.countDown();
            membershipWriter.join(1_000);
            model.close();
        }
    }

    @Test
    void expiresQuietDmrTrafficWithoutAnotherEvent() throws Exception
    {
        ChannelActivityModel model = trafficAgeOutModel(100);

        try
        {
            Channel parent = trunkedChannel("2.2", "Bus", "Site 5", trunkedDmrConfig(), 139_781_250L);
            DMRAbsoluteChannel traffic = new DMRAbsoluteChannel(838, 1, 139_968_750L, 0);

            run(model, () -> model.trunkedTrafficEvent(parent, null, traffic, 1,
                new IdentifierCollection(), DecodeEventType.CALL_GROUP, 139_781_250L));

            assertTrue(awaitTrafficState(model, 139_968_750L, 1, State.IDLE, 2, TimeUnit.SECONDS),
                "quiet DMR traffic did not expire without a subsequent event");
        }
        finally
        {
            model.close();
        }
    }

    @Test
    void refreshedDmrGrantUsesLatestExpirationDeadline() throws Exception
    {
        ChannelActivityModel model = trafficAgeOutModel(1_000);

        try
        {
            Channel parent = trunkedChannel("2.2", "Bus", "Site 5", trunkedDmrConfig(), 139_781_250L);
            DMRAbsoluteChannel traffic = new DMRAbsoluteChannel(838, 1, 139_968_750L, 0);

            run(model, () -> model.trunkedTrafficEvent(parent, null, traffic, 1,
                new IdentifierCollection(), DecodeEventType.CALL_GROUP, 139_781_250L));
            Thread.sleep(600L);
            run(model, () -> model.trunkedTrafficEvent(parent, null, traffic, 1,
                new IdentifierCollection(), DecodeEventType.CALL_GROUP, 139_781_250L));
            Thread.sleep(600L);

            assertTrue(hasTrafficState(model, 139_968_750L, 1, State.CALL),
                "the superseded deadline expired the refreshed DMR grant");
            assertTrue(awaitTrafficState(model, 139_968_750L, 1, State.IDLE, 2, TimeUnit.SECONDS),
                "the refreshed DMR grant did not expire at its latest deadline");
        }
        finally
        {
            model.close();
        }
    }

    @Test
    void expiresMultipleDmrTrafficRowsInOneSweep() throws Exception
    {
        ChannelActivityModel model = trafficAgeOutModel(100);

        try
        {
            Channel parent = trunkedChannel("2.2", "Bus", "Site 5", trunkedDmrConfig(), 139_781_250L);
            DMRAbsoluteChannel timeslotOne = new DMRAbsoluteChannel(838, 1, 139_968_750L, 0);
            DMRAbsoluteChannel timeslotTwo = new DMRAbsoluteChannel(838, 2, 139_968_750L, 0);

            run(model, () -> {
                model.trunkedTrafficEvent(parent, null, timeslotOne, 1, new IdentifierCollection(),
                    DecodeEventType.CALL_GROUP, 139_781_250L);
                model.trunkedTrafficEvent(parent, null, timeslotTwo, 2, new IdentifierCollection(),
                    DecodeEventType.CALL_GROUP, 139_781_250L);
            });

            assertTrue(awaitCondition(() -> trafficRows(model).size() == 2 &&
                trafficRows(model).stream().allMatch(row -> State.IDLE.name().equals(row.status())),
                2, TimeUnit.SECONDS), "all due DMR traffic rows were not expired");
        }
        finally
        {
            model.close();
        }
    }

    @Test
    void expiresDmrTrafficAfterTrafficChannelRelease() throws Exception
    {
        ChannelActivityModel model = trafficAgeOutModel(500);

        try
        {
            Channel parent = trunkedChannel("2.2", "Bus", "Site 5", trunkedDmrConfig(), 139_781_250L);
            Channel trafficChannel = new Channel("T-2.2", ChannelType.TRAFFIC);
            trafficChannel.setSystem("Bus");
            trafficChannel.setSite("Site 5");
            trafficChannel.setDecodeConfiguration(new DecodeConfigDMR());
            SourceConfigTuner trafficSource = new SourceConfigTuner();
            trafficSource.setFrequency(139_968_750L);
            trafficChannel.setSourceConfiguration(trafficSource);
            DMRAbsoluteChannel traffic = new DMRAbsoluteChannel(838, 1, 139_968_750L, 0);

            run(model, () -> model.trunkedTrafficEvent(parent, trafficChannel, traffic, 1,
                new IdentifierCollection(), DecodeEventType.CALL_GROUP, 139_781_250L));
            run(model, () -> model.channelStopped(trafficChannel));

            ChannelActivityRow row = model.getTables().get(1).getRows().stream()
                .filter(candidate -> candidate.getRole() == ChannelActivityRow.Role.TRAFFIC)
                .findFirst().orElseThrow();
            assertSame(parent, row.getChannel());
            assertTrue(awaitTrafficState(model, 139_968_750L, 1, State.IDLE, 2, TimeUnit.SECONDS),
                "released DMR traffic did not expire while the site was quiet");
        }
        finally
        {
            model.close();
        }
    }

    @Test
    void usesCompactFallbackWhenEncryptedCallHasNoAlgorithmDetails() throws Exception
    {
        ChannelActivityModel model = new ChannelActivityModel(new AliasModel(),
            new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("2.2", "Bus", "Site 5", trunkedDmrConfig(), 139_781_250L);
        DMRAbsoluteChannel traffic = new DMRAbsoluteChannel(838, 1, 139_968_750L, 0);

        run(model, () -> {
            model.trunkedTrafficEvent(parent, null, traffic, 1, new IdentifierCollection(),
                DecodeEventType.CALL_GROUP_ENCRYPTED, 139_781_250L);
        });

        ChannelActivityRow call = model.getTables().get(1).getRows().stream()
            .filter(row -> row.getRole() == ChannelActivityRow.Role.TRAFFIC)
            .findFirst().orElseThrow();
        assertEquals(State.ENCRYPTED, call.getState());
        assertEquals("ENC", call.getEncryptionDetails());
    }

    @Test
    void retainsCompactEncryptionFallbackAcrossMetadataUpdates() throws Exception
    {
        AliasModel aliasModel = new AliasModel();
        ChannelActivityModel model = new ChannelActivityModel(aliasModel,
            new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Repeater", "Local", "Hill", new DecodeConfigDMR(), 451_012_500L);
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);

        run(model, () -> {
            model.channelStarted(channel, List.of(metadata));
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.ENCRYPTED,
                Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });

        ChannelActivityRow row = model.getConventionalTable().getRows().getFirst();
        assertEquals(State.ENCRYPTED, row.getState());
        assertEquals("ENC", row.getEncryptionDetails());

        run(model, () -> {
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.CALL, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });

        assertEquals(State.ENCRYPTED, row.getState());
        assertEquals("ENC", row.getEncryptionDetails());
    }

    @Test
    void configuredConventionalDmrCannotBePromotedByTrunkedTrafficEvent() throws Exception
    {
        AliasModel aliasModel = new AliasModel();
        ChannelActivityModel model = new ChannelActivityModel(aliasModel, new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("Repeater", "Local", "Hill", new DecodeConfigDMR(), 451_012_500L);
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);
        DMRAbsoluteChannel traffic = new DMRAbsoluteChannel(12, 1, 452_012_500L, 0);

        run(model, () -> {
            model.channelStarted(parent, List.of(metadata));
            model.trunkedTrafficEvent(parent, null, traffic, 1, new IdentifierCollection(),
                DecodeEventType.CALL_GROUP, 451_012_500L);
        });

        assertEquals(1, model.getTables().size());
        assertEquals(1, model.getConventionalTable().getRows().size());
    }

    @Test
    void qualityAloneDoesNotPromoteConventionalDmrOrNxdn() throws Exception
    {
        for(DecodeConfiguration config: List.of(new DecodeConfigDMR(), new DecodeConfigNXDN()))
        {
            AliasModel aliasModel = new AliasModel();
            ChannelActivityModel model = new ChannelActivityModel(aliasModel,
                new NowPlayingPreference(type -> {}));
            Channel parent = trunkedChannel("Test", "System", "Site", config, 451_012_500L);
            ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);

            run(model, () -> {
                model.channelStarted(parent, List.of(metadata));
                model.receiveControlChannelQuality(quality(parent, 451_012_500L, 1_000L, true));
            });

            assertEquals(1, model.getTables().size());
            assertEquals(1, model.getConventionalTable().getRows().size());
        }
    }

    @Test
    void knownDmrAndNxdnMetadataPromotesQuietControlAndAcceptsQuality() throws Exception
    {
        List<Map.Entry<DecodeConfiguration,SiteMetadataSnapshot>> cases = List.of(
            Map.entry(trunkedDmrConfig(), new DMRNetworkConfigurationSnapshot(
                "DMR", "TIER_III", 10, 20, "Tier III Trunking", "SMALL", null, "Control",
                1, 2, List.of(), List.of())),
            Map.entry(trunkedDmrConfig(), new DMRNetworkConfigurationSnapshot(
                "DMR", "CAPACITY_PLUS", null, 20, "Motorola Capacity+", null, null, "Control",
                1, 2, List.of(), List.of())),
            Map.entry(new DecodeConfigNXDN(), new NXDNNetworkConfigurationSnapshot(
                "NXDN", "TYPE-D", 5, new NXDNNetworkConfigurationSnapshot.Location(
                    "REGIONAL", 8, 9, null), null, null, null, null, List.of(), List.of(), null,
                List.of(), List.of(), null, null, List.of())));

        for(Map.Entry<DecodeConfiguration,SiteMetadataSnapshot> testCase: cases)
        {
            AliasModel aliasModel = new AliasModel();
            ChannelActivityModel model = new ChannelActivityModel(aliasModel,
                new NowPlayingPreference(type -> {}));
            Channel parent = trunkedChannel("Quiet", "System", "Site", testCase.getKey(), 451_012_500L);
            ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);

            run(model, () -> {
                model.channelStarted(parent, List.of(metadata));
                model.receiveProtocolSiteMetadata(new ProtocolSiteMetadataEvent(
                    parent, testCase.getValue(), 1_000L));
                model.receiveControlChannelQuality(quality(parent, 451_012_500L, 2_000L, true));
            });

            assertTrue(model.getConventionalTable().getRows().isEmpty());
            assertEquals(2, model.getTables().size());
            ChannelActivityRow control = model.getTables().get(1).getRows().stream()
                .filter(row -> row.getRole() == ChannelActivityRow.Role.CURRENT_CONTROL)
                .findFirst().orElseThrow();
            assertTrue(model.getTables().get(1).isControlActive());
            assertEquals(-20.5, control.getSignalDbfs());
            assertEquals(97.5, control.getDecodeHealthPercent());
            assertTrue(model.getTables().get(1).getLatestSnapshot().identifiers().stream()
                .anyMatch(identifier -> identifier.label().equals("Site ID")));
        }
    }

    @Test
    void publishesLearnedP25SystemAndSiteIdentifiers() throws Exception
    {
        ChannelActivityModel model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("Primary", "County", "Downtown", new DecodeConfigP25Phase1(),
            851_012_500L);
        P25NetworkConfigurationSnapshot snapshot = new P25NetworkConfigurationSnapshot("P25_PHASE_1",
            new P25NetworkConfigurationSnapshot.Network(0xBEE00, 0x348, 0x343, null),
            new P25NetworkConfigurationSnapshot.CurrentSite(0x348, 0x343, 2, 1, null, true),
            List.of(), List.of(), List.of(), List.of(), List.of(), null, List.of());

        run(model, () -> {
            model.channelStarted(parent, List.of());
            model.receiveSiteMetadata(new SiteMetadataEvent(parent, snapshot, 1_000L));
        });

        Map<String,String> identifiers = model.getTables().get(1).getLatestSnapshot().identifiers().stream()
            .collect(Collectors.toMap(ChannelActivitySnapshot.IdentifierField::label,
                ChannelActivitySnapshot.IdentifierField::value));
        assertEquals("BEE00", identifiers.get("WACN"));
        assertEquals("348", identifiers.get("System ID"));
        assertEquals("02", identifiers.get("RFSS"));
        assertEquals("01", identifiers.get("Site ID"));
        assertEquals("343", identifiers.get("NAC"));
    }

    @Test
    void bsiEvidenceSurvivesPartialUpdatesAndRotationButDoesNotCrossAConfirmedSiteRebind() throws Exception
    {
        var model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("Primary", "County", "Downtown", new DecodeConfigP25Phase1(),
            851_012_500L);
        var firstSite = new io.github.dsheirer.module.decode.p25.P25SiteIdentity(0xBEE00, 0x348, 2, 1);
        var nextSite = new io.github.dsheirer.module.decode.p25.P25SiteIdentity(0xABCDE, 0x456, 3, 2);
        parent.setP25SiteIdentity(firstSite);
        var control = new P25NetworkConfigurationSnapshot.Channel("current_control", "0-1", 851_012_500L,
            null, false, 1);
        var controlBsi = new P25NetworkConfigurationSnapshot.Channel("base_station", "0-1", 851_012_500L,
            null, false, 1, "WOLD77", 1_000L);
        var original = new P25NetworkConfigurationSnapshot("P25_PHASE_1",
            new P25NetworkConfigurationSnapshot.Network(firstSite.wacn(), firstSite.system(), 0x343, null),
            new P25NetworkConfigurationSnapshot.CurrentSite(firstSite.system(), 0x343, firstSite.rfss(),
                firstSite.site(), null, true), List.of(control, controlBsi), List.of(), List.of(), List.of(), List.of());
        try
        {
            run(model, () -> {
                model.channelStarted(parent, List.of());
                model.receiveSiteMetadata(new SiteMetadataEvent(parent, original, 1_000L, 851_012_500L));
            });
            ChannelActivityRow row = model.getTables().get(1).getRows().stream()
                .filter(candidate -> candidate.getFrequency() == 851_012_500L).findFirst().orElseThrow();
            assertEquals("WOLD77", row.getBsi().getFirst().callsign());

            var partial = new P25NetworkConfigurationSnapshot("P25_PHASE_1", null,
                new P25NetworkConfigurationSnapshot.CurrentSite(firstSite.system(), null, null, null, null, true),
                List.of(control), List.of(), List.of(), List.of(), List.of());
            run(model, () -> model.receiveSiteMetadata(new SiteMetadataEvent(parent, partial, 1_500L, 851_012_500L)));
            assertEquals("WOLD77", row.getBsi().getFirst().callsign(), "Partial identity cannot withdraw BSI");

            var rotated = new P25NetworkConfigurationSnapshot("P25_PHASE_1",
                new P25NetworkConfigurationSnapshot.Network(firstSite.wacn(), firstSite.system(), 0x344, null),
                new P25NetworkConfigurationSnapshot.CurrentSite(firstSite.system(), 0x344, firstSite.rfss(),
                    firstSite.site(), null, true),
                List.of(new P25NetworkConfigurationSnapshot.Channel("current_control", "0-2", 852_012_500L,
                    null, false, 1)), List.of(), List.of(), List.of(), List.of());
            run(model, () -> model.receiveSiteMetadata(new SiteMetadataEvent(parent, rotated, 1_600L, 852_012_500L)));
            assertEquals("WOLD77", row.getBsi().getFirst().callsign(), "Control/NAC rotation retains carrier identity");
            run(model, () -> { model.channelStopped(parent); model.channelStarted(parent, List.of()); });
            assertEquals("WOLD77", row.getBsi().getFirst().callsign(), "Restart retains the same site's BSI");

            parent.setP25SiteIdentity(nextSite);
            var voiceBsi = new P25NetworkConfigurationSnapshot.Channel("base_station_voice", null, 851_012_500L,
                null, false, 1, "WNEW88", 2_000L);
            var replacement = new P25NetworkConfigurationSnapshot("P25_PHASE_1",
                new P25NetworkConfigurationSnapshot.Network(nextSite.wacn(), nextSite.system(), 0x456, null),
                new P25NetworkConfigurationSnapshot.CurrentSite(nextSite.system(), 0x456, nextSite.rfss(),
                    nextSite.site(), null, true), List.of(control, voiceBsi), List.of(), List.of(), List.of(), List.of());
            run(model, () -> model.receiveSiteMetadata(new SiteMetadataEvent(parent, replacement, 2_000L, 851_012_500L)));
            assertEquals(List.of(new BaseStationIdentification("voice", "WNEW88", 2_000L)), row.getBsi(),
                "Another site's control callsign must not fabricate a conflict with the new voice observation");
        }
        finally { model.close(); }
    }

    @Test
    void ignoresSiteMetadataCapturedBeforeTheLiveChannelWasReconfigured() throws Exception
    {
        ChannelActivityModel model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("Primary", "County", "Downtown", new DecodeConfigP25Phase1(),
            851_012_500L);
        parent.setConfigurationId("00000000-0000-0000-0000-000000000111");
        P25NetworkConfigurationSnapshot snapshot = new P25NetworkConfigurationSnapshot("P25_PHASE_1",
            new P25NetworkConfigurationSnapshot.Network(0xBEE00, 0x348, 0x343, null),
            new P25NetworkConfigurationSnapshot.CurrentSite(0x348, 0x343, 2, 1, null, true),
            List.of(new P25NetworkConfigurationSnapshot.Channel("primary_control", null, 851_012_500L,
                null, false, 1)), List.of(), List.of(), List.of(), List.of());
        SiteMetadataEvent stale = new SiteMetadataEvent(parent, snapshot, 1_000L, 851_012_500L);

        parent.setConfigurationId("00000000-0000-0000-0000-000000000222");
        SourceConfigTuner replacement = new SourceConfigTuner();
        replacement.setFrequency(852_012_500L);
        parent.setSourceConfiguration(replacement);

        run(model, () -> {
            model.channelStarted(parent, List.of());
            model.receiveSiteMetadata(stale);
        });

        assertTrue(model.getTables().get(1).getLatestSnapshot().identifiers().isEmpty());
        model.close();
    }

    @Test
    void unknownDmrMetadataDoesNotPromoteConventionalChannel() throws Exception
    {
        AliasModel aliasModel = new AliasModel();
        ChannelActivityModel model = new ChannelActivityModel(aliasModel,
            new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("Conventional", "System", "Site", new DecodeConfigDMR(),
            451_012_500L);
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);
        DMRNetworkConfigurationSnapshot unknown = new DMRNetworkConfigurationSnapshot(
            "DMR", null, 10, 20, null, null, null, null, 1, 2, List.of(), List.of());

        run(model, () -> {
            model.channelStarted(parent, List.of(metadata));
            model.receiveProtocolSiteMetadata(new ProtocolSiteMetadataEvent(parent, unknown, 1_000L));
        });

        assertEquals(1, model.getTables().size());
        assertEquals(1, model.getConventionalTable().getRows().size());
    }

    @Test
    void attachesDmrQualityAfterTrafficPromotesSite() throws Exception
    {
        ChannelActivityModel model = new ChannelActivityModel(new AliasModel(),
            new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("2.2", "Bus", "Site 5", trunkedDmrConfig(), 139_781_250L);
        DMRAbsoluteChannel traffic = new DMRAbsoluteChannel(838, 1, 139_968_750L, 0);

        run(model, () -> {
            model.trunkedTrafficEvent(parent, null, traffic, 1, new IdentifierCollection(),
                DecodeEventType.CALL_GROUP, 139_781_250L);
            model.receiveControlChannelQuality(quality(parent, 139_781_250L, 2_000L, true));
        });

        ChannelActivityRow control = model.getTables().get(1).getRows().stream()
            .filter(row -> row.getRole() == ChannelActivityRow.Role.CURRENT_CONTROL)
            .findFirst().orElseThrow();
        assertEquals(-20.5, control.getSignalDbfs());
        assertEquals(97.5, control.getDecodeHealthPercent());
        assertEquals(2_000L, control.getQualityObservedAt());
    }

    @Test
    void retainsSeparateDmrTrafficRowsForSameFrequencyTimeslots() throws Exception
    {
        ChannelActivityModel model = new ChannelActivityModel(new AliasModel(),
            new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("2.2", "Bus", "Site 5", trunkedDmrConfig(), 139_781_250L);
        DMRAbsoluteChannel timeslotOne = new DMRAbsoluteChannel(838, 1, 139_968_750L, 0);
        DMRAbsoluteChannel timeslotTwo = new DMRAbsoluteChannel(838, 2, 139_968_750L, 0);

        run(model, () -> {
            model.trunkedTrafficEvent(parent, null, timeslotOne, 1, new IdentifierCollection(),
                DecodeEventType.CALL_GROUP, 139_781_250L);
            model.trunkedTrafficEvent(parent, null, timeslotTwo, 2, new IdentifierCollection(),
                DecodeEventType.CALL_GROUP, 139_781_250L);
        });

        List<ChannelActivityRow> trafficRows = model.getTables().get(1).getRows().stream()
            .filter(row -> row.getRole() == ChannelActivityRow.Role.TRAFFIC)
            .toList();
        assertEquals(2, trafficRows.size());
        assertEquals(Set.of(1, 2),
            trafficRows.stream().map(ChannelActivityRow::getTimeslot).collect(Collectors.toSet()));
        assertEquals(1, trafficRows.stream().map(ChannelActivityRow::getFrequency).distinct().count());
        assertNotSame(trafficRows.get(0), trafficRows.get(1));
    }

    @Test
    void createsNxdnFdmaTrafficRowWithGenericTitle() throws Exception
    {
        ChannelActivityModel model = new ChannelActivityModel(new AliasModel(),
            new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("North", "County", "Simulcast", new DecodeConfigNXDN(), 451_012_500L);
        NXDNChannelLookup traffic = new NXDNChannelLookup(42);
        traffic.receive(null, Map.of(42, new ChannelFrequency(42, 452_012_500L, 0)));

        run(model, () -> {
            model.trunkedTrafficEvent(parent, null, traffic, 0, new IdentifierCollection(),
                DecodeEventType.DATA_CALL, 451_012_500L);
        });

        ChannelActivityTableState table = model.getTables().get(1);
        assertEquals("NXDN: County / Simulcast / North", table.getTitle());
        List<ChannelActivityRow> trafficRows = table.getRows().stream()
            .filter(row -> row.getRole() == ChannelActivityRow.Role.TRAFFIC)
            .toList();
        assertEquals(1, trafficRows.size());
        assertEquals(452_012_500L, trafficRows.getFirst().getFrequency());
        assertEquals("42", trafficRows.getFirst().getLcn());
        assertNull(trafficRows.getFirst().getTimeslot());
        assertEquals(State.DATA, trafficRows.getFirst().getState());
    }

    @Test
    void expiresQuietNxdnTrafficWithoutAnotherEvent() throws Exception
    {
        ChannelActivityModel model = trafficAgeOutModel(100);

        try
        {
            Channel parent = trunkedChannel("North", "County", "Simulcast", new DecodeConfigNXDN(), 451_012_500L);
            NXDNChannelLookup traffic = new NXDNChannelLookup(42);
            traffic.receive(null, Map.of(42, new ChannelFrequency(42, 452_012_500L, 0)));

            run(model, () -> model.trunkedTrafficEvent(parent, null, traffic, 0,
                new IdentifierCollection(), DecodeEventType.DATA_CALL, 451_012_500L));

            assertTrue(awaitTrafficState(model, 452_012_500L, null, State.IDLE, 2, TimeUnit.SECONDS),
                "quiet NXDN traffic did not expire without a subsequent event");
        }
        finally
        {
            model.close();
        }
    }

    @Test
    void trafficDeadlineDoesNotIdleSharedFdmaControlRow() throws Exception
    {
        ChannelActivityModel model = trafficAgeOutModel(100);

        try
        {
            Channel parent = trunkedChannel("North", "County", "Simulcast", new DecodeConfigNXDN(), 451_012_500L);
            NXDNChannelLookup traffic = new NXDNChannelLookup(42);
            traffic.receive(null, Map.of(42, new ChannelFrequency(42, 452_012_500L, 0)));

            run(model, () -> {
                model.trunkedTrafficEvent(parent, null, traffic, 0, new IdentifierCollection(),
                    DecodeEventType.DATA_CALL, 451_012_500L);
                model.trunkedCurrentControl(parent, 452_012_500L);
            });
            Thread.sleep(500L);

            assertTrue(model.getSnapshotSet().tables().stream().flatMap(table -> table.rows().stream())
                .anyMatch(row -> row.frequencyHz() == 452_012_500L && State.CONTROL.name().equals(row.status())),
                "an expired traffic deadline idled a frequency that had become the current control channel");
        }
        finally
        {
            model.close();
        }
    }

    @Test
    void exposesExistingTablesWhenRendererAttachesAfterChannelStart() throws Exception
    {
        ChannelActivityModel model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
        Channel channel = new Channel("Test Site", ChannelType.STANDARD);
        channel.setDecodeConfiguration(new DecodeConfigP25Phase1());
        SourceConfigTuner source = new SourceConfigTuner();
        source.setFrequency(856_137_500L);
        channel.setSourceConfiguration(source);

        run(model, () -> {
            model.channelStarted(channel, List.of());
        });

        List<ChannelActivityTableState> tables = model.getTables();
        assertEquals(2, tables.size());
        assertSame(model.getConventionalTable(), tables.getFirst());
        assertSame(channel, tables.get(1).getOwnerChannel());
    }

    @Test
    void configuredTrunkedChannelsRemainStoppedUntilTheirProcessingChainStarts() throws Exception
    {
        for(DecodeConfiguration configuration: List.of(new DecodeConfigP25Phase1(), trunkedDmrConfig()))
        {
            var model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
            Channel channel = trunkedChannel("Discovered site", "County", "Downtown", configuration,
                856_137_500L);
            List<ChannelActivitySnapshot> published = new CopyOnWriteArrayList<>();
            model.addActivityListener(event -> {
                if(!"conventional".equals(event.snapshot().tableId())) published.add(event.snapshot());
            });

            try
            {
                run(model, () -> model.channelConfigurationChanged(channel));
                ChannelActivitySnapshot configured = model.getSnapshotSet().tables().get(1);
                assertFalse(configured.rows().isEmpty(), "configuration still supplies the control frequency");
                assertFalse(configured.channelRunning(), "saving a discovered channel does not start it");
                assertFalse(configured.controlActive());
                assertFalse(published.isEmpty());
                assertTrue(published.stream().noneMatch(ChannelActivitySnapshot::channelRunning),
                    "no intermediate configuration snapshot may advertise a running channel");

                run(model, () -> model.channelStarted(channel, List.of()));
                ChannelActivitySnapshot started = model.getSnapshotSet().tables().get(1);
                assertTrue(started.channelRunning(), "a real start is running before signal quality arrives");
                assertFalse(started.controlActive());
                assertTrue(started.rows().stream().allMatch(row -> row.signalDbfs() == null &&
                    row.decodeHealthPercent() == null));

                run(model, () -> model.channelStopped(channel));
                published.clear();
                channel.setName("Renamed discovered site");
                run(model, () -> model.channelConfigurationChanged(channel));
                ChannelActivitySnapshot stopped = model.getSnapshotSet().tables().get(1);
                assertFalse(stopped.channelRunning(), "editing a stopped channel must not restart its Live table");
                assertFalse(stopped.controlActive());
                assertFalse(published.isEmpty());
                assertTrue(published.stream().noneMatch(ChannelActivitySnapshot::channelRunning));
            }
            finally { model.close(); }
        }
    }

    @Test
    void publishesStoppedLifecycleSeparatelyFromTemporaryControlLoss() throws Exception
    {
        ChannelActivityModel model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Test Site", "County", "Downtown", new DecodeConfigP25Phase1(),
            856_137_500L);

        run(model, () -> {
            model.channelStarted(channel, List.of());
            model.receiveControlChannelQuality(quality(channel, 856_137_500L, 1_000L, true));
        });
        ChannelActivitySnapshot running = model.getSnapshotSet().tables().get(1);
        assertTrue(running.channelRunning());
        assertTrue(running.controlActive());

        run(model, () -> model.channelStopped(channel));
        ChannelActivitySnapshot stopped = model.getSnapshotSet().tables().get(1);
        assertFalse(stopped.channelRunning());
        assertFalse(stopped.controlActive());

        run(model, () -> model.channelStarted(channel, List.of()));
        ChannelActivitySnapshot restartedWithoutControl = model.getSnapshotSet().tables().get(1);
        assertTrue(restartedWithoutControl.channelRunning());
        assertFalse(restartedWithoutControl.controlActive());
        model.close();
    }

    @Test
    void appliesAndClearsControlChannelQualityInJavaActivityTable() throws Exception
    {
        ChannelActivityModel model = new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}));
        Channel channel = new Channel("Test Site", ChannelType.STANDARD);
        channel.setDecodeConfiguration(new DecodeConfigP25Phase1());
        channel.setRadioResolveId("123e4567-e89b-12d3-a456-426614174000");
        SourceConfigTuner source = new SourceConfigTuner();
        source.setFrequency(856_137_500L);
        channel.setSourceConfiguration(source);

        run(model, () -> {
            model.channelStarted(channel, List.of());
            model.receiveControlChannelQuality(new ControlChannelQualitySnapshot(channel,
                channel.getPersistedConfigurationId(),
                856_137_500L, 1_000L, true, -20.5, -21.0, -25.0, -18.0, 97.5,
                100, 1, 3, 0, 0, 999L));
        });

        ChannelActivityRow row = model.getTables().get(1).getRows().getFirst();
        assertEquals(-20.5, row.getSignalDbfs());
        assertEquals(97.5, row.getDecodeHealthPercent());
        assertEquals(1_000L, row.getQualityObservedAt());
        assertEquals(100, row.getDecodeQuality().controlValidFrames());
        assertEquals(1, row.getDecodeQuality().controlInvalidFrames());
        assertEquals(3, row.getDecodeQuality().controlCorrectedBits());
        assertEquals(999L, row.getDecodeQuality().controlLastValidDecodeMs());
        assertEquals(999L, model.getSnapshotSet().tables().get(1).rows().getFirst()
            .controlLastValidDecodeMs());

        run(model, () -> model.receiveControlChannelQuality(new ControlChannelQualitySnapshot(
            channel, channel.getPersistedConfigurationId(), 856_137_500L, 2_000L, false,
            -20.5, -21.0, -25.0, -18.0,
            97.5, 100, 1, 3, 0, 0, 999L)));
        assertNull(row.getSignalDbfs());
        assertNull(row.getDecodeHealthPercent());
        assertEquals(0, row.getQualityObservedAt());
        assertEquals(0, model.getSnapshotSet().tables().get(1).rows().getFirst()
            .controlLastValidDecodeMs());
    }

    @Test
    void appliesVoiceQualityToMatchingConventionalTimeslot() throws Exception
    {
        AliasModel aliasModel = new AliasModel();
        ChannelActivityModel model = new ChannelActivityModel(aliasModel, new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Repeater", "Local", "Hill", new DecodeConfigDMR(), 451_012_500L);
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);
        IdentifierCollection identifiers = new IdentifierCollection(
            List.of(FrequencyConfigurationIdentifier.create(451_012_500L)));
        identifiers.setTimeslot(1);
        VoiceCallQuality voiceQuality = new VoiceCallQuality(1, 0, 0, 0, 2, 47);
        AudioCallId callId = new AudioCallId(1, 1, 1);
        AudioCallSnapshot snapshot = new AudioCallSnapshot(callId, null, null,
            identifiers, Set.of(), 1_000L, 1_020L, 1, 1, 1_000L, 1_020L,
            true, false, CallEncryptionState.CLEAR, false, null, voiceQuality,
            CallLegId.from(callId), null, null);

        run(model, () -> {
            model.channelStarted(channel, List.of(metadata));
            model.receiveAudioCallEvent(channel, new AudioCallEvent(AudioCallEventType.AUDIO_FRAME, snapshot,
                new float[160], false, 0L, snapshot.lastActivityTimestamp()));
        });

        ChannelActivityRow row = model.getConventionalTable().getRows().getFirst();
        assertEquals(snapshot.callId(), row.getVoiceCallId());
        assertSame(voiceQuality, row.getVoiceCallQuality());
        assertEquals(100.0d, row.getDecodeQuality().voice().qualityPercent());
    }

    @Test
    void retainsTerminalVoiceQualityWithoutFlickeringAtSegmentCompletion() throws Exception
    {
        AliasModel aliasModel = new AliasModel();
        ChannelActivityModel model = new ChannelActivityModel(aliasModel, new NowPlayingPreference(type -> {}));
        Channel channel = trunkedChannel("Repeater", "Local", "Hill", new DecodeConfigDMR(), 451_012_500L);
        ChannelMetadata metadata = new ChannelMetadata(aliasModel, 1);
        IdentifierCollection identifiers = new IdentifierCollection(
            List.of(FrequencyConfigurationIdentifier.create(451_012_500L)));
        identifiers.setTimeslot(1);
        VoiceCallQuality voiceQuality = new VoiceCallQuality(50, 0, 0, 0, 2, 47);
        AudioCallId currentCallId = new AudioCallId(1, 1, 1);
        AudioCallSnapshot current = new AudioCallSnapshot(currentCallId, null, null, identifiers, Set.of(),
            1_000L, 2_000L, 1, 1, 1_000L, 2_000L, true, false, CallEncryptionState.CLEAR, false,
            null, voiceQuality, CallLegId.from(currentCallId), null, null);

        run(model, () -> {
            model.channelStarted(channel, List.of(metadata));
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.CALL, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
            model.receiveAudioCallEvent(channel, new AudioCallEvent(AudioCallEventType.AUDIO_FRAME, current,
                new float[160], false, 0L, current.lastActivityTimestamp()));
        });

        ChannelActivityRow row = model.getConventionalTable().getRows().getFirst();
        row.setControlQuality(-40.0d, 95.0d, 100, 1, 2, 0, 0, 1_999L, 2_000L);
        assertEquals(currentCallId, row.getVoiceCallId());
        assertNotNull(row.getVoiceCallQuality());

        AudioCallId staleCallId = new AudioCallId(1, 2, 1);
        AudioCallSnapshot stale = new AudioCallSnapshot(staleCallId, null, null, identifiers, Set.of(),
            1_000L, 2_000L, 1, 1, 1_000L, 2_000L, false, true, CallEncryptionState.CLEAR, false,
            null, voiceQuality, CallLegId.from(staleCallId), null, null);
        run(model, () -> model.receiveAudioCallEvent(channel,
            new AudioCallEvent(AudioCallEventType.CALL_COMPLETED, stale, null, false, 0L, 0L)));
        assertEquals(currentCallId, row.getVoiceCallId());
        assertNotNull(row.getVoiceCallQuality());

        run(model, () -> model.receiveAudioCallEvent(channel,
            new AudioCallEvent(AudioCallEventType.CALL_COMPLETED, current, null, true, 0L, 0L)));
        assertEquals(currentCallId, row.getVoiceCallId());
        assertNotNull(row.getVoiceCallQuality());

        AudioCallId linkedCallId = new AudioCallId(1, 3, 1);
        AudioCallSnapshot linkedWithoutMeasurements = new AudioCallSnapshot(linkedCallId, currentCallId, null,
            identifiers, Set.of(), 2_000L, 2_100L, 1, 1, 2_000L, 2_100L, true, false,
            CallEncryptionState.CLEAR, false, null, new VoiceCallQuality(0, 0, 0, 5, 0, 0),
            CallLegId.from(linkedCallId), null, null);
        run(model, () -> model.receiveAudioCallEvent(channel,
            new AudioCallEvent(AudioCallEventType.CALL_CREATED, linkedWithoutMeasurements, null,
                false, 0L, 0L)));
        assertEquals(linkedCallId, row.getVoiceCallId());
        assertEquals(voiceQuality, row.getVoiceCallQuality());

        run(model, () -> model.receiveAudioCallEvent(channel,
            new AudioCallEvent(AudioCallEventType.CALL_COMPLETED, linkedWithoutMeasurements, null,
                false, 0L, 0L)));
        assertEquals(linkedCallId, row.getVoiceCallId());
        assertEquals(voiceQuality, row.getVoiceCallQuality());
        assertEquals(95.0d, row.getDecodeQuality().controlPercent());

        model.receiveAudioCallEvent(channel, new AudioCallEvent(AudioCallEventType.AUDIO_FRAME, current,
            new float[160], false, 0L, current.lastActivityTimestamp()));
        run(model, () -> {});
        assertEquals(currentCallId, row.getVoiceCallId());

        run(model, () -> {
            metadata.receive(new IdentifierUpdateNotification(ChannelStateIdentifier.IDLE, Operation.ADD, 1));
            model.updated(metadata, io.github.dsheirer.channel.metadata.ChannelMetadataField.DECODER_STATE);
        });
        assertEquals(currentCallId, row.getVoiceCallId());
        assertEquals(voiceQuality, row.getVoiceCallQuality());
        assertEquals(voiceQuality,
            ChannelActivitySnapshot.from(model.getConventionalTable()).rows().getFirst().voiceQuality());

        run(model, () -> model.receiveAudioCallEvent(channel,
            new AudioCallEvent(AudioCallEventType.CALL_COMPLETED, current, null, false, 0L, 0L)));
        assertEquals(currentCallId, row.getVoiceCallId());
        assertEquals(voiceQuality, row.getVoiceCallQuality());
    }

    @Test
    void retainsTrunkedVoiceQualityAfterTrafficChannelRelease() throws Exception
    {
        AliasModel aliasModel = new AliasModel();
        ChannelActivityModel model = new ChannelActivityModel(aliasModel, new NowPlayingPreference(type -> {}));
        Channel parent = trunkedChannel("2.2", "Bus", "Site 5", trunkedDmrConfig(), 139_781_250L);
        Channel trafficChannel = new Channel("T-2.2", ChannelType.TRAFFIC);
        trafficChannel.setSystem("Bus");
        trafficChannel.setSite("Site 5");
        trafficChannel.setDecodeConfiguration(new DecodeConfigDMR());
        SourceConfigTuner trafficSource = new SourceConfigTuner();
        trafficSource.setFrequency(139_968_750L);
        trafficChannel.setSourceConfiguration(trafficSource);
        DMRAbsoluteChannel traffic = new DMRAbsoluteChannel(838, 1, 139_968_750L, 0);
        IdentifierCollection identifiers = new IdentifierCollection(
            List.of(FrequencyConfigurationIdentifier.create(139_968_750L)));
        identifiers.setTimeslot(1);
        AudioCallId callId = new AudioCallId(1, 1, 1);
        VoiceCallQuality voiceQuality = new VoiceCallQuality(50, 0, 0, 0, 2, 47);
        AudioCallSnapshot snapshot = new AudioCallSnapshot(callId, null, null, identifiers, Set.of(),
            1_000L, 2_000L, 1, 1, 1_000L, 2_000L, true, false, CallEncryptionState.CLEAR, false,
            null, voiceQuality, CallLegId.from(callId), null, null);

        run(model, () -> {
            model.trunkedTrafficEvent(parent, trafficChannel, traffic, 1, identifiers,
                DecodeEventType.CALL_GROUP, 139_781_250L);
            model.receiveAudioCallEvent(trafficChannel, new AudioCallEvent(AudioCallEventType.AUDIO_FRAME,
                snapshot, new float[160], false, 0L, snapshot.lastActivityTimestamp()));
        });

        ChannelActivityRow row = model.getTables().get(1).getRows().stream()
            .filter(candidate -> candidate.getRole() == ChannelActivityRow.Role.TRAFFIC)
            .findFirst().orElseThrow();
        assertSame(trafficChannel, row.getChannel());
        assertEquals(callId, row.getVoiceCallId());
        assertNotNull(row.getVoiceCallQuality());

        run(model, () -> model.channelStopped(trafficChannel));
        assertSame(parent, row.getChannel());
        assertEquals(callId, row.getVoiceCallId());
        assertEquals(voiceQuality, row.getVoiceCallQuality());

        run(model, () -> model.receiveAudioCallEvent(trafficChannel,
            new AudioCallEvent(AudioCallEventType.CALL_COMPLETED, snapshot, null, false, 0L, 0L)));
        assertEquals(callId, row.getVoiceCallId());
        assertEquals(voiceQuality, row.getVoiceCallQuality());
    }

    @Test
    void combinesControlVoiceAndDataTagsForTheSameFrequency()
    {
        Channel parent = new Channel("Test Site", ChannelType.STANDARD);
        ChannelActivityTableState table = new ChannelActivityTableState("Test Site", parent, null);
        SiteActivitySession session = new SiteActivitySession(parent, table);
        long frequency = 856_137_500L;

        ChannelActivityRow control = session.currentControl(frequency, "0-821").current();
        ChannelActivityRow traffic = session.announcedData(frequency, "0-821");
        session.addTag(frequency, ChannelTag.VOICE);
        session.addTag(frequency, ChannelTag.DATA);
        traffic.setState(io.github.dsheirer.channel.state.State.ENCRYPTED);

        assertSame(control, traffic);
        assertEquals(1, table.getRows().size());

        for(ChannelActivityRow row: List.of(control, traffic))
        {
            assertTrue(row.hasTag(ChannelTag.CURRENT_CONTROL));
            assertTrue(row.hasTag(ChannelTag.DATA_ANNOUNCED));
            assertTrue(row.hasTag(ChannelTag.VOICE));
            assertTrue(row.hasTag(ChannelTag.DATA));
        }

        assertEquals(io.github.dsheirer.channel.state.State.ENCRYPTED, traffic.getState());
    }

    @Test
    void reusesAlternateControlRowForFdmaVoiceTraffic()
    {
        Channel parent = new Channel("Test Site", ChannelType.STANDARD);
        ChannelActivityTableState table = new ChannelActivityTableState("Test Site", parent, null);
        SiteActivitySession session = new SiteActivitySession(parent, table);
        APCO25Channel channel = APCO25Channel.create(0, 459);
        channel.setFrequencyBand(new P25FrequencyBand(0, 851_006_250L, -45_000_000L, 6_250L, 12_500, 1));

        ChannelActivityRow alternate = session.alternateControl(channel);
        ChannelActivityRow traffic = session.traffic(parent, channel);
        session.addTag(channel.getDownlinkFrequency(), ChannelTag.VOICE);
        traffic.setState(io.github.dsheirer.channel.state.State.CALL);
        traffic.setTrafficGrantExpiresAt(System.currentTimeMillis() + 5_000L);

        ChannelActivityRow refreshedAlternate = session.alternateControl(channel);

        assertSame(alternate, traffic);
        assertSame(traffic, refreshedAlternate);
        assertEquals(853_875_000L, traffic.getFrequency());
        assertEquals("ACC + VC", traffic.getTagsDisplay());
        assertEquals(io.github.dsheirer.channel.state.State.CALL, traffic.getState());
        assertEquals(1, table.getRows().size());
    }

    @Test
    void retainsSeparateRowsForTdmATimeslots()
    {
        Channel parent = new Channel("Test Site", ChannelType.STANDARD);
        ChannelActivityTableState table = new ChannelActivityTableState("Test Site", parent, null);
        SiteActivitySession session = new SiteActivitySession(parent, table);
        P25FrequencyBand band = new P25FrequencyBand(1, 851_012_500L, -45_000_000L, 12_500L, 12_500, 2);
        APCO25Channel timeslotOne = APCO25Channel.create(1, 2);
        APCO25Channel timeslotTwo = APCO25Channel.create(1, 3);
        timeslotOne.setFrequencyBand(band);
        timeslotTwo.setFrequencyBand(band);

        ChannelActivityRow control = session.alternateControl(timeslotOne.getDownlinkFrequency(), "1-2");
        ChannelActivityRow trafficOne = session.traffic(parent, timeslotOne);
        ChannelActivityRow trafficTwo = session.traffic(parent, timeslotTwo);

        assertNotSame(control, trafficOne);
        assertNotSame(trafficOne, trafficTwo);
        assertEquals(trafficOne.getFrequency(), trafficTwo.getFrequency());
        assertEquals(3, table.getRows().size());
    }

    @Test
    void retainsFdmaTrafficRowWhenControlAnnouncementIsWithdrawn()
    {
        Channel parent = new Channel("Test Site", ChannelType.STANDARD);
        ChannelActivityTableState table = new ChannelActivityTableState("Test Site", parent, null);
        SiteActivitySession session = new SiteActivitySession(parent, table);
        long frequency = 853_875_000L;

        ChannelActivityRow alternate = session.alternateControl(frequency, "0-459");
        ChannelActivityRow traffic = session.announcedData(frequency, "0-459");
        session.addTag(frequency, ChannelTag.VOICE);

        assertTrue(session.reconcilePromotedControls(Set.of(), 852_400_000L).isEmpty());
        assertSame(alternate, traffic);
        assertSame(traffic, session.traffic(frequency, null));
        assertEquals(1, table.getRows().size());
    }

    private static void run(ChannelActivityModel model, Runnable runnable) throws Exception
    {
        SwingUtilities.invokeAndWait(runnable);
        assertTrue(model.awaitIdle(5, TimeUnit.SECONDS), "channel activity worker did not become idle");
    }

    private static ChannelActivityModel trafficAgeOutModel(int ageOutMilliseconds)
    {
        return new ChannelActivityModel(new AliasModel(), new NowPlayingPreference(type -> {}))
        {
            @Override
            public int getTrafficGrantAgeOutMilliseconds()
            {
                return ageOutMilliseconds;
            }
        };
    }

    private static boolean awaitTrafficState(ChannelActivityModel model, long frequency, Integer timeslot, State state,
                                             long timeout, TimeUnit timeUnit)
    {
        return awaitCondition(() -> hasTrafficState(model, frequency, timeslot, state), timeout, timeUnit);
    }

    private static boolean hasTrafficState(ChannelActivityModel model, long frequency, Integer timeslot, State state)
    {
        return trafficRows(model).stream().anyMatch(row -> row.frequencyHz() == frequency &&
            java.util.Objects.equals(timeslot, row.timeslot()) && state.name().equals(row.status()));
    }

    private static List<ChannelActivitySnapshot.Row> trafficRows(ChannelActivityModel model)
    {
        return model.getSnapshotSet().tables().stream().flatMap(table -> table.rows().stream())
            .filter(row -> ChannelActivityRow.Role.TRAFFIC.name().equals(row.role())).toList();
    }

    private static boolean awaitCondition(BooleanSupplier condition, long timeout, TimeUnit timeUnit)
    {
        long deadline = System.nanoTime() + timeUnit.toNanos(timeout);

        while(System.nanoTime() < deadline)
        {
            if(condition.getAsBoolean())
            {
                return true;
            }

            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }

        return condition.getAsBoolean();
    }

    private static AliasListDefinition p25AliasList(String name, long id)
    {
        AliasListDefinition definition = new AliasListDefinition(name, AliasListFamily.P25);
        definition.setId(id);
        return definition;
    }

    private static Alias alias(String name, long id, AliasListDefinition definition, AliasID matcher)
    {
        Alias alias = new Alias(name);
        alias.setId(id);
        alias.setAliasListDefinition(definition);
        alias.setMatchIdentifier(matcher);
        return alias;
    }

    private static Channel trunkedChannel(String name, String system, String site,
                                           DecodeConfiguration decodeConfig,
                                           long frequency)
    {
        Channel channel = new Channel(name, ChannelType.STANDARD);
        channel.setSystem(system);
        channel.setSite(site);
        channel.setDecodeConfiguration(decodeConfig);
        SourceConfigTuner source = new SourceConfigTuner();
        source.setFrequency(frequency);
        channel.setSourceConfiguration(source);
        return channel;
    }

    private static DecodeConfigDMR trunkedDmrConfig()
    {
        DecodeConfigDMR configuration = new DecodeConfigDMR();
        configuration.setChannelMode(DMRChannelMode.TRUNKED);
        return configuration;
    }

    private static ControlChannelQualitySnapshot quality(Channel channel, long frequency, long timestamp,
                                                         boolean active)
    {
        return new ControlChannelQualitySnapshot(channel, channel.getPersistedConfigurationId(), frequency,
            timestamp, active,
            -20.5, -21.0, -25.0, -18.0, 97.5, 100, 1, 3, 0, 0, timestamp - 1);
    }

}
