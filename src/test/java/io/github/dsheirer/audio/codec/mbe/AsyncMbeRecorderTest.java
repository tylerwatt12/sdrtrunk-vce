/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.audio.codec.mbe;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.alias.Alias;
import io.github.dsheirer.alias.AliasList;
import io.github.dsheirer.alias.AliasListDefinition;
import io.github.dsheirer.alias.AliasListFamily;
import io.github.dsheirer.alias.id.talkgroup.Talkgroup;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.message.IMessage;
import io.github.dsheirer.preference.UserPreferences;
import io.github.dsheirer.preference.directory.DirectoryPreference;
import io.github.dsheirer.protocol.Protocol;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AsyncMbeRecorderTest
{
    @TempDir Path directory;

    @Test void blockedDiskAndSaturatedQueueNeverRunAssemblyOrWritingOnProducer() throws Exception
    {
        var recorder = new BlockingRecorder();
        var async = new AsyncMbeRecorder(recorder, null, true, 2);
        async.start();
        try
        {
            async.getMessageListener().receive(new Message(1));
            assertTrue(recorder.entered.await(2, TimeUnit.SECONDS));
            // A blocked disk cannot prevent this separate producer from finishing its bounded offers.
            var producer = new Thread(() -> {
                for(int i = 0; i < 1000; i++) async.getMessageListener().receive(new Message(2));
            }, "test-decoder");
            producer.start(); producer.join(2000);
            assertFalse(producer.isAlive(), "decoder waited for blocked MBE storage");
            async.stop(); // Also must not wait for disk.
        }
        finally { recorder.release.countDown(); async.stop(); }
        async.completion().get(3, TimeUnit.SECONDS);
        assertEquals("mbe-recording", recorder.writerThread);
        assertEquals(1, recorder.writes.get());
        assertTrue(recorder.discards.get() >= 2, "overflow must discard the interrupted sequence");
        try(var files = Files.list(directory)) { assertEquals(1, files.count()); }
    }

    @Test void restartingWhileOldStorageIsBlockedDoesNotWaitOrReuseItsDelegateConcurrently() throws Exception
    {
        var recorder = new BlockingRecorder();
        var async = new AsyncMbeRecorder(recorder, null, true, 2);
        async.start();
        try
        {
            async.getMessageListener().receive(new Message(1));
            assertTrue(recorder.entered.await(2, TimeUnit.SECONDS));
            var restart = new Thread(() -> {
                async.stop(); async.start();
                async.getMessageListener().receive(new Message(2));
                async.stop();
            }, "test-channel-restart");
            restart.start(); restart.join(2000);
            assertFalse(restart.isAlive(), "channel restart waited for old MBE storage");
            assertEquals(1, recorder.secondReceived.getCount(), "new session must not concurrently use the delegate");
        }
        finally { recorder.release.countDown(); async.stop(); }
        async.completion().get(3, TimeUnit.SECONDS);
        assertEquals(0, recorder.secondReceived.getCount(), "replacement session must drain accepted messages");
        assertEquals(1, recorder.writes.get());
    }

    @Test void completedFilesAppearOnlyAfterJsonClosesAndKeepTheSameContents() throws Exception
    {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sequence = new MBECallSequence("APCO25-PHASE1")
        {
            @Override public List<VoiceFrame> getVoiceFrames()
            {
                entered.countDown();
                try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
                catch(InterruptedException exception) { throw new AssertionError(exception); }
                return super.getVoiceFrames();
            }
        };
        for(int frame = 0; frame < 5; frame++) sequence.addVoiceFrame(frame * 20, "00".repeat(18));
        var recorder = new ReferenceRecorder();
        var writer = new Thread(() -> recorder.writeCallSequence(sequence));
        writer.start();
        try
        {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            try(var paths = Files.list(directory))
            {
                var names = paths.map(path -> path.getFileName().toString()).toList();
                assertEquals(1, names.size());
                assertTrue(names.getFirst().endsWith(".tmp"));
                assertTrue(names.stream().noneMatch(name -> name.endsWith(".mbe")));
            }
        }
        finally { release.countDown(); writer.join(3000); }
        assertFalse(writer.isAlive());
        try(var paths = Files.list(directory))
        {
            var files = paths.toList(); assertEquals(1, files.size());
            assertTrue(files.getFirst().toString().endsWith(".mbe"));
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            assertEquals(mapper.readTree(mapper.writeValueAsBytes(sequence)), mapper.readTree(files.getFirst().toFile()));
        }
    }

    @Test void failedSerializationLeavesNeitherCompletedFileNorTemporaryFile() throws Exception
    {
        var sequence = new MBECallSequence("DMR")
        { @Override public List<VoiceFrame> getVoiceFrames() { throw new IllegalStateException("Injected write failure"); } };
        for(int frame = 0; frame < 5; frame++) sequence.addVoiceFrame(frame * 20, "00".repeat(9));
        new ReferenceRecorder().writeCallSequence(sequence);
        try(var paths = Files.list(directory)) { assertEquals(0, paths.count()); }
    }

    @Test void filenameReferencesFreezeAtIngressAndStayWithTheCorrectTimeslotAndCall() throws Exception
    {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var recorder = new ReferenceRecorder()
        {
            private boolean blocked;
            @Override public void receive(IMessage message)
            {
                if(!blocked)
                {
                    blocked = true; entered.countDown();
                    try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
                    catch(InterruptedException exception) { throw new AssertionError(exception); }
                }
                super.receive(message);
            }
        };
        var async = new AsyncMbeRecorder(recorder, null, true);
        var bus = new com.google.common.eventbus.EventBus();
        async.setInterModuleEventBus(bus);
        async.start();
        try
        {
            bus.post(new io.github.dsheirer.audio.call.AudioActivityCallEvent("first-call", 1));
            async.getMessageListener().receive(new Message(1, 1));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            bus.post(new io.github.dsheirer.audio.call.AudioActivityCallEvent("other-timeslot", 2));
            async.getMessageListener().receive(new Message(1, 2));
            bus.post(new io.github.dsheirer.audio.call.AudioActivityCallEvent("next-call", 1));
            async.getMessageListener().receive(new Message(2, 1)); // Flush first after the next binding arrives.
            async.getMessageListener().receive(new Message(1, 1));
        }
        finally { release.countDown(); async.stop(); }
        async.completion().get(3, TimeUnit.SECONDS);
        try(var paths = Files.list(directory))
        {
            var files = paths.toList(); assertEquals(3, files.size());
            for(String token: List.of("first-call", "other-timeslot", "next-call"))
            {
                String reference = io.github.dsheirer.audio.call.SourceCallReference.fromToken(token);
                Path file = files.stream().filter(path -> path.toString().endsWith("_call-" + reference + ".mbe"))
                    .findFirst().orElseThrow();
                var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(file.toFile());
                assertEquals(5, json.path("frames").size());
                assertFalse(json.has("recordingCallReference"));
                assertFalse(json.has("recordingReferenceSupplier"));
                assertEquals(2, json.path("version").asInt());
            }
        }
    }

    @Test void completedOldBindingsAndMixedCallsCannotClaimAReference() throws Exception
    {
        var recorder = new ReferenceRecorder();
        var async = new AsyncMbeRecorder(recorder, null, true);
        async.start();
        try
        {
            var old = new io.github.dsheirer.audio.call.CallAttribution("old-call"); old.complete();
            async.activityCallBound(new io.github.dsheirer.audio.call.AudioActivityCallEvent("old-call", 0, old));
            async.getMessageListener().receive(new Message(1));
            async.getMessageListener().receive(new Message(2));
            async.activityCallBound(new io.github.dsheirer.audio.call.AudioActivityCallEvent("call-a", 0));
            async.getMessageListener().receive(new Message(1));
            async.activityCallBound(new io.github.dsheirer.audio.call.AudioActivityCallEvent("call-b", 0));
            async.getMessageListener().receive(new Message(1));
        }
        finally { async.stop(); }
        async.completion().get(3, TimeUnit.SECONDS);
        try(var paths = Files.list(directory))
        {
            var files = paths.toList(); assertEquals(2, files.size());
            assertTrue(files.stream().noneMatch(path -> path.toString().contains("_call-")));
        }
    }

    @Test void allExistingCodecFamiliesUseIndependentAliasSelections()
    {
        for(var entry: List.of(new Object[]{"APCO25-PHASE1", Protocol.APCO25, AliasListFamily.P25},
            new Object[]{"APCO25-PHASE2", Protocol.APCO25, AliasListFamily.P25},
            new Object[]{"DMR", Protocol.DMR, AliasListFamily.DMR},
            new Object[]{"NXDN", Protocol.NXDN, AliasListFamily.NXDN}))
        {
            var definition = new AliasListDefinition("Test", (AliasListFamily)entry[2]);
            var aliases = new AliasList(definition);
            Alias selected = new Alias("Dispatch");
            selected.setMatchIdentifier(new Talkgroup((Protocol)entry[1], 123));
            selected.setRecordMbe(true); selected.setRecordable(false);
            aliases.addAlias(selected);
            var sequence = new MBECallSequence((String)entry[0]);
            sequence.setCallType(entry[1] == Protocol.NXDN ? "GROUP CONFERENCE" : "GROUP");
            sequence.setToIdentifier("123");
            assertTrue(aliases.isMbeRecordingEnabled());
            assertTrue(MbeAliasRecordingPolicy.matches(aliases, sequence, null));
            sequence.setToIdentifier("124");
            assertFalse(MbeAliasRecordingPolicy.matches(aliases, sequence, null));
        }
    }

    @Test void disablingAndReenablingCaptureCannotJoinFramesAcrossTheGap() throws Exception
    {
        var aliases = new AliasList(new AliasListDefinition("Test", AliasListFamily.P25));
        var alias = new Alias("Dispatch");
        alias.setMatchIdentifier(new Talkgroup(Protocol.APCO25, 123));
        alias.setRecordMbe(true); aliases.addAlias(alias);
        var firstFrames = new CountDownLatch(5);
        var recorder = new MBECallSequenceRecorder(preferences(), 851000000, "Test", "Test")
        {
            private MBECallSequence sequence;
            @Override public void receive(IMessage message)
            {
                if(message.getTimestamp() == 2) { stop(); return; }
                if(sequence == null)
                {
                    sequence = newCallSequence("APCO25-PHASE1", 0);
                    sequence.setCallType("GROUP"); sequence.setToIdentifier("123");
                }
                sequence.addVoiceFrame(message.getTimestamp(), "00".repeat(18));
                firstFrames.countDown();
            }
            @Override public void stop()
            {
                writeCallSequence(sequence);
                sequence = null;
            }
        };
        var async = new AsyncMbeRecorder(recorder, aliases, false);
        async.start();
        try
        {
            for(int i = 0; i < 5; i++) async.getMessageListener().receive(new Message(1));
            assertTrue(firstFrames.await(2, TimeUnit.SECONDS));
            aliases.removeAlias(alias); alias.setRecordMbe(false); aliases.addAlias(alias);
            async.getMessageListener().receive(new Message(1)); // Disabled capture establishes a gap.
            aliases.removeAlias(alias); alias.setRecordMbe(true); aliases.addAlias(alias);
            for(int i = 0; i < 5; i++) async.getMessageListener().receive(new Message(1));
            async.getMessageListener().receive(new Message(2));
        }
        finally { async.stop(); }
        async.completion().get(3, TimeUnit.SECONDS);
        try(var files = Files.list(directory))
        {
            var paths = files.toList(); assertEquals(1, paths.size());
            var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(paths.getFirst().toFile());
            assertEquals(5, json.path("frames").size());
            assertFalse(json.has("recordingIdentifiers"));
        }
    }

    private class ReferenceRecorder extends MBECallSequenceRecorder
    {
        private final MBECallSequence[] sequences = new MBECallSequence[3];
        ReferenceRecorder() { super(preferences(), 851000000, "Test", "Test"); }
        @Override public void receive(IMessage message)
        {
            int slot = message.getTimeslot();
            if(message.getTimestamp() == 2) { flush(slot); return; }
            if(sequences[slot] == null) sequences[slot] = newCallSequence("APCO25-PHASE1", slot);
            for(int frame = 0; frame < 5; frame++) sequences[slot].addVoiceFrame(frame * 20, "00".repeat(18));
        }
        private void flush(int slot)
        {
            writeCallSequence(sequences[slot], slot > 0 ? "TS" + slot : null, slot);
            sequences[slot] = null;
        }
        @Override public void stop() { for(int slot = 0; slot < sequences.length; slot++) flush(slot); }
    }

    private class BlockingRecorder extends MBECallSequenceRecorder
    {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicInteger writes = new AtomicInteger(), discards = new AtomicInteger();
        final CountDownLatch secondReceived = new CountDownLatch(1);
        String writerThread;
        BlockingRecorder() { super(preferences(), 851000000, "Test", "Test"); }
        @Override public void receive(IMessage message)
        {
            if(message.getTimestamp() == 1) writeCallSequence(sequence());
            else if(message.getTimestamp() == 2) secondReceived.countDown();
        }
        @Override protected void writeCallSequence(MBECallSequence sequence, String tag, int timeslot)
        {
            writerThread = Thread.currentThread().getName();
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch(InterruptedException exception) { throw new AssertionError(exception); }
            super.writeCallSequence(sequence, tag, timeslot);
            writes.incrementAndGet();
        }
        @Override public void stop() { discards.incrementAndGet(); }
        private MBECallSequence sequence()
        {
            var sequence = new MBECallSequence("APCO25-PHASE1");
            sequence.setCallType("GROUP"); sequence.setToIdentifier("123");
            for(int i = 0; i < 5; i++) sequence.addVoiceFrame(i * 20, "00".repeat(18));
            return sequence;
        }
    }

    private UserPreferences preferences()
    {
        return new UserPreferences()
        {
            private final DirectoryPreference recording = new DirectoryPreference(type -> {})
            { @Override public Path getDirectoryRecording() { return directory; } };
            @Override public DirectoryPreference getDirectoryPreference() { return recording; }
        };
    }

    private record Message(long getTimestamp, int getTimeslot) implements IMessage
    {
        Message(long timestamp) { this(timestamp, 0); }
        public long getTimestamp() { return getTimestamp; }
        public boolean isValid() { return true; }
        public Protocol getProtocol() { return Protocol.APCO25; }
        public int getTimeslot() { return getTimeslot; }
        public List<Identifier> getIdentifiers() { return List.of(); }
    }
}
