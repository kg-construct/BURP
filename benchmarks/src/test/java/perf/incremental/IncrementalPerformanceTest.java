package perf.incremental;

import burp.dev.rml.service.MappingWorkspace;
import burp.dev.rml.service.cache.DevServerCache;
import burp.dev.rml.service.eval.AllDataContext;
import burp.dev.rml.service.eval.EvaluateParams;
import burp.dev.rml.service.eval.EvaluateResult;
import burp.dev.rml.service.eval.RmlEvaluator;
import burp.dev.rml.service.selector.IdSelector;
import burp.model.PlanNode;
import burp.model.PlanNodeIdRegistry;
import burp.model.RdfStatement;
import burp.model.RmlEvaluationResult;
import burp.model.TriplesMap;
import burp.model.rdf.BlankNodeTerm;
import burp.model.rdf.IRITerm;
import burp.model.rdf.LiteralTerm;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryExecution;
import org.apache.jena.query.QueryExecutionFactory;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.ResultSet;
import org.apache.jena.rdf.model.AnonId;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.junit.jupiter.api.Test;
import perf.BenchmarkSupport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class IncrementalPerformanceTest {

    private static int getRecordsCount() {
        return BenchmarkSupport.getIntProperty("records", 50_000, 500);
    }

    private static int getWarmupRuns() {
        return BenchmarkSupport.getWarmupRuns(2);
    }

    private static int getMeasuredRuns() {
        return BenchmarkSupport.getMeasuredRuns(5);
    }

    public record RunCacheEvolution(com.google.common.cache.CacheStats coldStats,
                                    com.google.common.cache.CacheStats mutateStats,
                                    com.google.common.cache.CacheStats revertStats, long sourceCacheSize,
                                    long joinCacheSize, long memoCacheSize) {
    }

    public record BenchmarkStats(String engine, double avgRun1Ms, double avgRun2Ms, double avgRun3Ms,
                                 double speedupMutate, double speedupRevert, double avgMemMb, long hitsDeltaRun2,
                                 long hitsDeltaRun3, boolean allSparqlPassed, RunCacheEvolution cacheEvolution) {
    }

    // ---------------------------------------------------------------------------------------------
    // BURP Runner (No Cache / Direct Baseline)
    // ---------------------------------------------------------------------------------------------
    private BenchmarkStats runBurpNoCacheScenario(String baseMappingPath, String modifiedMappingPath, String query1Path, String query2Path) throws Exception {
        MappingWorkspace workspace = new MappingWorkspace();
        try {
            RmlEvaluator evaluator = new RmlEvaluator(null); // Direct evaluation without cache
            String baseContent = Files.readString(Path.of(baseMappingPath));
            String modifiedContent = Files.readString(Path.of(modifiedMappingPath));

            // --- WARMUP ---
            for (int i = 0; i < getWarmupRuns(); i++) {
                workspace.updateDocumentText(baseMappingPath, baseContent);
                var doc = workspace.loadMappingWithStableIds(baseMappingPath);
                evaluator.evaluate(new EvaluateParams(new IdSelector(baseMappingPath, PlanNodeIdRegistry.getId(doc.triplesMaps.getFirst())), new AllDataContext()), workspace).get();
                workspace.updateDocumentText(baseMappingPath, modifiedContent);
                var docMod = workspace.loadMappingWithStableIds(baseMappingPath);
                evaluator.evaluate(new EvaluateParams(new IdSelector(baseMappingPath, PlanNodeIdRegistry.getId(docMod.triplesMaps.getFirst())), new AllDataContext()), workspace).get();
                workspace.updateDocumentText(baseMappingPath, baseContent);
                var docRev = workspace.loadMappingWithStableIds(baseMappingPath);
                evaluator.evaluate(new EvaluateParams(new IdSelector(baseMappingPath, PlanNodeIdRegistry.getId(docRev.triplesMaps.getFirst())), new AllDataContext()), workspace).get();
            }

            List<Double> run1Times = new ArrayList<>();
            List<Double> run2Times = new ArrayList<>();
            List<Double> run3Times = new ArrayList<>();
            List<Double> memSamples = new ArrayList<>();
            List<EvaluateResult> lastR1 = List.of();
            List<EvaluateResult> lastR2 = List.of();
            List<EvaluateResult> lastR3 = List.of();

            int measured = getMeasuredRuns();
            for (int run = 0; run < measured; run++) {
                workspace.updateDocumentText(baseMappingPath, baseContent);

                // Run 1 (Cold Base Mapping)
                long memBefore = getUsedMemory();
                List<TriplesMap> tms1 = workspace.loadMappingWithStableIds(baseMappingPath).triplesMaps;
                PlanNode target1 = tms1.getFirst();
                String id1 = PlanNodeIdRegistry.getId(target1);
                EvaluateParams params1 = new EvaluateParams(new IdSelector(baseMappingPath, id1), new AllDataContext());

                long t1Start = System.nanoTime();
                lastR1 = evaluator.evaluate(params1, workspace).get();
                long t1Duration = System.nanoTime() - t1Start;
                long memAfter = getUsedMemory();

                // Run 2 (Mutated Mapping)
                workspace.updateDocumentText(baseMappingPath, modifiedContent);
                List<TriplesMap> tms2 = workspace.loadMappingWithStableIds(baseMappingPath).triplesMaps;
                PlanNode target2 = tms2.getFirst();
                String id2 = PlanNodeIdRegistry.getId(target2);
                EvaluateParams params2 = new EvaluateParams(new IdSelector(baseMappingPath, id2), new AllDataContext());

                long t2Start = System.nanoTime();
                lastR2 = evaluator.evaluate(params2, workspace).get();
                long t2Duration = System.nanoTime() - t2Start;

                // Run 3 (Revert to Base Mapping)
                workspace.updateDocumentText(baseMappingPath, baseContent);
                List<TriplesMap> tms3 = workspace.loadMappingWithStableIds(baseMappingPath).triplesMaps;
                PlanNode target3 = tms3.getFirst();
                String id3 = PlanNodeIdRegistry.getId(target3);
                EvaluateParams params3 = new EvaluateParams(new IdSelector(baseMappingPath, id3), new AllDataContext());

                long t3Start = System.nanoTime();
                lastR3 = evaluator.evaluate(params3, workspace).get();
                long t3Duration = System.nanoTime() - t3Start;

                run1Times.add(t1Duration / 1_000_000.0);
                run2Times.add(t2Duration / 1_000_000.0);
                run3Times.add(t3Duration / 1_000_000.0);
                memSamples.add(Math.max(0, memAfter - memBefore) / (1024.0 * 1024.0));
            }

            // Verify SPARQL outside the timed loop
            boolean sparqlPassedAll = verifyWithSparql(convertBurpToJenaModel(lastR1), query1Path)
                    && verifyWithSparql(convertBurpToJenaModel(lastR2), query2Path)
                    && verifyWithSparql(convertBurpToJenaModel(lastR3), query1Path);

            double avgRun1 = run1Times.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double avgRun2 = run2Times.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double avgRun3 = run3Times.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double speedupMutate = avgRun1 / Math.max(0.0001, avgRun2);
            double speedupRevert = avgRun1 / Math.max(0.0001, avgRun3);
            double avgMem = memSamples.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);

            return new BenchmarkStats("BURP (No Cache)", avgRun1, avgRun2, avgRun3, speedupMutate, speedupRevert, avgMem, 0, 0, sparqlPassedAll, null);
        } finally {
            workspace.getCache().invalidateAll();
            workspace.shutdown();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // BURP Runner (Cold vs Warm Incremental vs Warm Revert AST Cache)
    // ---------------------------------------------------------------------------------------------
    private BenchmarkStats runBurpScenario(String baseMappingPath, String modifiedMappingPath, String query1Path, String query2Path) throws Exception {
        MappingWorkspace workspace = new MappingWorkspace();
        try {
            DevServerCache cache = workspace.getCache();
            RmlEvaluator evaluator = new RmlEvaluator(cache);
            String baseContent = Files.readString(Path.of(baseMappingPath));
            String modifiedContent = Files.readString(Path.of(modifiedMappingPath));

            // --- WARMUP ---
            for (int i = 0; i < getWarmupRuns(); i++) {
                workspace.updateDocumentText(baseMappingPath, baseContent);
                List<TriplesMap> tms = workspace.loadMappingWithStableIds(baseMappingPath).triplesMaps;
                evaluator.evaluate(new EvaluateParams(new IdSelector(baseMappingPath, PlanNodeIdRegistry.getId(tms.getFirst())), new AllDataContext()), workspace).get();
                workspace.updateDocumentText(baseMappingPath, modifiedContent);
                List<TriplesMap> tmsMod = workspace.loadMappingWithStableIds(baseMappingPath).triplesMaps;
                evaluator.evaluate(new EvaluateParams(new IdSelector(baseMappingPath, PlanNodeIdRegistry.getId(tmsMod.getFirst())), new AllDataContext()), workspace).get();
                workspace.updateDocumentText(baseMappingPath, baseContent);
                List<TriplesMap> tmsRev = workspace.loadMappingWithStableIds(baseMappingPath).triplesMaps;
                evaluator.evaluate(new EvaluateParams(new IdSelector(baseMappingPath, PlanNodeIdRegistry.getId(tmsRev.getFirst())), new AllDataContext()), workspace).get();
            }

            List<Double> run1Times = new ArrayList<>();
            List<Double> run2Times = new ArrayList<>();
            List<Double> run3Times = new ArrayList<>();
            List<Double> memSamples = new ArrayList<>();
            long totalHitsDeltaRun2 = 0;
            long totalHitsDeltaRun3 = 0;

            com.google.common.cache.CacheStats lastColdStats = null;
            com.google.common.cache.CacheStats lastMutateStats = null;
            com.google.common.cache.CacheStats lastRevertStats = null;
            List<EvaluateResult> lastR1 = List.of();
            List<EvaluateResult> lastR2 = List.of();
            List<EvaluateResult> lastR3 = List.of();

            int measured = getMeasuredRuns();
            for (int run = 0; run < measured; run++) {
                cache.invalidateAll();
                workspace.updateDocumentText(baseMappingPath, baseContent);

                // Cold Run 1 (Base Mapping)
                long memBefore = getUsedMemory();
                List<TriplesMap> tms1 = workspace.loadMappingWithStableIds(baseMappingPath).triplesMaps;
                PlanNode target1 = tms1.getFirst();
                String id1 = PlanNodeIdRegistry.getId(target1);
                EvaluateParams params1 = new EvaluateParams(new IdSelector(baseMappingPath, id1), new AllDataContext());

                long t1Start = System.nanoTime();
                lastR1 = evaluator.evaluate(params1, workspace).get();
                long t1Duration = System.nanoTime() - t1Start;
                long memAfter = getUsedMemory();
                lastColdStats = cache.getStats();

                // Warm Incremental Run 2 (Mutated Mapping)
                workspace.updateDocumentText(baseMappingPath, modifiedContent);
                List<TriplesMap> tms2 = workspace.loadMappingWithStableIds(baseMappingPath).triplesMaps;
                PlanNode target2 = tms2.getFirst();
                String id2 = PlanNodeIdRegistry.getId(target2);
                EvaluateParams params2 = new EvaluateParams(new IdSelector(baseMappingPath, id2), new AllDataContext());

                long hitsBefore2 = cache.getHitCount();
                long t2Start = System.nanoTime();
                lastR2 = evaluator.evaluate(params2, workspace).get();
                long t2Duration = System.nanoTime() - t2Start;
                long hitsAfter2 = cache.getHitCount();
                lastMutateStats = cache.getStats();
                totalHitsDeltaRun2 += (hitsAfter2 - hitsBefore2);

                // Warm Revert Run 3 (Revert back to Base Mapping)
                workspace.updateDocumentText(baseMappingPath, baseContent);
                List<TriplesMap> tms3 = workspace.loadMappingWithStableIds(baseMappingPath).triplesMaps;
                PlanNode target3 = tms3.getFirst();
                String id3 = PlanNodeIdRegistry.getId(target3);
                EvaluateParams params3 = new EvaluateParams(new IdSelector(baseMappingPath, id3), new AllDataContext());

                long hitsBefore3 = cache.getHitCount();
                long t3Start = System.nanoTime();
                lastR3 = evaluator.evaluate(params3, workspace).get();
                long t3Duration = System.nanoTime() - t3Start;
                long hitsAfter3 = cache.getHitCount();
                lastRevertStats = cache.getStats();
                totalHitsDeltaRun3 += (hitsAfter3 - hitsBefore3);

                run1Times.add(t1Duration / 1_000_000.0);
                run2Times.add(t2Duration / 1_000_000.0);
                run3Times.add(t3Duration / 1_000_000.0);
                memSamples.add(Math.max(0, memAfter - memBefore) / (1024.0 * 1024.0));
            }

            // Verify SPARQL outside the timed loop
            boolean sparqlPassedAll = verifyWithSparql(convertBurpToJenaModel(lastR1), query1Path)
                    && verifyWithSparql(convertBurpToJenaModel(lastR2), query2Path)
                    && verifyWithSparql(convertBurpToJenaModel(lastR3), query1Path);

            double avgRun1 = run1Times.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double avgRun2 = run2Times.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double avgRun3 = run3Times.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double speedupMutate = avgRun1 / Math.max(0.0001, avgRun2);
            double speedupRevert = avgRun1 / Math.max(0.0001, avgRun3);
            double avgMem = memSamples.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);

            RunCacheEvolution evo = new RunCacheEvolution(lastColdStats, lastMutateStats, lastRevertStats, cache.getSourceIterationCacheSize(), cache.getParentJoinCacheSize(), cache.getNodeMemoCacheSize());

            return new BenchmarkStats("BURP (Incremental)", avgRun1, avgRun2, avgRun3, speedupMutate, speedupRevert, avgMem, totalHitsDeltaRun2 / measured, totalHitsDeltaRun3 / measured, sparqlPassedAll, evo);
        } finally {
            workspace.getCache().invalidateAll();
            workspace.shutdown();
        }
    }

    private void printComparison(String scenarioName, int recordCount, BenchmarkStats burpNoCache, BenchmarkStats burpIncr) {
        int warmup = getWarmupRuns();
        int measured = getMeasuredRuns();
        System.out.println("\n==========================================================================================================================");
        System.out.printf(" SCENARIO: %s (Records: %,d | %d measured runs after %d warmups)%n", scenarioName, recordCount, measured, warmup);
        System.out.println("==========================================================================================================================");
        System.out.printf("%-20s | %-12s | %-12s | %-12s | %-10s | %-10s | %-10s | %-10s%n", "Engine", "Run 1 (Cold)", "Run 2 (Mutate)", "Run 3 (Revert)", "Mut Speed", "Rev Speed", "Mem Delta", "SPARQL Ok");
        System.out.println("---------------------+--------------+--------------+--------------+------------+------------+------------+-----------");
        System.out.printf("%-20s | %8.3f ms  | %8.3f ms  | %8.3f ms  | %8.2fx   | %8.2fx   | %8.2f MB | %-10s%n", burpNoCache.engine(), burpNoCache.avgRun1Ms(), burpNoCache.avgRun2Ms(), burpNoCache.avgRun3Ms(), burpNoCache.speedupMutate(), burpNoCache.speedupRevert(), burpNoCache.avgMemMb(), burpNoCache.allSparqlPassed());
        System.out.printf("%-20s | %8.3f ms  | %8.3f ms  | %8.3f ms  | %8.2fx   | %8.2fx   | %8.2f MB | %-10s%n", burpIncr.engine(), burpIncr.avgRun1Ms(), burpIncr.avgRun2Ms(), burpIncr.avgRun3Ms(), burpIncr.speedupMutate(), burpIncr.speedupRevert(), burpIncr.avgMemMb(), burpIncr.allSparqlPassed());
        System.out.println("--------------------------------------------------------------------------------------------------------------------------");
        double mutateVsNoCache = burpNoCache.avgRun2Ms() / Math.max(0.0001, burpIncr.avgRun2Ms());
        double revertVsNoCache = burpNoCache.avgRun3Ms() / Math.max(0.0001, burpIncr.avgRun3Ms());
        System.out.printf("=> BURP Incremental (Run 2) is %.2fx faster vs BURP Direct (No-Cache)%n", mutateVsNoCache);
        System.out.printf("=> BURP Reverted    (Run 3) is %.2fx faster vs BURP Direct (No-Cache)%n", revertVsNoCache);

        if (burpIncr.cacheEvolution() != null) {
            var evo = burpIncr.cacheEvolution();
            System.out.println("--------------------------------------------------------------------------------------------------------------------------");
            System.out.println(" [CACHE EVOLUTION ACROSS RUNS]");
            System.out.printf("   * After Run 1 (Cold Start) : Requests: %,d (Hits: %,d | Misses: %,d | Hit Rate: %.2f%%)%n", evo.coldStats().requestCount(), evo.coldStats().hitCount(), evo.coldStats().missCount(), evo.coldStats().hitRate() * 100.0);
            System.out.printf("   * After Run 2 (Mutate)     : Requests: %,d (Hits: %,d | Misses: %,d | Hit Rate: %.2f%%)%n", evo.mutateStats().requestCount(), evo.mutateStats().hitCount(), evo.mutateStats().missCount(), evo.mutateStats().hitRate() * 100.0);
            System.out.printf("   * After Run 3 (Revert/Undo): Requests: %,d (Hits: %,d | Misses: %,d | Hit Rate: %.2f%%)%n", evo.revertStats().requestCount(), evo.revertStats().hitCount(), evo.revertStats().missCount(), evo.revertStats().hitRate() * 100.0);
            System.out.printf("   * Current Tier Sizes       : Sources: %,d | Join Tables: %,d | Memoized Nodes: %,d entries%n", evo.sourceCacheSize(), evo.joinCacheSize(), evo.memoCacheSize());
        }
        System.out.println("==========================================================================================================================\n");
    }

    @Test
    public void testParentSubjectChangeIncremental() throws Exception {
        int records = getRecordsCount();
        Path dataDir = Path.of("src/test/resources/perf/incremental/parent_subject_change");
        IncrementalDataGenerator.generateParentSubjectChangeData(dataDir, records);

        String baseMapping = dataDir.resolve("mapping_base.ttl").toString();
        String modifiedMapping = dataDir.resolve("mapping_modified.ttl").toString();
        String q1 = dataDir.resolve("verify_run1.rq").toString();
        String q2 = dataDir.resolve("verify_run2.rq").toString();

        BenchmarkStats burpNoCache = runBurpNoCacheScenario(baseMapping, modifiedMapping, q1, q2);
        BenchmarkStats burpStats = runBurpScenario(baseMapping, modifiedMapping, q1, q2);

        printComparison("Parent TriplesMap Subject Change", records, burpNoCache, burpStats);

        assertThat(burpStats.hitsDeltaRun2()).isGreaterThan(0);
        assertThat(burpNoCache.allSparqlPassed()).isTrue();
        assertThat(burpStats.allSparqlPassed()).isTrue();
    }

    @Test
    public void testLogicalViewFieldChangeIncremental() throws Exception {
        int records = getRecordsCount();
        Path dataDir = Path.of("src/test/resources/perf/incremental/logical_view_field_change");
        IncrementalDataGenerator.generateLogicalViewData(dataDir, records);

        String baseMapping = dataDir.resolve("mapping_base.ttl").toString();
        String modifiedMapping = dataDir.resolve("mapping_modified.ttl").toString();
        String q1 = dataDir.resolve("verify_run1.rq").toString();
        String q2 = dataDir.resolve("verify_run2.rq").toString();

        BenchmarkStats burpNoCache = runBurpNoCacheScenario(baseMapping, modifiedMapping, q1, q2);
        BenchmarkStats burpStats = runBurpScenario(baseMapping, modifiedMapping, q1, q2);

        printComparison("Logical View Field Column Change", records, burpNoCache, burpStats);

        assertThat(burpStats.hitsDeltaRun2()).isGreaterThan(0);
        assertThat(burpNoCache.allSparqlPassed()).isTrue();
        assertThat(burpStats.allSparqlPassed()).isTrue();
    }

    @Test
    public void testPomPredicateChangeIncremental() throws Exception {
        int records = getRecordsCount();
        Path dataDir = Path.of("src/test/resources/perf/incremental/pom_predicate_change");
        IncrementalDataGenerator.generatePomPredicateChangeData(dataDir, records);

        String baseMapping = dataDir.resolve("mapping_base.ttl").toString();
        String modifiedMapping = dataDir.resolve("mapping_modified.ttl").toString();
        String q1 = dataDir.resolve("verify_run1.rq").toString();
        String q2 = dataDir.resolve("verify_run2.rq").toString();

        BenchmarkStats burpNoCache = runBurpNoCacheScenario(baseMapping, modifiedMapping, q1, q2);
        BenchmarkStats burpStats = runBurpScenario(baseMapping, modifiedMapping, q1, q2);

        printComparison("POM Predicate Change", records, burpNoCache, burpStats);

        assertThat(burpStats.hitsDeltaRun2()).isGreaterThan(0);
        assertThat(burpNoCache.allSparqlPassed()).isTrue();
        assertThat(burpStats.allSparqlPassed()).isTrue();
    }

    @Test
    public void testJoinConditionChangeIncremental() throws Exception {
        int records = getRecordsCount();
        Path dataDir = Path.of("src/test/resources/perf/incremental/join_condition_change");
        IncrementalDataGenerator.generateJoinConditionChangeData(dataDir, records);

        String baseMapping = dataDir.resolve("mapping_base.ttl").toString();
        String modifiedMapping = dataDir.resolve("mapping_modified.ttl").toString();
        String q1 = dataDir.resolve("verify_run1.rq").toString();
        String q2 = dataDir.resolve("verify_run2.rq").toString();

        BenchmarkStats burpNoCache = runBurpNoCacheScenario(baseMapping, modifiedMapping, q1, q2);
        BenchmarkStats burpStats = runBurpScenario(baseMapping, modifiedMapping, q1, q2);

        printComparison("Join Condition Change", records, burpNoCache, burpStats);

        assertThat(burpStats.hitsDeltaRun2()).isGreaterThan(0);
        assertThat(burpNoCache.allSparqlPassed()).isTrue();
        assertThat(burpStats.allSparqlPassed()).isTrue();
    }

    private static long getUsedMemory() {
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    private Model convertBurpToJenaModel(List<EvaluateResult> results) {
        Model model = ModelFactory.createDefaultModel();
        for (EvaluateResult res : results) {
            for (RmlEvaluationResult r : res.generatedRdf()) {
                if (r instanceof RdfStatement st) {
                    Resource s = st.getSubject() instanceof IRITerm iri ? model.createResource(iri.uri()) : model.createResource(new AnonId(((BlankNodeTerm) st.getSubject()).id()));
                    Property p = model.createProperty(st.getPredicate().uri());
                    RDFNode o;
                    if (st.getObject() instanceof IRITerm iri) {
                        o = model.createResource(iri.uri());
                    } else if (st.getObject() instanceof BlankNodeTerm bnode) {
                        o = model.createResource(new AnonId(bnode.id()));
                    } else if (st.getObject() instanceof LiteralTerm lit) {
                        if (lit.language() != null && !lit.language().isBlank()) {
                            o = model.createLiteral(lit.value(), lit.language());
                        } else if (lit.datatype() != null && lit.datatype().uri() != null && !lit.datatype().uri().isBlank()) {
                            o = model.createTypedLiteral(lit.value(), TypeMapper.getInstance().getSafeTypeByName(lit.datatype().uri()));
                        } else {
                            o = model.createLiteral(lit.value());
                        }
                    } else {
                        o = model.createLiteral(st.getObject().toString());
                    }
                    model.add(s, p, o);
                }
            }
        }
        return model;
    }

    private boolean verifyWithSparql(Model model, String sparqlPath) throws IOException {
        String queryString = Files.readString(Path.of(sparqlPath));
        Query query = QueryFactory.create(queryString);
        try (QueryExecution qexec = QueryExecutionFactory.create(query, model)) {
            if (query.isAskType()) {
                return qexec.execAsk();
            } else if (query.isSelectType()) {
                ResultSet rs = qexec.execSelect();
                return rs.hasNext();
            }
        }
        return true;
    }
}
