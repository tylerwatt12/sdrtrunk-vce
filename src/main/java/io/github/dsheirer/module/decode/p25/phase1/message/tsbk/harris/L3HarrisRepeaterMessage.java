/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.tsbk.harris;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25RadioIdentifier;
import io.github.dsheirer.module.decode.p25.phase1.P25P1DataUnitID;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.TSBKMessage;
import io.github.dsheirer.module.decode.p25.reference.Direction;
import java.util.List;

/** Direction-qualified A4 repeater exchange. An observed response/echo does not establish service acceptance. */
public class L3HarrisRepeaterMessage extends TSBKMessage
{
    private final Direction mDirection;

    public L3HarrisRepeaterMessage(Direction direction, P25P1DataUnitID duid, CorrectedBinaryMessage message,
                                  int nac, long timestamp)
    {
        super(duid, message, nac, timestamp);
        mDirection = direction;
    }

    @Override public Direction getDirection() { return mDirection; }
    public int getRfss() { return getInt(IntField.length8(16)); }
    public int getSite() { return getInt(IntField.length8(24)); }
    public String getOpaqueTail() { return getMessage().getSubMessage(32, 80).toHexString(); }
    public boolean isAvailabilityRequest() { return mDirection == Direction.INBOUND && getOpcodeNumber() == 0x2C; }
    public boolean hasRequestReservedTail() { return getInt(IntField.length24(56)) == 0; }
    public String getDescription()
    {
        if(isAvailabilityRequest()) return "L3Harris repeater availability request";
        return mDirection == Direction.OUTBOUND ? "L3Harris repeater availability response (acceptance unconfirmed)" :
            "L3Harris repeater activation request (acceptance unconfirmed)";
    }
    @Override public List<Identifier> getIdentifiers()
    {
        return isAvailabilityRequest() ? List.of(APCO25RadioIdentifier.createFrom(getInt(IntField.length24(32)))) : List.of();
    }
    @Override public String toString()
    {
        return getDescription() + " RFSS:" + getRfss() + " SITE:" + getSite() +
            (isAvailabilityRequest() ? " SOURCE:" + getIdentifiers().getFirst() +
                " RESERVED:" + getMessage().getHex(IntField.length24(56)) : " OPAQUE:" + getOpaqueTail());
    }
}
