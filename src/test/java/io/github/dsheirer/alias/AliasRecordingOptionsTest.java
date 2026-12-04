/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.alias;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.alias.id.talkgroup.Talkgroup;
import io.github.dsheirer.protocol.Protocol;
import java.util.List;
import org.junit.jupiter.api.Test;

class AliasRecordingOptionsTest
{
    @Test void transcriptionChoiceIsCapturedWithoutChangingAudioRecording()
    {
        var list = new AliasList(new AliasListDefinition("County", AliasListFamily.P25));
        var alias = new Alias("Unit chatter");
        alias.setMatchIdentifier(new Talkgroup(Protocol.APCO25, 123));
        alias.setRecordable(true); alias.setTranscribeRecordings(false); list.addAlias(alias);
        var ids = new io.github.dsheirer.identifier.IdentifierCollection(List.of(
            io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup.create(123)));
        var snapshot = new io.github.dsheirer.audio.call.AudioCallSnapshot(
            new io.github.dsheirer.audio.call.AudioCallId(1, 1, 0), null, list, ids, java.util.Set.of(),
            1000, 2000, 1, 1, 1000, 2000, false, true,
            io.github.dsheirer.audio.call.CallEncryptionState.CLEAR, true, null, null,
            new io.github.dsheirer.audio.call.CallLegId(1, 1, 0), null, null);
        var captured = io.github.dsheirer.audio.call.ResolvedCallPolicy.capture(snapshot);
        assertTrue(captured.recordAudio());
        assertFalse(captured.transcribeRecordings());
        alias.setTranscribeRecordings(true);
        assertFalse(captured.transcribeRecordings(), "A later edit cannot change a queued recording decision");
        assertTrue(io.github.dsheirer.audio.call.ResolvedCallPolicy.capture(snapshot).transcribeRecordings());
    }

    @Test void defaultsAndCsvRoundTripKeepThreeIndependentChoices()
    {
        var alias = new Alias("Fire Dispatch");
        alias.setMatchIdentifier(new Talkgroup(Protocol.APCO25, 123));
        assertFalse(alias.isRecordMbe());
        assertTrue(alias.isTranscribeRecordings());
        alias.setRecordable(false);
        alias.setRecordMbe(true);
        alias.setTranscribeRecordings(false);
        String csv = AliasTransferCsv.write(List.of(AliasTransferCsv.fields(alias, "County", List.of(), List.of())));
        Alias restored = AliasTransferCsv.read(csv, AliasTransferCsv.Format.VCE,
            new AliasListDefinition("County", AliasListFamily.P25)).getFirst().alias();
        assertFalse(restored.isRecordable());
        assertTrue(restored.isRecordMbe());
        assertFalse(restored.isTranscribeRecordings());
        Alias copy = AliasFactory.copyOf(restored);
        assertTrue(copy.isRecordMbe());
        assertFalse(copy.isTranscribeRecordings());
    }
}
