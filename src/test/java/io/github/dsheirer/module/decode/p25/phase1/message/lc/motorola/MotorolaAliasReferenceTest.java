/* Copyright (C) 2026 Dennis Sheirer. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.dsheirer.module.decode.p25.phase1.message.lc.motorola;

import io.github.dsheirer.bits.CorrectedBinaryMessage;
import io.github.dsheirer.identifier.Role;
import io.github.dsheirer.module.decode.p25.phase1.message.lc.LinkControlWordFactory;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.MacMessageFactory;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola.MotorolaTalkerAliasAssembler;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola.MotorolaTalkerAliasHeader;
import io.github.dsheirer.module.decode.p25.phase2.message.mac.structure.motorola.MotorolaTalkerAliasDataBlock;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic post-envelope vectors: APX public reference 1.0 sections 4.7 and 5.5. No RF interoperability claim. */
class MotorolaAliasReferenceTest
{
    private static final String P1_HEADER = "15902468030100A42F";
    private static final String[] P1_BLOCKS = {"179001A12345678012", "179002A34595EC27BE", "179003AA53D0560000"};
    private static final String P2_HEADER = "9190112345010100C6ABCDE12301020395";
    private static final String P2_BLOCK = "95901101CEC27BEA53DF1C300000000000";

    @Test
    void phaseOneRequiresItsSeparateHeaderCheckAndPreservesTheWorkingTransform()
    {
        for(boolean corrupt: new boolean[]{false, true})
        {
            var a = new LCMotorolaTalkerAliasAssembler();
            var h = bits(P1_HEADER);
            if(corrupt) h.flip(71);
            assertFalse(a.add(new LCMotorolaTalkerAliasHeader(h), 1000));
            boolean complete = false;
            for(int i = 0; i < 3; i++) complete = a.add(new LCMotorolaTalkerAliasDataBlock(bits(P1_BLOCKS[i])), 1100 + i);
            assertEquals(!corrupt, complete);
            if(complete) assertEquals("LAB", a.assemble().getAlias().getValue());
        }
    }

    @Test
    void excludedNonzeroTrailerDoesNotInvalidateContentOnEitherPhase()
    {
        var a = new LCMotorolaTalkerAliasAssembler();
        a.add(new LCMotorolaTalkerAliasHeader(bits(P1_HEADER)), 1000);
        for(int i = 0; i < 3; i++)
        {
            var b = bits(P1_BLOCKS[i]);
            if(i == 2) b.set(65); //after the CRC, inside the explicitly declared trailer
            assertEquals(i == 2, a.add(new LCMotorolaTalkerAliasDataBlock(b), 1100 + i));
        }
        assertEquals("LAB", a.assemble().getAlias().getValue());
        var block = bits(P2_BLOCK);
        assertEquals(136, block.size());
        block.set(120);
        assertEquals("LAB", phaseTwo(bits(P2_HEADER), block).getAlias().getValue());
    }

    @Test
    void evenContinuationIsRecognizedAndStructuredTextHasNoRadioIdentity()
    {
        assertInstanceOf(LCMotorolaTalkerAliasDataBlock.class,
            LinkControlWordFactory.create(bits("169001A12345678012"), 1000, false));
        assertInstanceOf(MotorolaTalkerAliasDataBlock.class,
            MacMessageFactory.createMacStructure(bits("92901101C3401020304050607004216FC0"), 0));
        var header = new MotorolaTalkerAliasHeader(bits("9190112345010000C1112233010041C812"), 0);
        assertNull(header.getRadio());
        assertTrue(header.getIdentifiers().stream().noneMatch(i -> i.getRole() == Role.FROM));
        var complete = phaseTwo(header.getMessage(), bits("92901101C3401020304050607004216FC0"));
        assertTrue(complete.isValid());
        assertNull(complete.getRadio());
        assertNull(complete.getAlias());
        assertEquals(new MotorolaStructuredText("A", "B", 0x1234, 1, 1, 1), complete.getStructuredText());
        assertTrue(complete.getIdentifiers().stream().noneMatch(i -> i.getRole() == Role.FROM));
    }

    @Test
    void phaseOneEvenKindUsesTheSameSeparateStructuredContent()
    {
        var header = bits("9190112345010000C1112233010041C812");
        var block = bits("92901101C3401020304050607004216FC0");
        var body = new CorrectedBinaryMessage(164);
        body.load(0, header.getSubMessage(72, 136));
        body.load(64, block.getSubMessage(36, 136));
        var h = bits("15902468040000C000");
        //Four slices have 22 octets. The CRC ends at octet 20 in the supplied format-zero body.
        h.load(60, 3, 2);
        h.load(63, 9, LCMotorolaTalkerAliasHeader.calculateHeaderCrc(h));
        var a = new LCMotorolaTalkerAliasAssembler();
        a.add(new LCMotorolaTalkerAliasHeader(h), 1000);
        for(int ordinal = 1; ordinal <= 4; ordinal++)
        {
            var fragment = bits("169000C00000000000");
            fragment.load(16, 8, ordinal);
            for(int bit = 0; bit < 44 && (ordinal - 1) * 44 + bit < body.size(); bit++)
                fragment.set(28 + bit, body.get((ordinal - 1) * 44 + bit));
            assertEquals(ordinal == 4, a.add(new LCMotorolaTalkerAliasDataBlock(fragment), 1100 + ordinal));
        }
        assertEquals(new MotorolaStructuredText("A", "B", 0x1234, 1, 1, 1), a.assemble().getStructuredText());
    }

    @Test
    void compatibleKindDoesNotMakeUnknownFullFormatAnAlias()
    {
        var h = bits(P2_HEADER);
        h.load(48, 8, 3);
        var result = phaseTwo(h, bits(P2_BLOCK));
        assertTrue(result.isValid());
        assertEquals(3, result.getFormatValue());
        assertNull(result.getAlias());
        assertNull(result.getRadio());
        assertNull(result.getStructuredText());
    }

    @Test
    void validCompletionRetiresItsKindAndSuppressesDuplicatesButPreservesTheOtherKind()
    {
        for(int format: new int[]{1, 3})
        {
            var a = new MotorolaTalkerAliasAssembler(1);
            var olderHeader = bits(P2_HEADER);
            olderHeader.load(64, 4, 13);
            a.add(new MotorolaTalkerAliasHeader(olderHeader, 0), 1000);
            a.add(new MotorolaTalkerAliasHeader(bits("9190112345010000C1112233010041C812"), 0), 1001);
            var current = bits(P2_HEADER);
            current.load(48, 8, format);
            a.add(new MotorolaTalkerAliasHeader(current, 0), 1002);
            assertTrue(a.add(new MotorolaTalkerAliasDataBlock(bits(P2_BLOCK), 0), 1100));
            assertTrue(a.assemble().hasValidPayloadCrc());
            var olderBlock = bits(P2_BLOCK);
            olderBlock.load(32, 4, 13);
            assertFalse(a.add(new MotorolaTalkerAliasDataBlock(olderBlock, 0), 1101));
            assertTrue(a.add(new MotorolaTalkerAliasDataBlock(bits("92901101C3401020304050607004216FC0"), 0), 1102));
            assertEquals("A", a.assemble().getStructuredText().firstText());
            a.add(new MotorolaTalkerAliasHeader(current, 0), 1200);
            var duplicate = bits(P2_BLOCK);
            duplicate.set(120); //Trailer contents are deliberately absent from the completion tuple.
            assertFalse(a.add(new MotorolaTalkerAliasDataBlock(duplicate, 0), 1201));
            assertThrows(IllegalStateException.class, a::assemble);
        }
    }

    @Test
    void correctedWholeFragmentRepairsAFailedCrcWithinItsOriginalContext()
    {
        var a = new LCMotorolaTalkerAliasAssembler();
        a.add(new LCMotorolaTalkerAliasHeader(bits(P1_HEADER)), 1000);
        var bad = bits(P1_BLOCKS[0]);
        bad.flip(30);
        a.add(new LCMotorolaTalkerAliasDataBlock(bad), 1100);
        a.add(new LCMotorolaTalkerAliasDataBlock(bits(P1_BLOCKS[1])), 1101);
        assertTrue(a.add(new LCMotorolaTalkerAliasDataBlock(bits(P1_BLOCKS[2])), 1102));
        assertFalse(a.assemble().hasValidPayloadCrc());
        assertTrue(a.add(new LCMotorolaTalkerAliasDataBlock(bits(P1_BLOCKS[0])), 1200));
        assertEquals("LAB", a.assemble().getAlias().getValue());

        for(boolean reset: new boolean[]{false, true})
        {
            var p2 = new MotorolaTalkerAliasAssembler(1);
            p2.add(new MotorolaTalkerAliasHeader(bits(P2_HEADER), 0), 1000);
            var corrupt = bits(P2_BLOCK);
            corrupt.flip(36);
            assertTrue(p2.add(new MotorolaTalkerAliasDataBlock(corrupt, 0), 1100));
            assertFalse(p2.assemble().hasValidPayloadCrc());
            if(reset) p2.reset();
            assertEquals(!reset, p2.add(new MotorolaTalkerAliasDataBlock(bits(P2_BLOCK), 0), 1200));
            if(!reset) assertEquals("LAB", p2.assemble().getAlias().getValue());
        }
    }

    @Test
    void structuredTextComputedSpansCannotEscapeTheValidatedContent()
    {
        assertNull(MotorolaStructuredText.decode(bits("112233FF0041C8123401020304050607004216FC000"), 18));
        assertNull(MotorolaStructuredText.decode(bits("112233010041C8123401020304050607004216FC000"), 15));
        assertNull(MotorolaStructuredText.decode(bits("112233010041C8123401020304050607004216FC000"), 3));
    }

    @Test
    void mismatchedKindAndExpiredEarlyFragmentsCannotComplete()
    {
        var a = new MotorolaTalkerAliasAssembler(1);
        var wrong = bits(P2_BLOCK);
        wrong.load(0, 8, 0x92);
        a.add(new MotorolaTalkerAliasHeader(bits(P2_HEADER), 0), 1000);
        assertFalse(a.add(new MotorolaTalkerAliasDataBlock(wrong, 0), 1100));
        a.reset();
        a.add(new MotorolaTalkerAliasDataBlock(bits(P2_BLOCK), 0), 1000);
        assertFalse(a.add(new MotorolaTalkerAliasHeader(bits(P2_HEADER), 0), 11001));
        assertTrue(a.add(new MotorolaTalkerAliasDataBlock(bits(P2_BLOCK), 0), 11002));
        assertEquals("LAB", a.assemble().getAlias().getValue());
    }

    private static MotorolaTalkerAliasComplete phaseTwo(CorrectedBinaryMessage header, CorrectedBinaryMessage block)
    {
        var a = new MotorolaTalkerAliasAssembler(1);
        assertFalse(a.add(new MotorolaTalkerAliasHeader(header, 0), 1000));
        assertTrue(a.add(new MotorolaTalkerAliasDataBlock(block, 0), 1100));
        return a.assemble();
    }
    private static CorrectedBinaryMessage bits(String value) { return CorrectedBinaryMessage.loadHex(value); }
}
