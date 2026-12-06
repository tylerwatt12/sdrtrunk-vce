/* Copyright (C) 2026. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase2.message.mac.structure;

import static org.junit.jupiter.api.Assertions.*;
import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.bits.IntField;
import org.junit.jupiter.api.Test;

/** Normative BBAD-A (November 2019) 4.16; message MCOs verified in their referenced clauses. */
class AcknowledgeResponseFNEServiceTest
{
    @Test void incomingServicesDoNotBorrowFdmaIndexesOrOutboundMacNames()
    {
        Object[][] expected = {
            {0x01,"GROUP VOICE SERVICE REQUEST"}, //3.25, Figure 69; FDMA group request is 00.
            {0x04,"UNIT-TO-UNIT VOICE SERVICE REQUEST"}, //3.5, Figure 24; not the outbound grant.
            {0x08,"TELEPHONE INTERCONNECT REQUEST - EXPLICIT DIALING"}, //3.56.
            {0x13,"SNDCP DATA PAGE RESPONSE"}, //3.60; not a page request.
            {0x1E,"RADIO UNIT MONITOR ENHANCED REQUEST"}, //3.84; no named FDMA enum equivalent.
            {0x27,"EMERGENCY ALARM REQUEST"}, //3.65, Figure 137; not the outbound denial.
            {0x2A,"GROUP AFFILIATION QUERY RESPONSE"}, //3.67, Figure 140; FDMA equivalent is 29.
            {0x2F,"UNIT DEREGISTRATION REQUEST"} //3.75, Figure 153; FDMA equivalent is 2B.
        };
        for(Object[] item:expected)
        {
            int value=(int)item[0];String name=(String)item[1];
            for(int offset:new int[]{0,24})
            {
                var abbreviated=abbreviated(value,offset);
                var extended=extended(value,offset);
                assertEquals(value,abbreviated.getServiceTypeValue());assertEquals(value,extended.getServiceTypeValue());
                assertEquals(name,abbreviated.getServiceType());assertEquals(name,extended.getServiceType());
                assertTrue(abbreviated.toString().contains(name));assertTrue(extended.toString().contains(name));
            }
        }
    }

    @Test void reservedAndConflictingDefinitionsRemainExplicitRawValues()
    {
        //Table 4 and Figure 127 disagree on telephone answer MCO; 05 also names a unit answer in Figure 121.
        for(int value:new int[]{0x00,0x05,0x0A,0x29,0x2B,0x30,0x3F})
        {
            String unknown=String.format(java.util.Locale.ROOT,"UNKNOWN INBOUND SERVICE 0x%02X",value);
            assertEquals(unknown,abbreviated(value,0).getServiceType());
            assertEquals(unknown,extended(value,0).getServiceType());
        }
    }

    @Test void onlyTheExplicitEmergencyServiceCarriesEmergencyAcknowledgmentSemantics()
    {
        for(int value=0;value<64;value++)
        {
            assertEquals(value==0x27,abbreviated(value,0).isEmergencyAlarmAcknowledgment(),"abbreviated "+value);
            assertEquals(value==0x27,extended(value,0).isEmergencyAlarmAcknowledgment(),"extended "+value);
        }
    }

    private static AcknowledgeResponseFNEAbbreviated abbreviated(int value,int offset)
    {
        var bits=new CorrectedBinaryMessage(offset+72);bits.setInt(0x60,IntField.length8(offset));
        bits.setInt(value,IntField.length6(offset+10));bits.setInt(0x123456,IntField.length24(offset+48));
        return new AcknowledgeResponseFNEAbbreviated(bits,offset);
    }

    private static AcknowledgeResponseFNEExtended extended(int value,int offset)
    {
        var bits=new CorrectedBinaryMessage(offset+144);bits.setInt(0xE0,IntField.length8(offset));
        bits.setInt(18,IntField.length6(offset+10));bits.setInt(24,IntField.length8(offset+16));
        bits.setInt(value,IntField.length6(offset+26));
        return new AcknowledgeResponseFNEExtended(bits,offset);
    }
}
