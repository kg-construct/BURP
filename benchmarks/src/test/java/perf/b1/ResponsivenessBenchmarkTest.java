package perf.b1;

import burp.dev.rml.service.MappingWorkspace;
import burp.dev.rml.service.eval.RmlEvaluator;
import burp.dev.rml.service.hint.InlineHintsEvaluationMode;
import burp.dev.rml.service.hint.LspInlineHintProvider;
import burp.dev.rml.service.validator.RmlErrorDto;
import burp.dev.rml.service.validator.ValidateParams;
import io.carml.engine.rdf.RdfRmlMapper;
import io.carml.model.Mapping;
import org.eclipse.lsp4j.InlayHint;
import org.eclipse.lsp4j.InlayHintParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.util.ModelCollector;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import perf.BenchmarkSupport;
import perf.BenchmarkSupport.LatencyStats;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/// B1 Benchmark: Server-side interactive responsiveness operating envelope.
/// Measures Cold-Cache Open-to-First-Hint and Warm-Edit-to-Hint under coherent (COHERENT)
/// vs. independent join evaluation, plus cold validation (fresh cache, debounce = 0),
/// with CARML (first-iteration early-stop and full batch) as an external workflow reference.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class ResponsivenessBenchmarkTest {

    private static final long MAX_WARMUP_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final long MAX_MEASURED_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MIN_WARMUP_BEFORE_CAP = 2;
    private static final int MIN_MEASURED_BEFORE_CAP = 5;
    private static final int FULL_SCAN_MAX_ROWS = 250_000;
    private static final double FLOW_LIMIT_MS = 1_000.0;

    @BeforeAll
    void preWarmJvm() throws Exception {
        Path dir = Path.of("target/perf-work/b1/prewarm");
        int prewarmRows = BenchmarkSupport.isSmokeMode() ? 50 : 1_000;
        ResponsivenessDataGenerator.generateDataset(dir, prewarmRows, 2, 1);
        Path basePath = dir.resolve("mapping_base.ttl").toAbsolutePath().normalize();
        String docUri = basePath.toUri().toString();
        String baseContent = Files.readString(basePath);
        String editedContent = Files.readString(dir.resolve("mapping_edited.ttl"));
        byte[] baseBytes = baseContent.getBytes(StandardCharsets.UTF_8);

        int rounds = BenchmarkSupport.isSmokeMode() ? 1 : 10;
        for (int i = 0; i < rounds; i++) {
            measureSingleHintPair(docUri, baseContent, editedContent, InlineHintsEvaluationMode.COHERENT);
            measureSingleHintPair(docUri, baseContent, editedContent, InlineHintsEvaluationMode.INDEPENDENT);
            measureSingleSyncValidation(docUri, baseContent);
            measureSingleCarmlFirstIter(baseBytes, dir, ResponsivenessDataGenerator.expectedFirstIterationTriples(2, 1));
            measureSingleCarmlBatch(baseBytes, dir);
        }
        settleHeapIfFull();
    }

    private record SweepPointResult(
            String sweepType,
            int rows,
            int numTriplesMaps,
            int joinFanOut,
            LatencyStats burpColdTrace,
            LatencyStats burpEditTrace,
            LatencyStats burpColdIndep,
            LatencyStats burpEditIndep,
            LatencyStats burpSyncValidation,
            LatencyStats carmlFirstIterEarlyStop,
            LatencyStats carmlBatchFull
    ) {}

    @Test
    @Order(1)
    @Timeout(value = 8, unit = TimeUnit.MINUTES)
    public void testB1DatasetSizeSweep() throws Exception {
        int[] rowSizes = BenchmarkSupport.getIntArrayProperty(
                "b1.rows",
                new int[]{100, 1_000, 10_000, 100_000, 250_000, 500_000, 1_000_000, 2_000_000, 5_000_000},
                new int[]{50, 200}
        );

        List<SweepPointResult> results = new ArrayList<>();
        for (int rows : rowSizes) {
            Path dir = Path.of("target/perf-work/b1/rows_" + rows);
            SweepPointResult point = runSweepPoint("dataset_size", dir, rows, 2, 1);
            results.add(point);
            exportCsv("b1_dataset_size.csv", results);
            if (rows > FULL_SCAN_MAX_ROWS && point.burpEditTrace().p50Ms() >= FLOW_LIMIT_MS) {
                System.out.printf(
                        "Warm edit (coherent) p50 reached %.1f ms (>= %.0f ms flow limit) at %d rows; stopping dataset sweep.%n",
                        point.burpEditTrace().p50Ms(), FLOW_LIMIT_MS, rows);
                break;
            }
        }

        printTable("B1 Dataset Size Sweep (2 TMs, 1x Join Fan-Out)", results);
    }

    @Test
    @Order(2)
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    public void testB1MappingSizeSweep() throws Exception {
        int rows = BenchmarkSupport.getIntProperty("b1.mapping.rows", 1_000, 100);
        int[] tmCounts = BenchmarkSupport.getIntArrayProperty(
                "b1.tms",
                new int[]{1, 10, 25, 50},
                new int[]{1, 5}
        );

        List<SweepPointResult> results = new ArrayList<>();
        for (int tms : tmCounts) {
            Path dir = Path.of("target/perf-work/b1/tms_" + tms);
            results.add(runSweepPoint("mapping_size", dir, rows, tms, 1));
            exportCsv("b1_mapping_size.csv", results);
        }

        printTable("B1 Mapping Size Sweep (" + rows + " rows, 1x Join Fan-Out)", results);
    }

    @Test
    @Order(3)
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    public void testB1JoinFanOutSweep() throws Exception {
        int rows = BenchmarkSupport.getIntProperty("b1.fanout.rows", 1_000, 100);
        int[] fanOuts = BenchmarkSupport.getIntArrayProperty(
                "b1.fanouts",
                new int[]{1, 5, 20},
                new int[]{1, 3}
        );

        List<SweepPointResult> results = new ArrayList<>();
        for (int fanOut : fanOuts) {
            Path dir = Path.of("target/perf-work/b1/fanout_" + fanOut);
            results.add(runSweepPoint("join_fanout", dir, rows, 2, fanOut));
            exportCsv("b1_join_fanout.csv", results);
        }

        printTable("B1 Join Fan-Out Sweep (" + rows + " rows, 2 TMs)", results);
    }

    @Test
    @Order(4)
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    public void testB1RealisticBibliMapping() throws Exception {
        Path repoRoot = Files.isDirectory(Path.of("docs/article/mappings"))
                ? Path.of(".").toAbsolutePath().normalize()
                : Path.of("..").toAbsolutePath().normalize();
        Path bibliMapping = repoRoot.resolve("docs/article/mappings/mapping.ttl").normalize();
        assertThat(bibliMapping).exists();

        String docUri = bibliMapping.toUri().toString();
        String baseContent = Files.readString(bibliMapping);
        String editedContent = baseContent.replace("rml:predicate book:title;", "rml:predicate book:bookTitle;");
        assertThat(editedContent).isNotEqualTo(baseContent);

        int warmup = BenchmarkSupport.getWarmupRuns(10);
        int measured = BenchmarkSupport.getMeasuredRuns(30);

        settleHeapIfFull();
        LatencyStats[] traceStats = measureHintPairLoop(docUri, baseContent, editedContent, InlineHintsEvaluationMode.COHERENT, warmup, measured);
        settleHeapIfFull();
        LatencyStats[] indepStats = measureHintPairLoop(docUri, baseContent, editedContent, InlineHintsEvaluationMode.INDEPENDENT, warmup, measured);
        settleHeapIfFull();
        LatencyStats syncValStats = measureSyncValidationLoop(docUri, baseContent, warmup, measured);

        SweepPointResult result = new SweepPointResult(
                "realistic_bibli", 5, 2, 1,
                traceStats[0], traceStats[1],
                indepStats[0], indepStats[1],
                syncValStats,
                new LatencyStats(0, 0, 0, 0, 0, 0),
                new LatencyStats(0, 0, 0, 0, 0, 0)
        );

        printTable("B1 Realistic Bibliographic Mapping (CSV + JSON + Join + Ontology)", List.of(result));
        exportCsv("b1_realistic_bibli.csv", List.of(result));
    }

    private record EditLocalityRow(
            int rows,
            LatencyStats coldOpen,
            LatencyStats leafPomEdit,
            LatencyStats parentSubjectEdit,
            LatencyStats joinKeyEdit
    ) {}

    @Test
    @Order(5)
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    public void testB1EditLocalitySweep() throws Exception {
        int[] rowSizes = BenchmarkSupport.getIntArrayProperty(
                "b1.locality.rows",
                new int[]{1_000, 10_000, 100_000, 250_000},
                new int[]{50, 200}
        );

        int warmup = BenchmarkSupport.getWarmupRuns(10);
        int measured = BenchmarkSupport.getMeasuredRuns(30);
        List<EditLocalityRow> results = new ArrayList<>();

        for (int rows : rowSizes) {
            Path dir = Path.of("target/perf-work/b1/locality_" + rows);
            ResponsivenessDataGenerator.generateDataset(dir, rows, 2, 1);
            Path basePath = dir.resolve("mapping_base.ttl").toAbsolutePath().normalize();
            String docUri = basePath.toUri().toString();
            String baseContent = Files.readString(basePath);
            String leafEditContent = Files.readString(dir.resolve("mapping_edited.ttl"));
            String parentSubjectContent = Files.readString(dir.resolve("mapping_edited_parent_subject.ttl"));
            String joinKeyContent = Files.readString(dir.resolve("mapping_edited_join.ttl"));

            int pointWarmup = (rows >= 250_000 && !BenchmarkSupport.isSmokeMode()) ? Math.min(warmup, 3) : warmup;
            int pointMeasured = (rows >= 250_000 && !BenchmarkSupport.isSmokeMode()) ? Math.min(measured, 10) : measured;

            settleHeapIfFull();
            HintPairSamples leafSamples = measureHintPairSamples(docUri, baseContent, leafEditContent, InlineHintsEvaluationMode.COHERENT, pointWarmup, pointMeasured);
            settleHeapIfFull();
            HintPairSamples parentSamples = measureHintPairSamples(docUri, baseContent, parentSubjectContent, InlineHintsEvaluationMode.COHERENT, pointWarmup, pointMeasured);
            settleHeapIfFull();
            HintPairSamples joinSamples = measureHintPairSamples(docUri, baseContent, joinKeyContent, InlineHintsEvaluationMode.COHERENT, pointWarmup, pointMeasured);

            List<Long> allColdNanos = new ArrayList<>(leafSamples.coldNanos().size() + parentSamples.coldNanos().size() + joinSamples.coldNanos().size());
            allColdNanos.addAll(leafSamples.coldNanos());
            allColdNanos.addAll(parentSamples.coldNanos());
            allColdNanos.addAll(joinSamples.coldNanos());

            results.add(new EditLocalityRow(
                    rows,
                    LatencyStats.fromNanos(allColdNanos),
                    LatencyStats.fromNanos(leafSamples.editNanos()),
                    LatencyStats.fromNanos(parentSamples.editNanos()),
                    LatencyStats.fromNanos(joinSamples.editNanos())
            ));
            exportEditLocalityCsv(results);
        }

        printEditLocalityTable(results);
    }

    private void printEditLocalityTable(List<EditLocalityRow> results) {
        System.out.println("\n======================================================================================================================");
        System.out.println(" B1 Edit Locality Sweep (2 TMs, 1x Join Fan-Out, Coherent Hints, p50 / p95 ms)");
        System.out.println("======================================================================================================================");
        System.out.printf("%-8s | %-18s | %-18s | %-18s | %-18s%n",
                "Rows", "Cold Open", "Leaf POM Edit", "Parent Subj Edit", "Join Key Edit");
        System.out.println("---------+--------------------+--------------------+--------------------+-------------------");
        for (EditLocalityRow r : results) {
            System.out.printf("%-8d | %7.2f / %7.2f | %7.2f / %7.2f | %7.2f / %7.2f | %7.2f / %7.2f%n",
                    r.rows(),
                    r.coldOpen().p50Ms(), r.coldOpen().p95Ms(),
                    r.leafPomEdit().p50Ms(), r.leafPomEdit().p95Ms(),
                    r.parentSubjectEdit().p50Ms(), r.parentSubjectEdit().p95Ms(),
                    r.joinKeyEdit().p50Ms(), r.joinKeyEdit().p95Ms());
        }
        System.out.println("======================================================================================================================\n");
    }

    private void exportEditLocalityCsv(List<EditLocalityRow> results) throws Exception {
        List<String> headers = List.of(
                "rows",
                "cold_open_p50_ms", "cold_open_p95_ms", "cold_open_mean_ms",
                "leaf_pom_edit_p50_ms", "leaf_pom_edit_p95_ms", "leaf_pom_edit_mean_ms",
                "parent_subject_edit_p50_ms", "parent_subject_edit_p95_ms", "parent_subject_edit_mean_ms",
                "join_key_edit_p50_ms", "join_key_edit_p95_ms", "join_key_edit_mean_ms"
        );
        List<List<String>> rows = new ArrayList<>();
        for (EditLocalityRow r : results) {
            rows.add(List.of(
                    String.valueOf(r.rows()),
                    fmt(r.coldOpen().p50Ms()), fmt(r.coldOpen().p95Ms()), fmt(r.coldOpen().meanMs()),
                    fmt(r.leafPomEdit().p50Ms()), fmt(r.leafPomEdit().p95Ms()), fmt(r.leafPomEdit().meanMs()),
                    fmt(r.parentSubjectEdit().p50Ms()), fmt(r.parentSubjectEdit().p95Ms()), fmt(r.parentSubjectEdit().meanMs()),
                    fmt(r.joinKeyEdit().p50Ms()), fmt(r.joinKeyEdit().p95Ms()), fmt(r.joinKeyEdit().meanMs())
            ));
        }
        BenchmarkSupport.writeCsv("b1_edit_locality.csv", headers, rows);
    }

    private SweepPointResult runSweepPoint(String sweepType, Path dir, int rows, int numTriplesMaps, int joinFanOut) throws Exception {
        ResponsivenessDataGenerator.generateDataset(dir, rows, numTriplesMaps, joinFanOut);
        Path basePath = dir.resolve("mapping_base.ttl").toAbsolutePath().normalize();
        Path editedPath = dir.resolve("mapping_edited.ttl").toAbsolutePath().normalize();
        String docUri = basePath.toUri().toString();
        String baseContent = Files.readString(basePath);
        String editedContent = Files.readString(editedPath);
        byte[] baseBytes = baseContent.getBytes(StandardCharsets.UTF_8);
        int expectedFirstIterTriples = ResponsivenessDataGenerator.expectedFirstIterationTriples(numTriplesMaps, joinFanOut);

        int warmup = BenchmarkSupport.getWarmupRuns(10);
        int measured = BenchmarkSupport.getMeasuredRuns(30);
        int hintWarmup = (rows > FULL_SCAN_MAX_ROWS && !BenchmarkSupport.isSmokeMode()) ? Math.min(warmup, 2) : warmup;
        int hintMeasured = (rows > FULL_SCAN_MAX_ROWS && !BenchmarkSupport.isSmokeMode()) ? Math.min(measured, 5) : measured;
        int heavyWarmup = (rows >= 100_000 && !BenchmarkSupport.isSmokeMode()) ? Math.min(warmup, 3) : warmup;
        int heavyMeasured = (rows >= 100_000 && !BenchmarkSupport.isSmokeMode()) ? Math.min(measured, 10) : measured;

        // Separate measurement loops per mode with GC settle pauses to avoid cross-engine GC contamination
        settleHeapIfFull();
        LatencyStats[] traceStats = measureHintPairLoop(docUri, baseContent, editedContent, InlineHintsEvaluationMode.COHERENT, hintWarmup, hintMeasured);
        settleHeapIfFull();
        LatencyStats[] indepStats = measureHintPairLoop(docUri, baseContent, editedContent, InlineHintsEvaluationMode.INDEPENDENT, hintWarmup, hintMeasured);

        LatencyStats emptyStats = new LatencyStats(0, 0, 0, 0, 0, 0);
        LatencyStats syncValStats = emptyStats;
        LatencyStats carmlFirstIterStats = emptyStats;
        LatencyStats carmlBatchStats = emptyStats;
        if (rows <= FULL_SCAN_MAX_ROWS) {
            settleHeapIfFull();
            syncValStats = measureSyncValidationLoop(docUri, baseContent, heavyWarmup, heavyMeasured);
            settleHeapIfFull();
            carmlFirstIterStats = measureCarmlFirstIterLoop(baseBytes, dir, expectedFirstIterTriples, heavyWarmup, heavyMeasured);
            settleHeapIfFull();
            carmlBatchStats = measureCarmlBatchLoop(baseBytes, dir, heavyWarmup, heavyMeasured);
        }

        return new SweepPointResult(
                sweepType,
                rows,
                numTriplesMaps,
                joinFanOut,
                traceStats[0],
                traceStats[1],
                indepStats[0],
                indepStats[1],
                syncValStats,
                carmlFirstIterStats,
                carmlBatchStats
        );
    }

    private record HintPairSamples(List<Long> coldNanos, List<Long> editNanos) {}

    private LatencyStats[] measureHintPairLoop(
            String docUri,
            String baseContent,
            String editedContent,
            InlineHintsEvaluationMode mode,
            int warmup,
            int measured
    ) throws Exception {
        HintPairSamples samples = measureHintPairSamples(docUri, baseContent, editedContent, mode, warmup, measured);
        return new LatencyStats[]{LatencyStats.fromNanos(samples.coldNanos()), LatencyStats.fromNanos(samples.editNanos())};
    }

    private HintPairSamples measureHintPairSamples(
            String docUri,
            String baseContent,
            String editedContent,
            InlineHintsEvaluationMode mode,
            int warmup,
            int measured
    ) throws Exception {
        long warmupStart = System.nanoTime();
        for (int i = 0; i < warmup; i++) {
            measureSingleHintPair(docUri, baseContent, editedContent, mode);
            if (i + 1 >= MIN_WARMUP_BEFORE_CAP && (System.nanoTime() - warmupStart) >= MAX_WARMUP_NANOS) {
                break;
            }
        }
        List<Long> coldNanos = new ArrayList<>(measured);
        List<Long> editNanos = new ArrayList<>(measured);
        long measureStart = System.nanoTime();
        for (int i = 0; i < measured; i++) {
            long[] pair = measureSingleHintPair(docUri, baseContent, editedContent, mode);
            coldNanos.add(pair[0]);
            editNanos.add(pair[1]);
            if (i + 1 >= MIN_MEASURED_BEFORE_CAP && (System.nanoTime() - measureStart) >= MAX_MEASURED_NANOS) {
                break;
            }
        }
        return new HintPairSamples(coldNanos, editNanos);
    }

    private long[] measureSingleHintPair(
            String docUri,
            String baseContent,
            String editedContent,
            InlineHintsEvaluationMode mode
    ) throws Exception {
        MappingWorkspace workspace = new MappingWorkspace();
        try {
            workspace.setInlineHintsEvaluationMode(mode);
            RmlEvaluator evaluator = new RmlEvaluator(workspace.getCache());
            LspInlineHintProvider hintProvider = new LspInlineHintProvider();
            InlayHintParams params = new InlayHintParams(
                    new TextDocumentIdentifier(docUri),
                    new Range(new Position(0, 0), new Position(10_000, 0))
            );

            long coldStart = System.nanoTime();
            workspace.updateDocumentText(docUri, baseContent);
            List<InlayHint> coldHints = hintProvider.provideInlayHints(params, workspace, evaluator).get();
            long coldDuration = System.nanoTime() - coldStart;
            assertThat(coldHints).isNotEmpty();

            long editStart = System.nanoTime();
            workspace.updateDocumentText(docUri, editedContent);
            List<InlayHint> editHints = hintProvider.provideInlayHints(params, workspace, evaluator).get();
            long editDuration = System.nanoTime() - editStart;
            assertThat(editHints).isNotEmpty();

            return new long[]{coldDuration, editDuration};
        } finally {
            workspace.getCache().invalidateAll();
            workspace.shutdown();
        }
    }

    private LatencyStats measureSyncValidationLoop(String docUri, String baseContent, int warmup, int measured) throws Exception {
        long warmupStart = System.nanoTime();
        for (int i = 0; i < warmup; i++) {
            measureSingleSyncValidation(docUri, baseContent);
            if (i + 1 >= MIN_WARMUP_BEFORE_CAP && (System.nanoTime() - warmupStart) >= MAX_WARMUP_NANOS) {
                break;
            }
        }
        List<Long> nanos = new ArrayList<>(measured);
        long measureStart = System.nanoTime();
        for (int i = 0; i < measured; i++) {
            nanos.add(measureSingleSyncValidation(docUri, baseContent));
            if (i + 1 >= MIN_MEASURED_BEFORE_CAP && (System.nanoTime() - measureStart) >= MAX_MEASURED_NANOS) {
                break;
            }
        }
        return LatencyStats.fromNanos(nanos);
    }

    private long measureSingleSyncValidation(String docUri, String baseContent) throws Exception {
        MappingWorkspace workspace = new MappingWorkspace();
        workspace.getValidationService().setDebounceDelayMs(0L);
        try {
            long start = System.nanoTime();
            workspace.updateDocumentText(docUri, baseContent);
            List<RmlErrorDto> errors = workspace.getValidationService().validate(new ValidateParams(docUri), workspace).get();
            long duration = System.nanoTime() - start;
            assertThat(errors).isNotNull();
            return duration;
        } finally {
            workspace.getCache().invalidateAll();
            workspace.shutdown();
        }
    }

    private static void settleHeapIfFull() {
        if (!BenchmarkSupport.isSmokeMode()) {
            BenchmarkSupport.settledUsedHeapBytes();
        }
    }

    private LatencyStats measureCarmlFirstIterLoop(byte[] baseBytes, Path dataDir, int expectedFirstIterTriples, int warmup, int measured) throws Exception {
        long warmupStart = System.nanoTime();
        for (int i = 0; i < warmup; i++) {
            measureSingleCarmlFirstIter(baseBytes, dataDir, expectedFirstIterTriples);
            if (i + 1 >= MIN_WARMUP_BEFORE_CAP && (System.nanoTime() - warmupStart) >= MAX_WARMUP_NANOS) {
                break;
            }
        }
        List<Long> nanos = new ArrayList<>(measured);
        long measureStart = System.nanoTime();
        for (int i = 0; i < measured; i++) {
            nanos.add(measureSingleCarmlFirstIter(baseBytes, dataDir, expectedFirstIterTriples));
            if (i + 1 >= MIN_MEASURED_BEFORE_CAP && (System.nanoTime() - measureStart) >= MAX_MEASURED_NANOS) {
                break;
            }
        }
        return LatencyStats.fromNanos(nanos);
    }

    private long measureSingleCarmlFirstIter(byte[] baseBytes, Path dataDir, int expectedFirstIterTriples) throws Exception {
        long start = System.nanoTime();
        List<Statement> firstIterStmts;
        try (InputStream is = new ByteArrayInputStream(baseBytes)) {
            Mapping mapping = Mapping.of(RDFFormat.TURTLE, is);
            RdfRmlMapper mapper = RdfRmlMapper.builder().fileResolver(dataDir).mapping(mapping).build();
            firstIterStmts = mapper.map()
                    .filter(st -> "http://example.com/student/1".equals(st.getSubject().stringValue()))
                    .take(expectedFirstIterTriples)
                    .collectList()
                    .block();
        }
        long duration = System.nanoTime() - start;
        assertThat(firstIterStmts).hasSize(expectedFirstIterTriples);
        return duration;
    }

    private LatencyStats measureCarmlBatchLoop(byte[] baseBytes, Path dataDir, int warmup, int measured) throws Exception {
        long warmupStart = System.nanoTime();
        for (int i = 0; i < warmup; i++) {
            measureSingleCarmlBatch(baseBytes, dataDir);
            if (i + 1 >= MIN_WARMUP_BEFORE_CAP && (System.nanoTime() - warmupStart) >= MAX_WARMUP_NANOS) {
                break;
            }
        }
        List<Long> nanos = new ArrayList<>(measured);
        long measureStart = System.nanoTime();
        for (int i = 0; i < measured; i++) {
            nanos.add(measureSingleCarmlBatch(baseBytes, dataDir));
            if (i + 1 >= MIN_MEASURED_BEFORE_CAP && (System.nanoTime() - measureStart) >= MAX_MEASURED_NANOS) {
                break;
            }
        }
        return LatencyStats.fromNanos(nanos);
    }

    private long measureSingleCarmlBatch(byte[] baseBytes, Path dataDir) throws Exception {
        long start = System.nanoTime();
        Model model;
        try (InputStream is = new ByteArrayInputStream(baseBytes)) {
            Mapping mapping = Mapping.of(RDFFormat.TURTLE, is);
            RdfRmlMapper mapper = RdfRmlMapper.builder().fileResolver(dataDir).mapping(mapping).build();
            model = mapper.map().collect(ModelCollector.toTreeModel()).block();
        }
        long duration = System.nanoTime() - start;
        assertThat(model).isNotEmpty();
        return duration;
    }

    private void printTable(String title, List<SweepPointResult> results) {
        System.out.println("\n====================================================================================================================================================================================");
        System.out.println(" " + title);
        System.out.println("====================================================================================================================================================================================");
        System.out.printf("%-6s | %-4s | %-6s | %-17s | %-17s | %-17s | %-17s | %-17s | %-17s | %-17s%n",
                "Rows", "TMs", "FanOut",
                "Cold COHERENT",
                "Edit COHERENT",
                "Cold Indep",
                "Edit Indep",
                "Cold Validate",
                "CARML 1st-Iter",
                "CARML Full");
        System.out.println("-------+------+--------+-------------------+-------------------+-------------------+-------------------+-------------------+-------------------+------------------");
        for (SweepPointResult r : results) {
            System.out.printf("%-6d | %-4d | %-6d | %-17s | %-17s | %-17s | %-17s | %-17s | %-17s | %-17s%n",
                    r.rows(), r.numTriplesMaps(), r.joinFanOut(),
                    fmtPair(r.burpColdTrace()),
                    fmtPair(r.burpEditTrace()),
                    fmtPair(r.burpColdIndep()),
                    fmtPair(r.burpEditIndep()),
                    fmtPair(r.burpSyncValidation()),
                    fmtPair(r.carmlFirstIterEarlyStop()),
                    fmtPair(r.carmlBatchFull()));
        }
        System.out.println("====================================================================================================================================================================================\n");
    }

    private void exportCsv(String fileName, List<SweepPointResult> results) throws Exception {
        List<String> headers = List.of(
                "sweep_type", "rows", "num_triples_maps", "join_fan_out",
                "cold_trace_p50_ms", "cold_trace_p95_ms", "cold_trace_mean_ms",
                "edit_trace_p50_ms", "edit_trace_p95_ms", "edit_trace_mean_ms",
                "cold_indep_p50_ms", "cold_indep_p95_ms", "cold_indep_mean_ms",
                "edit_indep_p50_ms", "edit_indep_p95_ms", "edit_indep_mean_ms",
                "sync_val_p50_ms", "sync_val_p95_ms", "sync_val_mean_ms",
                "carml_first_iter_p50_ms", "carml_first_iter_p95_ms", "carml_first_iter_mean_ms",
                "carml_batch_p50_ms", "carml_batch_p95_ms", "carml_batch_mean_ms"
        );
        List<List<String>> rows = new ArrayList<>();
        for (SweepPointResult r : results) {
            rows.add(List.of(
                    r.sweepType(),
                    String.valueOf(r.rows()),
                    String.valueOf(r.numTriplesMaps()),
                    String.valueOf(r.joinFanOut()),
                    fmtCsv(r.burpColdTrace(), r.burpColdTrace().p50Ms()),
                    fmtCsv(r.burpColdTrace(), r.burpColdTrace().p95Ms()),
                    fmtCsv(r.burpColdTrace(), r.burpColdTrace().meanMs()),
                    fmtCsv(r.burpEditTrace(), r.burpEditTrace().p50Ms()),
                    fmtCsv(r.burpEditTrace(), r.burpEditTrace().p95Ms()),
                    fmtCsv(r.burpEditTrace(), r.burpEditTrace().meanMs()),
                    fmtCsv(r.burpColdIndep(), r.burpColdIndep().p50Ms()),
                    fmtCsv(r.burpColdIndep(), r.burpColdIndep().p95Ms()),
                    fmtCsv(r.burpColdIndep(), r.burpColdIndep().meanMs()),
                    fmtCsv(r.burpEditIndep(), r.burpEditIndep().p50Ms()),
                    fmtCsv(r.burpEditIndep(), r.burpEditIndep().p95Ms()),
                    fmtCsv(r.burpEditIndep(), r.burpEditIndep().meanMs()),
                    fmtCsv(r.burpSyncValidation(), r.burpSyncValidation().p50Ms()),
                    fmtCsv(r.burpSyncValidation(), r.burpSyncValidation().p95Ms()),
                    fmtCsv(r.burpSyncValidation(), r.burpSyncValidation().meanMs()),
                    fmtCsv(r.carmlFirstIterEarlyStop(), r.carmlFirstIterEarlyStop().p50Ms()),
                    fmtCsv(r.carmlFirstIterEarlyStop(), r.carmlFirstIterEarlyStop().p95Ms()),
                    fmtCsv(r.carmlFirstIterEarlyStop(), r.carmlFirstIterEarlyStop().meanMs()),
                    fmtCsv(r.carmlBatchFull(), r.carmlBatchFull().p50Ms()),
                    fmtCsv(r.carmlBatchFull(), r.carmlBatchFull().p95Ms()),
                    fmtCsv(r.carmlBatchFull(), r.carmlBatchFull().meanMs())
            ));
        }
        BenchmarkSupport.writeCsv(fileName, headers, rows);
    }

    private static String fmtPair(LatencyStats stats) {
        if (stats.count() == 0) {
            return "      - /       -";
        }
        return String.format("%7.2f / %7.2f", stats.p50Ms(), stats.p95Ms());
    }

    private static String fmtCsv(LatencyStats stats, double v) {
        return stats.count() == 0 ? "" : fmt(v);
    }

    private static String fmt(double v) {
        return String.format("%.3f", v);
    }
}
