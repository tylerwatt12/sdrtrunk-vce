/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.audio.codec.mbe;

import io.github.dsheirer.alias.Alias;
import io.github.dsheirer.alias.AliasList;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.IdentifierCollection;
import io.github.dsheirer.identifier.Role;
import io.github.dsheirer.identifier.integer.IntegerIdentifier;
import io.github.dsheirer.identifier.patch.PatchGroupIdentifier;
import io.github.dsheirer.module.decode.dmr.identifier.DMRRadio;
import io.github.dsheirer.module.decode.dmr.identifier.DMRTalkgroup;
import io.github.dsheirer.module.decode.nxdn.identifier.NXDNRadioIdentifier;
import io.github.dsheirer.module.decode.nxdn.identifier.NXDNTalkgroupIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25RadioIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup;

/** Worker-only selection using the channel's Alias List and the sequence's actual source/destination. */
final class MbeAliasRecordingPolicy
{
    private MbeAliasRecordingPolicy() {}

    static boolean matches(AliasList aliases, MBECallSequence sequence, IdentifierCollection context)
    {
        if(aliases == null) return false;
        return selected(aliases, identity(sequence, sequence.getToIdentifier(), Role.TO, context)) ||
            selected(aliases, identity(sequence, sequence.getFromIdentifier(), Role.FROM, context));
    }

    private static boolean selected(AliasList aliases, Identifier<?> identifier)
    {
        return identifier != null && aliases.getAliases(identifier).stream().anyMatch(Alias::isRecordMbe);
    }

    private static Identifier<?> identity(MBECallSequence sequence, String value, Role role,
                                           IdentifierCollection context)
    {
        Identifier<?> captured = matchingIdentity(context, role, value);
        if(captured == null) captured = matchingIdentity(sequence.getRecordingIdentifiers(), role, value);
        if(captured != null) return captured;
        int number;
        try { number = Integer.parseInt(value); }
        catch(NumberFormatException exception) { return null; }
        if(number <= 0) return null;
        boolean group = role == Role.TO && ("GROUP".equals(sequence.getCallType()) ||
            "GROUP BROADCAST".equals(sequence.getCallType()) || "GROUP CONFERENCE".equals(sequence.getCallType()));
        return switch(sequence.getProtocol())
        {
            case "APCO25", "APCO25-PHASE1", "APCO25-PHASE2" -> group ? APCO25Talkgroup.create(number) :
                role == Role.TO ? APCO25RadioIdentifier.createTo(number) : APCO25RadioIdentifier.createFrom(number);
            case "DMR" -> group ? DMRTalkgroup.create(number) : role == Role.TO ? DMRRadio.createTo(number) :
                DMRRadio.createFrom(number);
            case "NXDN" -> group ? NXDNTalkgroupIdentifier.createTo(number) : role == Role.TO ?
                NXDNRadioIdentifier.createTo(number) : NXDNRadioIdentifier.createFrom(number);
            default -> null;
        };
    }
    private static Identifier<?> matchingIdentity(IdentifierCollection context, Role role, String value)
    {
        if(context == null) return null;
        Identifier<?> identity = role == Role.TO ? context.getToIdentifier() : context.getFromIdentifier();
        if(identity == null || value == null) return null;
        if(value.equals(identity.toString())) return identity;
        if(identity instanceof IntegerIdentifier integer && value.equals(Integer.toString(integer.getValue()))) return identity;
        if(identity instanceof PatchGroupIdentifier patch &&
            value.equals(Integer.toString(patch.getValue().getPatchGroup().getValue()))) return identity;
        return null;
    }

}
