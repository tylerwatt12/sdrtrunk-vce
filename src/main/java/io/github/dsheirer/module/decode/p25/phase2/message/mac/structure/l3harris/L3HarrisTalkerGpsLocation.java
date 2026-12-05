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

package io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.l3harris;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.dmr.identifier.P25Location;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.MacStructureVendor;
import io.github.dsheirer.module.decode.p25.reference.Vendor;
import java.util.List;
import org.jdesktop.swingx.mapviewer.GeoPosition;

/** MFIDA4 Location on PTT. TIA-102.BBAD-A-1 (March 2025), 3.100, Figure 2. */
public class L3HarrisTalkerGpsLocation extends MacStructureVendor
{
    private final L3HarrisGPS.Report mReport;
    private final P25Location mLocation;
    private final GeoPosition mGeoPosition;

    public L3HarrisTalkerGpsLocation(CorrectedBinaryMessage message, int offset)
    {
        super(message, offset);
        if(offset < 0 || message.size() - offset < 136 || getOpcodeNumber() != 0xAA ||
            getVendor() != Vendor.HARRIS || getLength() != 17 || message.get(offset + 16) || message.get(offset + 17))
        {
            throw new IllegalArgumentException("MFIDA4 location requires the complete AA A4 11 structure");
        }
        mReport = L3HarrisGPS.parsePhase2(message.getSubMessage(offset + 24, offset + 136));
        mGeoPosition = mReport.coordinatesValid() ? new GeoPosition(mReport.latitude(), mReport.longitude()) : null;
        //Location identifiers retain object identity because Point has no value-equality implementation.
        mLocation = mReport.hasFix() ? P25Location.createFrom(mReport.latitude(), mReport.longitude()) : null;
    }

    public L3HarrisGPS.Report getReport() { return mReport; }

    public int getHeading() { return mReport.headingDegrees() == null ? -1 : mReport.headingDegrees().intValue(); }

    /** Seconds since midnight, not an absolute fix date. */
    public long getTimestampMs() { return mReport.secondsSinceMidnight() == null ? -1 : mReport.secondsSinceMidnight() * 1000L; }

    public P25Location getLocation()
    {
        return mLocation;
    }

    public GeoPosition getGeoPosition()
    {
        return mGeoPosition;
    }

    @Override public List<Identifier> getIdentifiers()
    {
        P25Location location = getLocation();
        return location == null ? List.of() : List.of(location);
    }

    @Override public String toString()
    {
        return mReport.eventDescription() + (mReport.coordinatesValid() ? " LAT:" + mReport.latitude() +
            " LON:" + mReport.longitude() : "") + " COURSE:" + mReport.headingDegrees() +
            " SPEED:" + mReport.speedKnots() + " knots MSG:" +
            getMessage().getSubMessage(getOffset(), getOffset() + 136).toHexString();
    }
}
