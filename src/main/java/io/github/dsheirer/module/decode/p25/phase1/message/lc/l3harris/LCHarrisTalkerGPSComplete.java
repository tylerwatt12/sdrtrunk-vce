/*
 * *****************************************************************************
 * Copyright (C) 2014-2025 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.identifier.radio.RadioIdentifier;
import io.github.dsheirer.message.IMessage;
import io.github.dsheirer.module.decode.event.LocationDetails;
import io.github.dsheirer.message.TimeslotMessage;
import io.github.dsheirer.module.decode.dmr.identifier.P25Location;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlOpcode;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWord;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.l3harris.L3HarrisGPS;
import io.github.dsheirer.module.decode.p25.reference.Vendor;
import io.github.dsheirer.protocol.Protocol;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.ArrayList;
import java.util.List;
import org.jdesktop.swingx.mapviewer.GeoPosition;

/**
 * L3Harris Talker GPS Complete.  This message is assembled from FLC L3Harris Talker GPS Block 1 and Block 2.
 */
public class LCHarrisTalkerGPSComplete extends LinkControlWord implements IMessage
{
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    private P25Location mLocation;
    private GeoPosition mGeoPosition;
    private List<Identifier> mIdentifiers;
    private long mTimestamp;
    private final L3HarrisGPS.Report mReport;
    private final RadioIdentifier mSourceRadio;
    private final long mFirstFragmentTimestampMs;

    /**
     * Constructs a Link Control Word from the binary message sequence.
     * @param message constructed from block 1 and block 2 fragments
     */
    private LCHarrisTalkerGPSComplete(CorrectedBinaryMessage message, long timestamp, RadioIdentifier sourceRadio,
                                     long firstFragmentTimestampMs)
    {
        super(message);
        mTimestamp = timestamp;
        mSourceRadio = sourceRadio;
        mFirstFragmentTimestampMs = firstFragmentTimestampMs;
        mReport = L3HarrisGPS.parsePhase1(message);
    }

    @Override
    public Protocol getProtocol()
    {
        return Protocol.APCO25;
    }

    @Override
    public long getTimestamp()
    {
        return mTimestamp;
    }

    @Override
    public int getTimeslot()
    {
        return TimeslotMessage.TIMESLOT_0;
    }

    /**
     * Constructs an instance of this message from block 1 and block 2 FLC GPS message fragments.
     * @param block1 FLC Harris Talker GPS
     * @param block2 FLC Harris Talker GPS
     * @param timestamp for the message
     * @return instance of this message.
     */
    public static LCHarrisTalkerGPSComplete create(LCHarrisTalkerGPSBlock1 block1, LCHarrisTalkerGPSBlock2 block2,
                                                   long timestamp)
    {
        return create(block1, block2, timestamp, null);
    }

    public static LCHarrisTalkerGPSComplete create(LCHarrisTalkerGPSBlock1 block1, LCHarrisTalkerGPSBlock2 block2,
                                                   long timestamp, RadioIdentifier sourceRadio)
    {
        return create(block1, block2, timestamp, sourceRadio, timestamp);
    }

    public static LCHarrisTalkerGPSComplete create(LCHarrisTalkerGPSBlock1 block1, LCHarrisTalkerGPSBlock2 block2,
                                                   long timestamp, RadioIdentifier sourceRadio, long firstFragmentTimestampMs)
    {
        if(block1 == null || block2 == null || block1.getMessage().size() != 72 || block2.getMessage().size() != 72)
            throw new IllegalArgumentException("Harris GPS requires two complete link-control words");
        CorrectedBinaryMessage cbm = new CorrectedBinaryMessage(112);
        cbm.load(0, block1.getMessage().getSubMessage(16, 72));
        cbm.load(56, block2.getMessage().getSubMessage(16, 72));
        LCHarrisTalkerGPSComplete complete = new LCHarrisTalkerGPSComplete(cbm, timestamp, sourceRadio, firstFragmentTimestampMs);
        complete.setValid(block1.isValid() && block2.isValid() && !block1.isEncrypted() && !block2.isEncrypted() &&
            (block1.getOpcodeNumber() == 42 || block1.getOpcodeNumber() == 44) &&
            block2.getOpcodeNumber() == block1.getOpcodeNumber() + 1);
        return complete;
    }

    /**
     * Textual representation of this message
     */
    public String toString()
    {
        StringBuilder sb = new StringBuilder();
        sb.append(mReport.statusDescription());
        if(mReport.coordinatesValid())
        {
            sb.append(String.format(Locale.ROOT, " %.6f %.6f", mReport.latitude(), mReport.longitude()));
        }
        if(mReport.headingDegrees() != null) sb.append(" HEADING:").append(mReport.headingDegrees());
        sb.append(" TIME:");
        if(mReport.secondsSinceMidnight() != null)
            sb.append(TIME_FORMAT.format(LocalTime.ofSecondOfDay(mReport.secondsSinceMidnight()))).append(" UTC");
        else sb.append(mReport.timeStatus() == LocationDetails.TimeStatus.UNKNOWN ? "unknown" : "invalid");
        sb.append(" SATELLITES:").append(mReport.satellites());
        if(mReport.emergency()) sb.append(" EMERGENCY");
        sb.append(" MSG:").append(getMessage().toHexString());
        return sb.toString();
    }

    @Override
    public Vendor getVendor()
    {
        return Vendor.HARRIS;
    }

    @Override
    public LinkControlOpcode getOpcode()
    {
        return LinkControlOpcode.L3HARRIS_TALKER_GPS_COMPLETE;
    }

    @Override
    public int getOpcodeNumber()
    {
        return getOpcode().getCode();
    }

    /**
     * Heading
     * @return heading, 0-359 degrees.
     */
    public int getHeading()
    {
        return mReport.headingDegrees() != null ? mReport.headingDegrees().intValue() : -1;
    }

    /**
     * GPS Position time in milliseconds.
     * @return time in ms UTC
     */
    public long getTimestampMs()
    {
        return mReport.secondsSinceMidnight() != null ? mReport.secondsSinceMidnight() * 1000L : -1;
    }

    /**
     * GPS Location
     * @return location in decimal degrees
     */
    public P25Location getLocation()
    {
        if(mLocation == null && mReport.hasFix())
        {
            GeoPosition geoPosition = getGeoPosition();
            mLocation = P25Location.createFrom(geoPosition.getLatitude(), geoPosition.getLongitude());
        }

        return mLocation;
    }

    /**
     * Geo position
     * @return position
     */
    public GeoPosition getGeoPosition()
    {
        if(mGeoPosition == null && mReport.coordinatesValid())
        {
            mGeoPosition = new GeoPosition(mReport.latitude(), mReport.longitude());
        }

        return mGeoPosition;
    }

    public long getFirstFragmentTimestampMs() { return mFirstFragmentTimestampMs; }

    public RadioIdentifier getSourceRadio() { return mSourceRadio; }

    public L3HarrisGPS.Report getReport() { return mReport; }

    public LocationDetails getLocationDetails() { return mReport.details(mTimestamp); }

    @Override
    public List<Identifier> getIdentifiers()
    {
        if(mIdentifiers == null)
        {
            mIdentifiers = new ArrayList<>();
            if(getLocation() != null) mIdentifiers.add(getLocation());
        }

        return mIdentifiers;
    }
}
