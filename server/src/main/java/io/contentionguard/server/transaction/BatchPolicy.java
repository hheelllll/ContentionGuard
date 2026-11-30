package io.contentionguard.server.transaction;

import java.util.HashMap;
import java.util.Map;

@FunctionalInterface
public interface BatchPolicy {
    record Decision(int limit, String previous, String level, double depthEwma, int previousBatchSize) {}

    Decision choose(String course, int depth, long now, long oldestWaitNanos);

    default void idle(String course, long now) {}

    static BatchPolicy fixed(int maximum) {
        if (maximum < 1) throw new IllegalArgumentException("Batch limit must be positive");
        return (course, depth, now, oldestWait) -> new Decision(maximum, "FIXED", "FIXED", depth, 0);
    }

    enum Profile {
        BALANCED(2.25, 4.5, .65),
        CAUTIOUS(3.75, 8.0, .72);

        public final double mediumEntry, hotEntry, exitFraction;

        Profile(double mediumEntry, double hotEntry, double exitFraction) {
            this.mediumEntry = mediumEntry;
            this.hotEntry = hotEntry;
            this.exitFraction = exitFraction;
        }
    }

    static BatchPolicy adaptive(int maximum, Profile profile) {
        if (maximum < 1) throw new IllegalArgumentException("Batch limit must be positive");
        return new Adaptive(maximum, profile);
    }

    final class Adaptive implements BatchPolicy {
        public static final double ALPHA = .5;
        public static final long IDLE_HALF_LIFE_NS = 50_000_000L;

        private enum Level {
            COLD(1), LOW(2), MEDIUM(4), HOT(16);
            final int limit;
            Level(int limit) { this.limit = limit; }
        }

        private static final class Trend {
            Level level = Level.COLD;
            double depth;
            long idleSince;
            int batchSize;
        }

        private final int maximum;
        private final Profile profile;
        private final Map<String, Trend> trends = new HashMap<>();

        private Adaptive(int maximum, Profile profile) {
            this.maximum = maximum;
            this.profile = profile;
        }

        @Override
        public Decision choose(String course, int depth, long now, long oldestWaitNanos) {
            var trend = trends.computeIfAbsent(course, ignored -> new Trend());
            if (trend.idleSince != 0) {
                trend.depth *= Math.pow(.5, (double) (now - trend.idleSince) / IDLE_HALF_LIFE_NS);
                trend.idleSince = 0;
            }
            Level previous = trend.level;
            trend.depth = trend.batchSize == 0 ? depth : trend.depth + ALPHA * (depth - trend.depth);
            double hot = profile.hotEntry * (previous == Level.HOT ? profile.exitFraction : 1);
            double medium = profile.mediumEntry * (previous.ordinal() >= Level.MEDIUM.ordinal() ? profile.exitFraction : 1);
            trend.level = depth == 1 ? Level.COLD : depth >= 5 && trend.depth >= hot ? Level.HOT
                    : depth >= 3 && trend.depth >= medium ? Level.MEDIUM : Level.LOW;
            int limit = Math.min(maximum, trend.level.limit);
            var result = new Decision(limit, previous.name(), trend.level.name(), trend.depth, trend.batchSize);
            trend.batchSize = Math.min(depth, limit);
            return result;
        }

        @Override
        public void idle(String course, long now) {
            trends.get(course).idleSince = now;
        }
    }
}
