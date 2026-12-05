/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.pdu.umbtc;

import io.github.dsheirer.bits.BinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.radio.RadioIdentifier;
import io.github.dsheirer.module.decode.dmr.identifier.P25Location;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25RadioIdentifier;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUSequence;
import io.github.dsheirer.module.decode.p25.phase1.message.pdu.PDUSequenceMessage;
import io.github.dsheirer.module.decode.p25.reference.MotorolaLocationReport;
import io.github.dsheirer.module.decode.p25.reference.PDUFormat;
import io.github.dsheirer.module.decode.p25.reference.Vendor;
import java.util.List;
import org.jdesktop.swingx.mapviewer.GeoPosition;

/** Actual unconfirmed 0x20 packet body, APX public reference 1.0 §6.5. No new RF bearer or inferred date. */
public class MotorolaConventionalLocation extends PDUSequenceMessage
{
    private final MotorolaLocationReport mReport;
    private final P25Location mLocation;
    private final GeoPosition mGeoPosition;
    public MotorolaConventionalLocation(PDUSequence sequence, int nac, long timestamp)
    {
        super(sequence, nac, timestamp);
        if(!matches(sequence)) throw new IllegalArgumentException("not a validated conventional Motorola location packet");
        BinaryMessage payload = sequence.getDataBlockPayload();
        mReport = new MotorolaLocationReport(payload.getInt(8, 15), payload.getInt(16, 39), payload.getInt(40, 63),
            payload.getInt(64, 71), payload.getInt(72, 79));
        mLocation = mReport.validPoint() ? P25Location.createFrom(mReport.latitude(), mReport.longitude()) : null;
        mGeoPosition = mReport.validPoint() ? new GeoPosition(mReport.latitude(), mReport.longitude()) : null;
    }
    public static boolean matches(PDUSequence sequence)
    {
        var header = sequence.getHeader();
        if(!sequence.isValid() || header.getFormat() != PDUFormat.UNCONFIRMED_MULTI_BLOCK_TRUNKING_CONTROL ||
            header.getVendor() != Vendor.MOTOROLA || header.isOutbound() || header.getBlocksToFollowCount() != 2 ||
            header.getMessage().getInt(10, 15) != 61 || header.getMessage().getInt(59, 63) != 10 ||
            header.getMessage().getInt(74, 79) != 0) return false;
        BinaryMessage payload = sequence.getDataBlockPayload();
        if(payload.size() != 192 || payload.getInt(0, 7) != 0x20) return false;
        for(int bit = 80; bit < 160; bit++) if(payload.get(bit)) return false;
        return true;
    }
    public MotorolaLocationReport getReport() { return mReport; }
    public RadioIdentifier getSource()
    {
        return APCO25RadioIdentifier.createFrom(getPDUSequence().getHeader().getMessage().getInt(24, 47));
    }
    public P25Location getLocation() { return mLocation; }
    public GeoPosition getGeoPosition() { return mGeoPosition; }
    @Override public List<Identifier> getIdentifiers()
    {
        return getLocation() == null ? List.of(getSource()) : List.of(getSource(), getLocation());
    }
    @Override public String toString()
    {
        return "NAC:" + getNAC() + " " + mReport.eventDescription() + " SOURCE:" + getSource() +
            (mReport.validPoint() ? " LAT:" + mReport.latitude() + " LON:" + mReport.longitude() : "");
    }
}
