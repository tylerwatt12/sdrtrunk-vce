/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.lc.l3harris;

import static org.junit.jupiter.api.Assertions.*;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.module.decode.event.DecodeEventType;
import io.github.dsheirer.module.decode.event.LocationDetails;
import io.github.dsheirer.module.decode.event.PlottableDecodeEvent;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWordFactory;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.l3harris.L3HarrisGPS;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.l3harris.L3HarrisTalkerGpsLocation;
import org.jdesktop.swingx.mapviewer.GeoPosition;
import org.junit.jupiter.api.Test;

class HarrisGpsDecodingTest
{
    // Independent literal synthetic payload, not a user's location. TIA-102.AABF-D-1 (December 2023)
    // 7.3.35-36, PDF12-14/printed2-4. Time has low16=0x517F, T=1: 86399 seconds.
    private static final String PAYLOAD = "04D28C2809C4A250517F00000095";

    private static CorrectedBinaryMessage networkBits(byte[] bytes)
    {
        //BinaryMessage(byte[]) uses BitSet's little-endian bit order; radio payload bytes are MSB first.
        return CorrectedBinaryMessage.loadHex(java.util.HexFormat.of().withUpperCase().formatHex(bytes));
    }

    @Test void bothFactoryParitiesUseTheSeventeenthTimeBitAndKeepReceiveTimeSeparate()
    {
        for(int opcode: new int[]{42,44})
        {
            var first = LinkControlWordFactory.create(CorrectedBinaryMessage.loadHex(
                String.format("%02XA404D28C2809C4A2",opcode)), 1000, false);
            var second = LinkControlWordFactory.create(CorrectedBinaryMessage.loadHex(
                String.format("%02XA450517F00000095",opcode+1)),1001,false);
            assertInstanceOf(LCHarrisTalkerGPSBlock1.class, first);
            assertInstanceOf(LCHarrisTalkerGPSBlock2.class, second);
            first.setValid(true); second.setValid(true);
            long day = 20788L * 86400000;
            var report = LCHarrisTalkerGPSComplete.create((LCHarrisTalkerGPSBlock1)first,
                (LCHarrisTalkerGPSBlock2)second, day + 100);
            assertTrue(report.isValid());
            assertEquals(86399000,report.getTimestampMs());
            assertNull(report.getLocationDetails().inferredFixTimestampMs(), "Receive time alone is not a trusted recording date");
            var dated = report.getReport().details(day+100, true);
            assertEquals(day-1000,dated.inferredFixTimestampMs());
            assertEquals(day+100,dated.receivedTimestampMs());
            assertTrue(dated.dateInferred());
        }
    }

    @Test void validatesCoordinateFieldsAndPreservesEveryHemisphere()
    {
        for(int latitudeSign:new int[]{0,0x80}) for(int longitudeSign:new int[]{0,0x80})
        {
            byte[] bytes=java.util.HexFormat.of().parseHex(PAYLOAD);
            bytes[2]=(byte)(12|latitudeSign); bytes[6]=(byte)(34|longitudeSign);
            var report=L3HarrisGPS.parsePhase1(networkBits(bytes));
            assertEquals((40+(12+0.1234)/60)*(latitudeSign==0?1:-1),report.latitude(),1e-9);
            assertEquals((80+(34+0.25)/60)*(longitudeSign==0?1:-1),report.longitude(),1e-9);
        }
        for(int which:new int[]{0,1,2,3,4})
        {
            byte[] bytes=java.util.HexFormat.of().parseHex(PAYLOAD);
            switch(which)
            {
                case 0 -> {bytes[0]=0x27;bytes[1]=0x10;}
                case 1 -> bytes[2]=60;
                case 2 -> bytes[3]=91;
                case 3 -> bytes[7]=(byte)181;
                case 4 -> bytes[3]=90; // Nonzero minutes exceed the latitude boundary.
            }
            assertFalse(L3HarrisGPS.parsePhase1(networkBits(bytes)).coordinatesValid());
        }
        byte[] bounds=new byte[14]; bounds[3]=90;bounds[7]=(byte)180;bounds[13]=0x10;
        assertTrue(L3HarrisGPS.parsePhase1(networkBits(bounds)).coordinatesValid());
    }

    @Test void qualityAndUnknownInvalidTimeAreNotInventedAsAFixOrMidnight()
    {
        for(int quality=0;quality<4;quality++)
        {
            byte[] bytes=new byte[14];bytes[13]=(byte)(quality<<4);
            var report=L3HarrisGPS.parsePhase1(networkBits(bytes));
            assertEquals(quality==1 || quality==2,report.hasFix());
            var event=PlottableDecodeEvent.plottableBuilder(DecodeEventType.GPS,1000)
                .location(new GeoPosition(0,0)).locationDetails(report.details(1000)).build();
            assertEquals(report.hasFix(),event.isValidLocation(),"Known fix status replaces the origin heuristic");
        }
        byte[] unknown=new byte[14];unknown[8]=(byte)0xFF;unknown[9]=(byte)0xFF;unknown[13]=(byte)0x90;
        var report=L3HarrisGPS.parsePhase1(networkBits(unknown));
        assertEquals(LocationDetails.TimeStatus.UNKNOWN,report.timeStatus());
        assertNull(report.secondsSinceMidnight());assertNull(report.details(1000).inferredFixTimestampMs());
        unknown[8]=0x51;unknown[9]=(byte)0x80; // 86400, outside a day, not the unknown sentinel.
        assertEquals(LocationDetails.TimeStatus.INVALID,
            L3HarrisGPS.parsePhase1(networkBits(unknown)).timeStatus());
        var known=L3HarrisGPS.parsePhase1(CorrectedBinaryMessage.loadHex(PAYLOAD));
        assertNull(known.details(0).inferredFixTimestampMs());assertFalse(known.details(0).dateInferred());
    }

    @Test void reconstructsSplitHeadingAndVelocityForBothQualifiedLayouts()
    {
        byte[] bytes=new byte[14]; bytes[10]=0x7F;bytes[11]=0x34;bytes[12]=0x21;bytes[13]=0x15;
        var report=L3HarrisGPS.parsePhase1(networkBits(bytes));
        assertEquals(38.3,report.headingDegrees(),1e-9);assertEquals(56.4,report.speedKnots(),1e-9);
        assertEquals(5,report.satellites());
        var mac = new L3HarrisTalkerGpsLocation(CorrectedBinaryMessage.loadHex("AAA411" + PAYLOAD),0);
        assertEquals(86399000,mac.getTimestampMs());
        assertEquals(-(40+(12+0.1234)/60),mac.getGeoPosition().getLatitude(),1e-9);
        assertEquals(-(80+(34+0.25)/60),mac.getGeoPosition().getLongitude(),1e-9);
    }

    @Test void macUsesItsDistinctUnknownTimeRuleAndValidatesContainerAndQuality()
    {
        var literal = new L3HarrisTalkerGpsLocation(CorrectedBinaryMessage.loadHex(
            "AAA41100001E2800008F4A003C847B0317"),0);
        assertEquals(60000,literal.getTimestampMs());
        assertEquals(90.0,literal.getReport().headingDegrees());
        assertEquals(12.3,literal.getReport().speedKnots());
        assertEquals(7,literal.getReport().satellites());
        assertEquals(40.5,literal.getGeoPosition().getLatitude());
        assertEquals(-74.25,literal.getGeoPosition().getLongitude());
        assertSame(literal.getLocation(),literal.getLocation());
        assertTrue(literal.getIdentifiers().contains(literal.getLocation()));
        var high = new L3HarrisTalkerGpsLocation(CorrectedBinaryMessage.loadHex(
            "AAA41100001E2800008F4A003C847B0397"),0);
        assertEquals(65596000, high.getTimestampMs());
        var zero=new byte[14];zero[13]=0x17;
        assertEquals(LocationDetails.TimeStatus.VALID,L3HarrisGPS.parsePhase1(networkBits(zero)).timeStatus());
        assertEquals(LocationDetails.TimeStatus.UNKNOWN,L3HarrisGPS.parsePhase2(networkBits(zero)).timeStatus());
        for(int quality=0;quality<4;quality++)
        {
            zero[13]=(byte)((quality<<4)|7);
            var gps=new L3HarrisTalkerGpsLocation(CorrectedBinaryMessage.loadHex("AAA411"+
                java.util.HexFormat.of().formatHex(zero)),0);
            assertEquals(quality==1 || quality==2,gps.getLocation()!=null);
        }
        for(String bad:new String[]{"AAA41000001E2800008F4A003C847B0317", "AAA41100001E28",
            "AA901100001E2800008F4A003C847B0317", "80AAA41100001E2800008F4A003C847B0317"})
            assertThrows(IllegalArgumentException.class,()->new L3HarrisTalkerGpsLocation(CorrectedBinaryMessage.loadHex(bad),0));
    }
}
