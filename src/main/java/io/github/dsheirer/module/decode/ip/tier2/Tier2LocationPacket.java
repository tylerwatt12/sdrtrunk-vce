/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.ip.tier2;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.identifier.Identifier;
import io.github.dsheirer.module.decode.ip.Header;
import io.github.dsheirer.module.decode.ip.IPacket;
import io.github.dsheirer.module.decode.ip.Packet;
import java.util.List;
import org.jdesktop.swingx.mapviewer.GeoPosition;

/**
 * Bounded Tier 2 EXI point-only report. TIA-102.BAJC-B sections 9.1-9.3 and APX Public 1.0 section 6.6.
 * Other EXI grammars, schemas and report variants remain opaque. This parses an already delivered UDP payload.
 */
public final class Tier2LocationPacket extends Packet
{
    private final Header mHeader;
    private GeoPosition mLocation;
    private int mCursor;
    private int mTransactionStart;
    private int mTransactionLength;

    public Tier2LocationPacket(CorrectedBinaryMessage message, int offset)
    {
        super(message, offset);
        mHeader = new Header(message, offset)
        {
            @Override public int getLength() { return 16; }
            @Override public boolean isValid() { return mLocation != null; }
        };
        mCursor = offset;
        try
        {
            require(offset >= 0 && offset % 8 == 0 && (message.size() - offset) % 8 == 0);
            require(read(8) == 0xA0 && read(8) == 0 && read(4) == 5);
            require(read(3) == 0 && read(1) == 0);
            long length = unsigned();
            require(length <= (message.size() - mCursor) / 8);
            mTransactionStart = mCursor;
            mTransactionLength = (int)length;
            mCursor += mTransactionLength * 8;
            require(read(3) == 3 && read(4) == 1 && read(3) == 0);
            double latitude = decimal(), longitude = decimal();
            require(Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180 && read(4) == 9);
            require(message.size() - mCursor < 8);
            while(mCursor < message.size()) require(read(1) == 0);
            mLocation = new GeoPosition(latitude, longitude);
        }
        catch(IllegalArgumentException ignored)
        {
            // The UDP factory preserves the complete bounded payload as unknown on any grammar/length failure.
        }
    }

    private static void require(boolean condition)
    {
        if(!condition) throw new IllegalArgumentException("Unsupported or truncated Tier 2 point report");
    }

    private int read(int width)
    {
        require(mCursor >= 0 && width >= 0 && mCursor <= getMessage().size() - width);
        int value = 0;
        for(int index = 0; index < width; index++) value = (value << 1) | (getMessage().get(mCursor++) ? 1 : 0);
        return value;
    }

    /** EXI unsigned integers carry their least significant seven-bit group first. */
    private long unsigned()
    {
        long value = 0;
        for(int index = 0; index < 5; index++)
        {
            int octet = read(8);
            value |= (long)(octet & 0x7F) << (index * 7);
            require(value <= 0xFFFFFFFFL);
            if((octet & 0x80) == 0) return value;
        }
        throw new IllegalArgumentException("EXI integer exceeds the point-report domain");
    }

    private double decimal()
    {
        boolean negative = read(1) != 0;
        long whole = unsigned(), fraction = unsigned();
        String reversed = new StringBuilder(Long.toString(fraction)).reverse().toString();
        double value = whole + Double.parseDouble("0." + reversed);
        return negative ? -value : value;
    }

    public GeoPosition getLocation() { return mLocation; }
    public String getTransactionIdentity()
    {
        return mHeader.isValid() ? getMessage().getSubMessage(mTransactionStart,
            mTransactionStart + mTransactionLength * 8).toHexString() : "";
    }
    @Override public Header getHeader() { return mHeader; }
    @Override public IPacket getPayload() { return null; }
    @Override public List<Identifier> getIdentifiers() { return List.of(); }
    @Override public String toString()
    {
        return mHeader.isValid() ? "TIER 2 LOCATION TRANSACTION:" + getTransactionIdentity() +
            " LATITUDE:" + mLocation.getLatitude() + " LONGITUDE:" + mLocation.getLongitude() :
            "UNRECOGNIZED TIER 2 LOCATION";
    }
}
