package io.github.dsheirer.module.decode.p25.phase1;

import io.github.dsheirer.module.decode.p25.phase1.P25P1DemodulatorC4FM.Correction;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class P25P1DemodulatorC4FMBufferTest
{
    @Test
    void recordedFailureTimingFitsAtTheLastSampleBeforeReload() throws Exception
    {
        var demodulator = demodulator(25000f / 4800);
        double offset = integer(demodulator, "mBufferReloadThreshold") + 0.3309166765214;
        //Actual correction and fractional point from the independently reproduced NID tail overrun.
        assertDoesNotThrow(() -> validate(demodulator, offset, 4.964192859828472));
    }

    @Test
    void syncHistoryAndNidLookaheadFitAcrossTimingExtremesAndSampleRates() throws Exception
    {
        for(float samplesPerSymbol: new float[]{2.001f, 12500f / 4800, 4, 25000f / 4800, 6.25f, 7.999f})
        {
            var demodulator = demodulator(samplesPerSymbol);
            int last = integer(demodulator, "mBufferReloadThreshold");
            int first = last - 1024;
            Object equalizer = field(demodulator, "mEqualizer");
            Method score = equalizer.getClass().getDeclaredMethod("score", double.class, double.class);
            score.setAccessible(true);

            //Cover primary/lagging timing searches, including a final search step beyond the nominal limit.
            for(double point: new double[]{first - 0.1, last + 1.1})
            {
                for(double correction: new double[]{-1.25 * samplesPerSymbol, 0, 1.25 * samplesPerSymbol})
                {
                    assertDoesNotThrow(() -> score.invoke(equalizer, point + correction, (double)samplesPerSymbol));
                    assertDoesNotThrow(() -> validate(demodulator, point, correction));
                }
            }
        }
    }

    private static P25P1DemodulatorC4FM demodulator(float samplesPerSymbol)
    {
        var demodulator = new P25P1DemodulatorC4FM(new P25P1MessageFramer(), null);
        demodulator.setSamplesPerSymbol(samplesPerSymbol);
        return demodulator;
    }

    private static void validate(P25P1DemodulatorC4FM demodulator, double offset, double timing) throws Exception
    {
        Method method = P25P1DemodulatorC4FM.class.getDeclaredMethod("validateNID", Correction.class, double.class);
        method.setAccessible(true);
        method.invoke(demodulator, new Correction(0, timing, 0, 0, 100, 100, 0), offset);
    }

    private static int integer(Object object, String name) throws Exception
    {
        return (int)field(object, name);
    }

    private static Object field(Object object, String name) throws Exception
    {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }
}
