/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.reference;

/** TIA-102.BBAD-A-1 §3.101 and APX public reference 1.0 §6.5. Adjusted minute is not a fix date or UTC hour. */
public record MotorolaLocationReport(int rawFlags, int rawLatitude, int rawLongitude, int rawMinuteQuarter,
                                     int rawDirectionSpeed)
{
    public boolean validPoint() { return (rawFlags >> 6) == 0 && (rawLatitude & 0x7FFFFF) + (rawLongitude & 0x7FFFFF) != 0; }
    public double latitude() { return coordinate(rawLatitude, 90.0); }
    public double longitude() { return coordinate(rawLongitude, 180.0); }
    private static double coordinate(int word, double range)
    {
        return (word & 0x7FFFFF) * range / 8388608.0 * ((word & 0x800000) == 0 ? 1 : -1);
    }
    public Integer adjustedMinute() { int minute = rawMinuteQuarter >> 2; return minute < 60 ? minute : null; }
    public int adjustedSecond() { return (rawMinuteQuarter & 3) * 15; }
    public Double headingDegrees() { return (rawFlags & 0x20) != 0 ? (double)((rawDirectionSpeed >> 5) * 45) : null; }
    public int speedCode() { return rawDirectionSpeed & 31; }
    public int minimumSpeedMetersPerSecond() { return speedCode() == 0 ? 0 : (speedCode() - 1) * 2; }
    public boolean emergency() { return (rawFlags & 2) != 0; }
    public boolean encrypted() { return (rawFlags & 1) != 0; }
    public String speedDescription()
    {
        return speedCode() == 0 ? "stationary" : speedCode() == 31 ? "at least 60 m/s" :
            (speedCode() == 1 ? "greater than 0" : Integer.toString(minimumSpeedMetersPerSecond())) +
                " to below " + (speedCode() * 2) + " m/s";
    }
    public String eventDescription()
    {
        return "Motorola Location on PTT" + (validPoint() ? "" : ": point unavailable or reserved type") +
            "; adjusted minute " + (adjustedMinute() == null ? "invalid" : adjustedMinute()) + ":" + adjustedSecond() +
            " (hour/date unknown); speed " + speedDescription() + (emergency() ? "; emergency transmission" : "");
    }
}
