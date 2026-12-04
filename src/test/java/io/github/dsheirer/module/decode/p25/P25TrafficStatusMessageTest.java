/*
 * *****************************************************************************
 * Copyright (C) 2026
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * *****************************************************************************
 */
package io.github.dsheirer.module.decode.p25;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.Role;
import io.github.dsheirer.identifier.radio.FullyQualifiedRadioIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.status.APCO25UnitStatus;
import io.github.dsheirer.module.decode.p25.identifier.status.APCO25UserStatus;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCSourceIDExtension;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCStatusUpdate;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.standard.LCStatusUpdateExtended;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.MultiFragmentContinuationMessage;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.StatusUpdateAbbreviated;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.StatusUpdateExtendedLCCH;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.StatusUpdateExtendedVCH;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Constructed decoded fields, not captured traffic or FEC/CRC vectors. TIA-102.AABC-E (April 2019),
 * 2.3.29/Figure 2.3.29-1 defines User Status before Unit Status. TIA-102.AABF-D (April 2015), 7.3.18 and
 * 7.3.30 (PDF 29/38, printed 18/27) place Status in LC octets 1-2; its Status definition refers to AABC.
 * TIA-102.BBAD-A (November 2019), 3.41/Figures 91-94 (PDF 79-80, printed 59-60) place Status in MAC
 * octets 3-4 or 4-5 (one-based); 4.17/Table 13 refers to AABC 2.3.29 for the field contents.
 */
class P25TrafficStatusMessageTest
{
    private static final int SOURCE = 0x010203;
    private static final int TARGET = 0x040506;
    private static final int[][] STATUS_PAIRS = {
        {0x12, 0x34}, {0x00, 0xFF}, {0xFF, 0x00}, {0xEF, 0xF0}, {0xF0, 0xEF}, {0x00, 0x00}, {0xFF, 0xFF}
    };

    @TestFactory
    Stream<DynamicTest> userOctetPrecedesUnitOctetWithoutChangingParticipants()
    {
        return Arrays.stream(Format.values()).flatMap(format -> Arrays.stream(STATUS_PAIRS).flatMap(pair ->
            (format.isMac() ? IntStream.of(0, 13) : IntStream.of(0)).mapToObj(offset ->
                DynamicTest.dynamicTest(format + " user=" + pair[0] + " unit=" + pair[1] + " offset=" + offset, () ->
                {
                    StatusDecoder decoder = format.decode(pair[0], pair[1], offset);
                    Identifier user = decoder.user().get();
                    Identifier unit = decoder.unit().get();
                    assertEquals(pair[0], assertInstanceOf(APCO25UserStatus.class, user).getValue());
                    assertEquals(pair[1], assertInstanceOf(APCO25UnitStatus.class, unit).getValue());
                    assertEquals(Role.STATUS, user.getRole());
                    assertEquals(Role.STATUS, unit.getRole());
                    assertSame(user, decoder.user().get());
                    assertSame(unit, decoder.unit().get());
                    assertTrue(decoder.text().get().contains(" USER:" + pair[0]));
                    assertTrue(decoder.text().get().contains(" UNIT:" + pair[1]));

                    Identifier source = decoder.source().get();
                    Identifier target = decoder.target().get();
                    assertEquals(SOURCE, source.getValue());
                    assertEquals(TARGET, target.getValue());
                    assertEquals(Role.FROM, source.getRole());
                    assertEquals(Role.TO, target.getRole());
                    for(Identifier participant : List.of(source, target))
                    {
                        if(participant instanceof FullyQualifiedRadioIdentifier qualified)
                        {
                            assertEquals(0x12345, qualified.getWacn());
                            assertEquals(0x123, qualified.getSystem());
                            assertEquals(participant == source ? SOURCE : TARGET, qualified.getRadio());
                        }
                    }

                    List<Identifier> identifiers = decoder.identifiers().get();
                    assertTrue(identifiers.contains(source));
                    assertTrue(identifiers.contains(target));
                    //The LCCH parser currently exports participant identifiers only; preserve that contract.
                    boolean exportsStatus = format != Format.MAC_EXTENDED_LCCH;
                    assertEquals(exportsStatus, identifiers.contains(user));
                    assertEquals(exportsStatus, identifiers.contains(unit));
                    assertEquals(exportsStatus ? 4 : 2, identifiers.size());
                }))));
    }

    private enum Format
    {
        LC_UPDATE, LC_UPDATE_EXTENDED, MAC_ABBREVIATED, MAC_EXTENDED_VCH, MAC_EXTENDED_LCCH;

        private boolean isMac()
        {
            return this != LC_UPDATE && this != LC_UPDATE_EXTENDED;
        }

        private StatusDecoder decode(int user, int unit, int offset)
        {
            return switch(this)
            {
                case LC_UPDATE ->
                {
                    var message = new LCStatusUpdate(octets(0, 0x54, user, unit, 4, 5, 6, 1, 2, 3));
                    yield new StatusDecoder(message::getUserStatus, message::getUnitStatus, message::getIdentifiers,
                        message::toString, message::getSourceAddress, message::getTargetAddress);
                }
                case LC_UPDATE_EXTENDED ->
                {
                    var message = new LCStatusUpdateExtended(octets(0, 0x5A, user, unit, 4, 5, 6, 1, 2, 3),
                        1_000L, false);
                    message.setSourceIDExtension(new LCSourceIDExtension(
                        octets(0, 0x49, 0, 0x12, 0x34, 0x51, 0x23, 1, 2, 3), 1_000L, false));
                    yield new StatusDecoder(message::getUserStatus, message::getUnitStatus, message::getIdentifiers,
                        message::toString, message::getSourceAddress, message::getTargetAddress);
                }
                case MAC_ABBREVIATED ->
                {
                    var message = new StatusUpdateAbbreviated(
                        octets(offset, 0x58, 10, user, unit, 4, 5, 6, 1, 2, 3), offset);
                    yield new StatusDecoder(message::getUserStatus, message::getUnitStatus, message::getIdentifiers,
                        message::toString, message::getSourceAddress, message::getTargetAddress);
                }
                case MAC_EXTENDED_VCH ->
                {
                    var message = new StatusUpdateExtendedVCH(
                        octets(offset, 0xD8, 14, user, unit, 4, 5, 6, 0x12, 0x34, 0x51, 0x23, 1, 2, 3), offset);
                    yield new StatusDecoder(message::getUserStatus, message::getUnitStatus, message::getIdentifiers,
                        message::toString, message::getSourceSUID, message::getTargetAddress);
                }
                case MAC_EXTENDED_LCCH ->
                {
                    var message = new StatusUpdateExtendedLCCH(octets(offset, 0xD9, 18, 25, user, unit, 4, 5, 6,
                        0x12, 0x34, 0x51, 0x23, 1, 2, 3, 1, 2, 3), offset);
                    message.addContinuationMessage(new MultiFragmentContinuationMessage(
                        octets(offset, 0x10, 11, 0x12, 0x34, 0x51, 0x23, 4, 5, 6, 0, 0), offset));
                    assertTrue(message.isComplete());
                    yield new StatusDecoder(message::getUserStatus, message::getUnitStatus, message::getIdentifiers,
                        message::toString, message::getSourceSUID, message::getTargetSUID);
                }
            };
        }
    }

    private static CorrectedBinaryMessage octets(int offset, int... values)
    {
        CorrectedBinaryMessage message = new CorrectedBinaryMessage(offset + values.length * 8);
        //A non-byte-aligned prefix catches parsers that accidentally ignore their MAC structure offset.
        for(int bit = 0; bit < offset; bit++)
        {
            message.set(bit);
        }
        for(int octet = 0; octet < values.length; octet++)
        {
            for(int bit = 0; bit < 8; bit++)
            {
                if((values[octet] & (0x80 >> bit)) != 0)
                {
                    message.set(offset + octet * 8 + bit);
                }
            }
        }
        return message;
    }

    private record StatusDecoder(Supplier<Identifier> user, Supplier<Identifier> unit,
                                 Supplier<List<Identifier>> identifiers, Supplier<String> text,
                                 Supplier<Identifier> source, Supplier<Identifier> target)
    {
    }
}
