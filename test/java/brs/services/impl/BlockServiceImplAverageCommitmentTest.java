package brs.services.impl;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlockServiceImplAverageCommitmentTest {

    /** The long expressions used before, which wrap around for large averages. */
    private static long legacyAverageCommitment(long current, long commitment, long window) {
        long average = (current * (window - 1L) + commitment) / window;
        if (average < current * 8 / 10) {
            average = current * 8 / 10;
        }
        if (average > current * 12 / 10) {
            average = current * 12 / 10;
        }
        return average;
    }

    private static boolean legacyOverflows(long current, long commitment, long window) {
        try {
            Math.addExact(Math.multiplyExact(current, window - 1L), commitment);
            Math.multiplyExact(current, 12L);
            return false;
        } catch (ArithmeticException e) {
            return true;
        }
    }

    @Test
    void averageCommitment_GivenValuesWithoutOverflow_MatchesTheLegacyExpression() {
        // Arrange: commitments up to 500M SIGNA per TiB, averages up to the legacy overflow
        Random random = new Random(42);
        int compared = 0;

        for (int i = 0; i < 200_000; i++) {
            long window = random.nextBoolean() ? 24L : 96L;
            long current = 100_000_000L + (long) (random.nextDouble() * 9.7e16);
            long commitment = (long) (random.nextDouble() * random.nextDouble() * 5e16);
            if (legacyOverflows(current, commitment, window)) {
                continue;
            }

            // Act + Assert
            assertEquals(legacyAverageCommitment(current, commitment, window),
                    BlockServiceImpl.averageCommitment(current, commitment, window),
                    "current " + current + ", commitment " + commitment + ", window " + window);
            compared++;
        }
        assertTrue(compared > 150_000, "compared " + compared);
    }

    @Test
    void averageCommitment_GivenMainnetValues_MatchesTheLegacyExpression() {
        long current = 1_673_787_998_208L;
        for (long commitment : new long[] {0L, 1L, current, 7 * current, 100 * current, 50_000_000_000_000_000L}) {
            assertEquals(legacyAverageCommitment(current, commitment, 96L),
                    BlockServiceImpl.averageCommitment(current, commitment, 96L));
        }
    }

    @Test
    void averageCommitment_GivenAverageBeyondTheLegacyOverflow_Rises() {
        // Arrange: current * 95 exceeds Long.MAX_VALUE
        long current = 100_000_000_000_000_000L;
        long commitment = 2 * current;

        // Act
        long average = BlockServiceImpl.averageCommitment(current, commitment, 96L);

        // Assert: the legacy expression wraps around and drops the average by 20% instead
        assertEquals(current + (commitment - current) / 96, average);
        assertEquals(current * 8 / 10, legacyAverageCommitment(current, commitment, 96L));
    }

    @Test
    void averageCommitment_GivenExtremeValues_StaysWithinLong() {
        assertEquals(Long.MAX_VALUE, BlockServiceImpl.averageCommitment(Long.MAX_VALUE, Long.MAX_VALUE, 96L));
        long average = BlockServiceImpl.averageCommitment(Long.MAX_VALUE / 2, Long.MAX_VALUE, 96L);
        assertTrue(average > Long.MAX_VALUE / 2);
    }
}
