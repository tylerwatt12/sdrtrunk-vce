/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.radio.RadioIdentifier;
import io.github.dsheirer.identifier.talkgroup.TalkgroupIdentifier;
import io.github.dsheirer.module.decode.dmr.identifier.P25Location;
import io.github.dsheirer.module.decode.p25.IServiceOptionsProvider;
import io.github.dsheirer.module.decode.p25.identifier.radio.APCO25RadioIdentifier;
import io.github.dsheirer.module.decode.p25.identifier.talkgroup.APCO25Talkgroup;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.MacStructureVendor;
import io.github.dsheirer.module.decode.p25.reference.MotorolaLocationReport;
import io.github.dsheirer.module.decode.p25.reference.Vendor;
import io.github.dsheirer.module.decode.p25.reference.VoiceServiceOptions;
import java.util.ArrayList;
import java.util.List;
import org.jdesktop.swingx.mapviewer.GeoPosition;

/** Inbound group/supergroup Location on PTT, TIA-102.BBAD-A-1 (2025) §3.101. */
public class MotorolaPttLocation extends MacStructureVendor implements IServiceOptionsProvider
{
    private final MotorolaLocationReport mReport;
    private final P25Location mLocation;
    private final GeoPosition mGeoPosition;
    public MotorolaPttLocation(CorrectedBinaryMessage message, int offset)
    {
        super(message, offset);
        if(message.size() - offset < 136 || getOpcodeNumber() != 0xA1 || getVendor() != Vendor.MOTOROLA ||
            bits(16, 23) != 17) throw new IllegalArgumentException("Motorola PTT location requires A1 90 11 and seventeen octets");
        mReport = new MotorolaLocationReport(bits(24, 31), bits(72, 95), bits(96, 119), bits(120, 127), bits(128, 135));
        mLocation = mReport.validPoint() ? P25Location.createFrom(mReport.latitude(), mReport.longitude()) : null;
        mGeoPosition = mReport.validPoint() ? new GeoPosition(mReport.latitude(), mReport.longitude()) : null;
    }
    private int bits(int first, int last) { return getMessage().getInt(getOffset() + first, getOffset() + last); }
    public MotorolaLocationReport getReport() { return mReport; }
    public RadioIdentifier getSource() { return APCO25RadioIdentifier.createFrom(bits(48, 71)); }
    public TalkgroupIdentifier getGroup() { return APCO25Talkgroup.create(bits(32, 47)); }
    public P25Location getLocation() { return mLocation; }
    public GeoPosition getGeoPosition() { return mGeoPosition; }
    @Override public VoiceServiceOptions getServiceOptions()
    {
        return new VoiceServiceOptions((mReport.emergency() ? 0x80 : 0) | (mReport.encrypted() ? 0x40 : 0));
    }
    @Override public List<Identifier> getIdentifiers()
    {
        List<Identifier> identifiers = new ArrayList<>();
        if(getSource().getValue() != 0) identifiers.add(getSource());
        if(getGroup().getValue() != 0) identifiers.add(getGroup());
        if(getLocation() != null) identifiers.add(getLocation());
        return identifiers;
    }
    @Override public String toString()
    {
        return mReport.eventDescription() + " GROUP:" + getGroup() + " SOURCE:" + getSource() +
            (mReport.validPoint() ? " LAT:" + mReport.latitude() + " LON:" + mReport.longitude() : "") +
            " MSG:" + getSubMessage().toHexString();
    }
}
