package io.contentionguard.benchmark;

import io.contentionguard.benchmark.OltpWorkload.Key;
import io.contentionguard.benchmark.OltpWorkload.Workload;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.*;

class OltpWorkloadTest {
    @Test
    void zipfDrawsAreRepeatableAndSkewRespondsToTheta() {
        var uniform = draws(0);
        var moderate = draws(.8);
        var hot = draws(1.2);
        assertArrayEquals(hot, draws(1.2));
        assertTrue(Arrays.stream(uniform).allMatch(n -> n > 1400 && n < 1950));
        assertTrue(uniform[0] < moderate[0] && moderate[0] < hot[0]);
        assertTrue(hot[0] > 20_000);
    }

    @Test
    void migrationReusesStaticPlansAndMovesTheHotCourseAtFixedBoundaries() {
        var baseline = new OltpWorkload(1500, 42, SyntheticData.Scale.LARGE);
        var migrated = new OltpWorkload(1500, 42, SyntheticData.Scale.LARGE, true);
        for (var baselinePlan : baseline.plans.entrySet()) {
            assertEquals(baselinePlan.getValue(), migrated.plans.get(baselinePlan.getKey()));
        }
        var plan = migrated.plans.get(new Key(Workload.W5, 1.2));
        assertEquals(plan, new OltpWorkload(1500, 42, SyntheticData.Scale.LARGE, true).plans.get(new Key(Workload.W5, 1.2)));
        assertEquals(4500, plan.requests().stream().map(OltpOperations.Request::application).distinct().count());
        for (int epoch = 1; epoch <= 2; epoch++) {
            var slice = plan.requests().subList(epoch * 1500, (epoch + 1) * 1500);
            var hot = OltpWorkload.W5_HOT_COURSES.get(epoch - 1);
            assertTrue(slice.stream().filter(r -> r.course().equals(hot)).count() > 350);
        }
        assertEquals(66, OltpBenchmark.matrix("Phase7", null).size());
        assertEquals(36, OltpBenchmark.matrix("BatchPilot", null).size());
        assertEquals(21, OltpBenchmark.matrix("AdaptivePilot", null).size());
    }

    private static int[] draws(double theta) {
        var random = new SplittableRandom(42);
        var draw = new OltpWorkload.Zipf(48, theta);
        var counts = new int[48];
        for (int i = 0; i < 80_000; i++) counts[draw.draw(random)]++;
        return counts;
    }

    @Test
    void plansPreserveIdentitiesAndOperationMix() {
        var first = new OltpWorkload(1500, 42, SyntheticData.Scale.LARGE);
        var second = new OltpWorkload(1500, 42, SyntheticData.Scale.LARGE);
        assertEquals(first.plans, second.plans);
        assertEquals(first.seeds, second.seeds);
        assertEquals(first.courses, second.courses);
        for (var plan : first.plans.values()) {
            var rows = plan.requests().stream().map(OltpOperations.Request::application).filter(id -> id != null).toList();
            assertEquals(rows.size(), rows.stream().distinct().count(), plan.workload().name());
            assertNotEquals(plan.fingerprint(4), plan.fingerprint(32));
        }
        var cross = first.plans.get(new Key(Workload.W2, 1.2));
        assertTrue(cross.studentLoads().values().stream().anyMatch(n -> n > 100));
        assertTrue(cross.courseLoads().values().stream().allMatch(n -> n < 20));
        var mix = first.plans.get(new Key(Workload.W4, 1.2)).requests();
        assertEquals(1050, mix.stream().filter(r -> r.kind().read()).count());
        assertEquals(225, mix.stream().filter(r -> r.kind() == OltpOperations.Kind.APPROVE).count());
        assertEquals(150, mix.stream().filter(r -> r.kind() == OltpOperations.Kind.APPLY).count());
        assertEquals(75, mix.stream().filter(r -> r.kind() == OltpOperations.Kind.DROP).count());
    }

    @Test
    void matrixDeduplicatesW1AndMetricsUseNearestRankAndRunLevelMedians() {
        assertEquals(44, OltpBenchmark.matrix("Full", null).size());
        assertEquals(48, OltpBenchmark.matrix("Pilot", null).size());
        var sample = OltpMetrics.Latency.of(new long[]{1_000_000, 4_000_000, 3_000_000, 2_000_000});
        assertEquals(new OltpMetrics.Latency(4, 2.5, 2, 4, 4, 4), sample);
        assertEquals(new OltpCharts.Point(10, 20, 50), OltpCharts.Point.of(List.of(20.0, 50.0, 10.0)));
    }
}
