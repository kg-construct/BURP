package perf;

import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/// Shared utilities for BURP performance and diagnostic benchmarks:
/// percentile statistics (p50/p95), smoke-mode configuration, GC-settled heap measurement, and CSV export.
@NullMarked
public final class BenchmarkSupport {

    private BenchmarkSupport() {}

    public record LatencyStats(int count, double minMs, double p50Ms, double p95Ms, double meanMs, double maxMs) {

        public static LatencyStats fromNanos(List<Long> nanos) {
            List<Double> millis = nanos.stream().map(n -> n / 1_000_000.0).toList();
            return fromMillis(millis);
        }

        public static LatencyStats fromMillis(List<Double> millis) {
            if (millis.isEmpty()) {
                return new LatencyStats(0, 0.0, 0.0, 0.0, 0.0, 0.0);
            }
            List<Double> sorted = new ArrayList<>(millis);
            Collections.sort(sorted);
            double sum = 0.0;
            for (double v : sorted) {
                sum += v;
            }
            return new LatencyStats(
                    sorted.size(),
                    sorted.getFirst(),
                    percentile(sorted, 50.0),
                    percentile(sorted, 95.0),
                    sum / sorted.size(),
                    sorted.getLast()
            );
        }

        private static double percentile(List<Double> sorted, double pct) {
            int n = sorted.size();
            if (n == 1) {
                return sorted.getFirst();
            }
            int idx = (int) Math.ceil((pct / 100.0) * n) - 1;
            idx = Math.max(0, Math.min(n - 1, idx));
            return sorted.get(idx);
        }
    }

    public static boolean isSmokeMode() {
        return Boolean.parseBoolean(System.getProperty("smoke", "false"));
    }

    public static int getWarmupRuns(int fullDefault) {
        if (isSmokeMode()) {
            return 1;
        }
        return Integer.parseInt(System.getProperty("warmup", String.valueOf(fullDefault)));
    }

    public static int getMeasuredRuns(int fullDefault) {
        if (isSmokeMode()) {
            return 3;
        }
        return Integer.parseInt(System.getProperty("runs", String.valueOf(fullDefault)));
    }

    public static int getIntProperty(String key, int fullDefault, int smokeDefault) {
        String raw = System.getProperty(key);
        if (raw != null && !raw.isBlank()) {
            return Integer.parseInt(raw.strip());
        }
        return isSmokeMode() ? smokeDefault : fullDefault;
    }

    public static int[] getIntArrayProperty(String key, int[] fullDefault, int[] smokeDefault) {
        String raw = System.getProperty(key);
        if (raw != null && !raw.isBlank()) {
            String[] parts = raw.split(",");
            int[] values = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                values[i] = Integer.parseInt(parts[i].strip());
            }
            return values;
        }
        return isSmokeMode() ? smokeDefault : fullDefault;
    }

    public static long settledUsedHeapBytes() {
        for (int i = 0; i < 2; i++) {
            System.gc();
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Runtime rt = Runtime.getRuntime();
        return Math.max(0L, rt.totalMemory() - rt.freeMemory());
    }

    public static Path writeCsv(String fileName, List<String> headers, List<List<String>> rows) throws IOException {
        Path outDir = Path.of("target", "perf-results");
        Files.createDirectories(outDir);
        Path outFile = outDir.resolve(fileName);

        StringBuilder sb = new StringBuilder();
        sb.append(headers.stream().map(BenchmarkSupport::escapeCsv).collect(Collectors.joining(","))).append('\n');
        for (List<String> row : rows) {
            sb.append(row.stream().map(BenchmarkSupport::escapeCsv).collect(Collectors.joining(","))).append('\n');
        }
        Files.writeString(outFile, sb.toString(), StandardCharsets.UTF_8);
        return outFile;
    }

    private static String escapeCsv(String field) {
        if (field.contains(",") || field.contains("\"") || field.contains("\n") || field.contains("\r")) {
            return "\"" + field.replace("\"", "\"\"") + "\"";
        }
        return field;
    }
}
