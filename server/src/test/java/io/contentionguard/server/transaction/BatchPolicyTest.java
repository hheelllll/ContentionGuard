package io.contentionguard.server.transaction;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BatchPolicyTest {
    @Test
    void raisesLimitUnderSustainedContentionAndLowersItAfterIdle() {
        var policy = BatchPolicy.adaptive(8, BatchPolicy.Profile.CAUTIOUS);
        assertEquals(1, policy.choose("hot", 1, 1_000, 0).limit());
        var firstHot = policy.choose("hot", 16, 2_000, 1_000);
        assertEquals("HOT", firstHot.level());
        assertEquals(8, firstHot.limit());
        assertEquals(1, firstHot.previousBatchSize());
        var remainsHot = policy.choose("hot", 5, 3_000, 2_000);
        assertEquals("HOT", remainsHot.level());
        assertEquals(1, policy.choose("ordinary", 1, 4_000, 0).limit());
        policy.idle("hot", 5_000);
        var cooled = policy.choose("hot", 3, 505_005_000, 0);
        assertEquals("HOT", cooled.previous());
        assertEquals("LOW", cooled.level());
        assertEquals(2, cooled.limit());
        assertEquals(1, policy.choose("hot", 1, 506_000_000, 0).limit());
    }

    @Test
    void cautiousThresholdKeepsMediumBatchesWhenShallowPressureIsBrief() {
        var balanced = BatchPolicy.adaptive(8, BatchPolicy.Profile.BALANCED);
        var cautious = BatchPolicy.adaptive(8, BatchPolicy.Profile.CAUTIOUS);
        balanced.choose("C", 1, 1_000, 0);
        cautious.choose("C", 1, 1_000, 0);
        assertEquals(8, balanced.choose("C", 9, 2_000, 0).limit());
        assertEquals(4, cautious.choose("C", 9, 2_000, 0).limit());
    }
}
