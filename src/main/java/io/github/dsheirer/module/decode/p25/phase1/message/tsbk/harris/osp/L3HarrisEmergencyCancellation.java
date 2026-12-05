/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.tsbk.harris.osp;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup;
import io.github.dsheirer.module.decode.p25.phase1.P25P1DataUnitID;
import io.github.dsheirer.module.decode.p25.phase1.message.tsbk.OSPMessage;
import java.util.List;

/** Harris A4:22 cancellation signaling, not a new alarm. The network prefix remains opaque. */
public class L3HarrisEmergencyCancellation extends OSPMessage
{
    public L3HarrisEmergencyCancellation(P25P1DataUnitID duid, CorrectedBinaryMessage message, int nac, long timestamp)
    {
        super(duid, message, nac, timestamp);
    }

    public Identifier getGroupAddress() { return APCO25Talkgroup.create(getInt(IntField.length16(40))); }
    public int getNetworkAddress() { return getInt(IntField.length24(56)); }
    public boolean hasCancellationSentinel() { return getNetworkAddress() == 0xFFFFFD; }
    public String getOpaquePrefix() { return getMessage().getHex(IntField.length24(16)); }
    @Override public List<Identifier> getIdentifiers() { return List.of(getGroupAddress()); }
    @Override public String toString()
    {
        return getMessageStub() + " GROUP:" + getGroupAddress() + " NETWORK:" +
            String.format("%06X", getNetworkAddress()) + " OPAQUE:" + getOpaquePrefix() +
            (hasCancellationSentinel() ? "" : " (UNRECOGNIZED SENTINEL)");
    }
}
