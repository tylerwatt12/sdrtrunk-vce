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
import io.github.dsheirer.bits.IntField;
import io.github.dsheirer.module.decode.event.LocationDetails;

/**
 * Utility class to parse L3Harris GPS data from P25 Phase 1 and Phase 2 messages.
 */
public class L3HarrisGPS
{
    private L3HarrisGPS()
    {
    }

    //Bits 0 & 1 not set in sample data - seems unused for a 1/10000th of a minute number system
    private static final IntField LAT_MINUTES_FRACTIONAL = IntField.range(0, 15);
    private static final int LAT_HEMISPHERE = 16;
    //Bit 39 & 41 not set in sample data
    private static final IntField LAT_MINUTES = IntField.range(17, 23);
    private static final IntField LAT_DEGREES = IntField.range(24, 31);

    //Bits 56 & 57 not set in sample data - seems unused for a 1/5000th of a minute number system
    private static final IntField LONG_MINUTES_FRACTIONAL = IntField.range(32, 47);
    private static final int LONG_HEMISPHERE = 48;
    //Bit 71 & 73 not set in sample data
    private static final IntField LONG_MINUTES = IntField.range(49, 55);
    private static final IntField LONG_DEGREES = IntField.range(56, 63);

    //There's a leading bit missing from GPS Time to get from (2^16) to (2^17) needed address space (86,400 total seconds)
    private static final IntField GPS_TIME = IntField.range(64, 79);
    private static final int GPS_TIME_MSB = 80;

    //This may not be accurate.
    private static final IntField HEADING = IntField.range(95, 103);

    /**
     * Verified assembled MFIDA4 FDMA Part A/B payload. TIA-102.AABF-D-1 (December 2023),
     * sections 7.3.35-7.3.36: coordinates use ten-thousandths of minutes, time is 17 bits,
     * and Part B's final octet carries T/emergency/quality/satellite count.
     * The existing Phase 2 interpretation below remains separate until its container is qualified.
     */
    public static Report parsePhase1(CorrectedBinaryMessage message)
    {
        if(message == null || message.size() != 112)
        {
            throw new IllegalArgumentException("MFIDA4 GPS requires the complete 14-byte payload");
        }
        boolean coordinatesValid = validCoordinate(message, LAT_DEGREES, LAT_MINUTES, LAT_MINUTES_FRACTIONAL, 90) &&
            validCoordinate(message, LONG_DEGREES, LONG_MINUTES, LONG_MINUTES_FRACTIONAL, 180);
        int seconds = (message.get(104) ? 0x10000 : 0) | message.getInt(GPS_TIME);
        LocationDetails.TimeStatus timeStatus = seconds == 0x1FFFF ? LocationDetails.TimeStatus.UNKNOWN :
            seconds >= 86400 ? LocationDetails.TimeStatus.INVALID : LocationDetails.TimeStatus.VALID;
        int heading = (message.getInt(IntField.range(100, 103)) << 8) |
            message.getInt(IntField.range(80, 87));
        int velocity = (message.getInt(IntField.range(96, 99)) << 8) |
            message.getInt(IntField.range(88, 95));
        return new Report(coordinatesValid ? parseLatitude(message, 0) : null,
            coordinatesValid ? parseLongitude(message, 0) : null,
            LocationDetails.FixQuality.values()[message.getInt(IntField.range(106, 107))], timeStatus,
            timeStatus == LocationDetails.TimeStatus.VALID ? seconds : null,
            heading < 3600 ? heading / 10.0 : null, velocity / 10.0,
            message.getInt(IntField.range(108, 111)), message.get(105));
    }

    private static boolean validCoordinate(CorrectedBinaryMessage message, IntField degrees, IntField minutes,
                                           IntField fraction, int maximum)
    {
        int d = message.getInt(degrees);
        int m = message.getInt(minutes);
        int f = message.getInt(fraction);
        return d <= maximum && m < 60 && f < 10000 && (d < maximum || m == 0 && f == 0);
    }

    public record Report(Double latitude, Double longitude, LocationDetails.FixQuality quality,
                         LocationDetails.TimeStatus timeStatus, Integer secondsSinceMidnight,
                         Double headingDegrees, double speedKnots, int satellites, boolean emergency)
    {
        public boolean coordinatesValid() { return latitude != null && longitude != null; }
        public boolean hasFix() { return coordinatesValid() && quality.hasFix(); }

        public LocationDetails details(long receivedTimestampMs)
        {
            return details(receivedTimestampMs, false);
        }

        /** The caller must independently establish the original capture date before requesting date inference. */
        public LocationDetails details(long receivedTimestampMs, boolean trustedCaptureDate)
        {
            Long inferred = null;
            if(trustedCaptureDate && secondsSinceMidnight != null && receivedTimestampMs > 0)
            {
                //Nearest UTC day is a date inference, never a received absolute fix timestamp or freshness policy.
                long dayMs = 86400000L;
                long candidate = Math.floorDiv(receivedTimestampMs, dayMs) * dayMs + secondsSinceMidnight * 1000L;
                long difference = candidate - receivedTimestampMs;
                if(difference > dayMs / 2) candidate -= dayMs;
                else if(difference < -dayMs / 2) candidate += dayMs;
                inferred = candidate;
            }
            return new LocationDetails(quality, timeStatus, secondsSinceMidnight, inferred,
                receivedTimestampMs, inferred != null);
        }

        public String eventDescription()
        {
            if(secondsSinceMidnight == null)
                return statusDescription() + "; fix time " + (timeStatus == LocationDetails.TimeStatus.UNKNOWN ? "unknown" : "invalid");
            int hours = secondsSinceMidnight / 3600;
            int minutes = secondsSinceMidnight / 60 % 60;
            int seconds = secondsSinceMidnight % 60;
            return statusDescription() + "; fix time " + twoDigits(hours) + ":" + twoDigits(minutes) + ":" +
                twoDigits(seconds) + " UTC (date unknown)";
        }

        private static String twoDigits(int value) { return value < 10 ? "0" + value : Integer.toString(value); }

        public String statusDescription()
        {
            if(!coordinatesValid()) return "L3Harris GPS: invalid coordinates";
            return switch(quality)
            {
                case NO_FIX -> "L3Harris GPS: no fix (last-known coordinates)";
                case UNAVAILABLE -> "L3Harris GPS: unavailable";
                case GPS_FIX -> "L3Harris GPS: GPS fix";
                case DIFFERENTIAL_FIX -> "L3Harris GPS: differential fix";
            };
        }
    }

    /**
     * Parses the latitude value from the message
     * @param message containing latitude value.
     * @param offset into the message to the start of the formatted GPS data.
     * @return latitude in degrees decimal.
     */
    public static double parseLatitude(CorrectedBinaryMessage message, int offset)
    {
        return parseCoordinate(message, offset, LAT_DEGREES, LAT_MINUTES, LAT_MINUTES_FRACTIONAL, LAT_HEMISPHERE);
    }

    /**
     * Parses the longitude value from the message
     * @param message containing longitude value.
     * @param offset into the message to the start of the formatted GPS data.
     * @return longitude in degrees decimal.
     */
    public static double parseLongitude(CorrectedBinaryMessage message, int offset)
    {
        return parseCoordinate(message, offset, LONG_DEGREES, LONG_MINUTES, LONG_MINUTES_FRACTIONAL, LONG_HEMISPHERE);
    }

    /**
     * Parses the latitude or longitude coordinate value from the message
     * @param message containing the coordinate
     * @param offset into the message to the start of the GPS data
     * @param degrees field definition
     * @param minutes field definition
     * @param fractional field definition
     * @param hemisphere field definition
     * @return value in degrees decimal.
     */
    private static double parseCoordinate(CorrectedBinaryMessage message, int offset, IntField degrees,
                                          IntField minutes, IntField fractional, int hemisphere)
    {
        double longitude = message.getInt(degrees, offset);
        longitude += ((message.getInt(minutes, offset) + (message.getInt(fractional, offset) / 10000.0)) / 60.0);
        longitude *= (message.get(hemisphere + offset) ? -1 : 1);
        return longitude;
    }

    /**
     * Parse the timestamp
     * @param message containing the timestamp
     * @param offset into the message to the start of the GPS data.
     * @return timestamp in milliseconds
     */
    public static long parseTimestamp(CorrectedBinaryMessage message, int offset)
    {
        long seconds = message.getInt(GPS_TIME, offset);

        if(message.get(offset + GPS_TIME_MSB))
        {
            seconds *= 2;
        }

        return seconds * 1000; //Convert seconds to milliseconds.
    }

    /**
     * Heading
     *
     * @return heading, 0-359 degrees.
     */
    public static int parseHeading(CorrectedBinaryMessage message, int offset)
    {
        return message.getInt(HEADING, offset);
    }
}
