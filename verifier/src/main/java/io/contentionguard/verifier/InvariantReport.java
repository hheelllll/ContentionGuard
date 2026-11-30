package io.contentionguard.verifier;

import java.util.List;

public record InvariantReport(List<Check> checks) {
    public InvariantReport {
        checks = List.copyOf(checks);
    }

    public record Check(String invariant, long violations, List<String> sampleKeys) {
        public Check {
            sampleKeys = List.copyOf(sampleKeys);
        }

        public boolean isPassed() {
            return violations == 0;
        }
    }

    public long getTotalViolations() {
        return checks.stream().mapToLong(Check::violations).sum();
    }

    public boolean isPassed() {
        return getTotalViolations() == 0;
    }
}
