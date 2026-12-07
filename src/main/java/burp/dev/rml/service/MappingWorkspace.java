package burp.dev.rml.service;

import burp.dev.NodeSelectorMatcher;
import burp.dev.rml.service.cache.DevServerCache;
import burp.dev.rml.service.completion.MappingCompleter;
import burp.dev.rml.service.eval.EvaluationDataContext;
import burp.dev.rml.service.eval.RangeDataContext;
import burp.dev.rml.service.eval.RmlEvaluator;
import burp.dev.rml.service.hint.InlineHintsEvaluationMode;
import burp.dev.rml.service.hint.LspInlineHintProvider;
import burp.dev.rml.service.ontology.OntologyLoader;
import burp.dev.rml.service.ontology.OntologyRegistry;
import burp.dev.rml.service.selector.*;
import burp.dev.rml.service.source.LspCodeLensProvider;
import burp.model.MappingDocument;
import burp.model.PlanNode;
import burp.model.PlanNodeIdRegistry;
import burp.model.TriplesMap;
import burp.parse.RmlLoader;
import burp.parse.ValidationMode;
import burp.dev.rml.service.validator.RmlValidationService;
import burp.reporting.BurpException;
import burp.reporting.RmlExecutionReport;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import org.apache.jena.rdf.model.Model;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * Manages in-memory document buffers, file parsing, AST tree wiring, and structure selector resolution.
 */
@NullMarked
public class MappingWorkspace implements WorkspaceService {

    private final Map<String, String> openDocuments = new ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> documentPrefixes = new ConcurrentHashMap<>();
    private Path currentWorkingDirectory = Path.of("");
    private RmlSettings rmlSettings = new RmlSettings(
            null,
            new InlineHintsSettings(true, InlineHintsEvaluationMode.COHERENT, null),
            null,
            null
    );
    private SwlsSettings swlsSettings = new SwlsSettings(null);
    private @Nullable LanguageClient client = null;

    private RmlValidationService validationService = new RmlValidationService();

    public RmlValidationService getValidationService() {
        return validationService;
    }

    public void setValidationService(RmlValidationService validationService) {
        this.validationService = validationService;
    }

    public void shutdown() {
        validationService.shutdown();
    }

    public void connect(LanguageClient client) {
        this.client = client;
        pullConfigurationFromClient();
    }

    public void pullConfigurationFromClient() {
        if (client == null) {
            return;
        }
        ConfigurationItem rmlItem = new ConfigurationItem();
        rmlItem.setSection("rml");
        ConfigurationItem swlsItem = new ConfigurationItem();
        swlsItem.setSection("swls");
        ConfigurationParams params = new ConfigurationParams(List.of(rmlItem, swlsItem));
        try {
            client.configuration(params).thenAccept(results -> {
                if (results != null) {
                    for (Object res : results) {
                        if (res != null) {
                            updateSettings(res);
                        }
                    }
                }
            }).exceptionally(ex -> null);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
        updateSettings(params.getSettings());
        pullConfigurationFromClient();
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        cache.invalidateAll();
        clearOntologyRegistries();
    }

    public RmlSettings getRmlSettings() {
        return rmlSettings;
    }

    public void setRmlSettings(RmlSettings rmlSettings) {
        this.rmlSettings = rmlSettings;
    }

    public @Nullable String getBaseIri() {
        return rmlSettings.baseIRI();
    }

    public void setBaseIri(@Nullable String baseIri) {
        String sanitized = (baseIri != null && !baseIri.isBlank()) ? baseIri : null;
        this.rmlSettings = new RmlSettings(sanitized, rmlSettings.inlineHints(), rmlSettings.iterationSampleLimit(), rmlSettings.ontologies());
    }

    public boolean isInlineHintsEvaluationEnabled() {
        return rmlSettings.inlineHints() == null || rmlSettings.inlineHints().enableEvaluation() == null || rmlSettings.inlineHints().enableEvaluation();
    }

    public void setInlineHintsEvaluationEnabled(boolean inlineHintsEvaluationEnabled) {
        InlineHintsSettings current = rmlSettings.inlineHints();
        InlineHintsSettings updated = new InlineHintsSettings(
                inlineHintsEvaluationEnabled,
                current != null ? current.evaluationMode() : InlineHintsEvaluationMode.COHERENT,
                current != null ? current.joinIndexLimit() : null
        );
        this.rmlSettings = new RmlSettings(rmlSettings.baseIRI(), updated, rmlSettings.iterationSampleLimit(), rmlSettings.ontologies());
    }

    public InlineHintsEvaluationMode getInlineHintsEvaluationMode() {
        return (rmlSettings.inlineHints() != null && rmlSettings.inlineHints().evaluationMode() != null)
                ? rmlSettings.inlineHints().evaluationMode()
                : InlineHintsEvaluationMode.COHERENT;
    }

    public void setInlineHintsEvaluationMode(InlineHintsEvaluationMode inlineHintsEvaluationMode) {
        InlineHintsSettings current = rmlSettings.inlineHints();
        InlineHintsSettings updated = new InlineHintsSettings(
                current != null ? current.enableEvaluation() : true,
                inlineHintsEvaluationMode,
                current != null ? current.joinIndexLimit() : null
        );
        this.rmlSettings = new RmlSettings(rmlSettings.baseIRI(), updated, rmlSettings.iterationSampleLimit(), rmlSettings.ontologies());
    }

    public @Nullable Integer getJoinIndexLimit() {
        return rmlSettings.inlineHints() != null ? rmlSettings.inlineHints().joinIndexLimit() : null;
    }

    public void setJoinIndexLimit(@Nullable Integer joinIndexLimit) {
        InlineHintsSettings current = rmlSettings.inlineHints();
        InlineHintsSettings updated = new InlineHintsSettings(
                current != null ? current.enableEvaluation() : true,
                current != null ? current.evaluationMode() : InlineHintsEvaluationMode.COHERENT,
                joinIndexLimit
        );
        this.rmlSettings = new RmlSettings(rmlSettings.baseIRI(), updated, rmlSettings.iterationSampleLimit(), rmlSettings.ontologies());
    }

    public @Nullable Integer getIterationSampleLimit() {
        return rmlSettings.iterationSampleLimit();
    }

    public void setIterationSampleLimit(@Nullable Integer iterationSampleLimit) {
        this.rmlSettings = new RmlSettings(rmlSettings.baseIRI(), rmlSettings.inlineHints(), iterationSampleLimit, rmlSettings.ontologies());
    }

    private final Map<String, EvaluationDataContext> documentInlineDataContexts = new ConcurrentHashMap<>();
    private final Map<String, Position> documentCursorPositions = new ConcurrentHashMap<>();

    public EvaluationDataContext getInlineDataContext(String documentUri) {
        return documentInlineDataContexts.getOrDefault(documentUri, new RangeDataContext(0, 1));
    }

    public void setInlineDataContext(String documentUri, EvaluationDataContext dataContext) {
        documentInlineDataContexts.put(documentUri, dataContext);
    }

    public @Nullable Position getCursorPosition(String documentUri) {
        return documentCursorPositions.get(documentUri);
    }

    public void setCursorPosition(String documentUri, Position position) {
        documentCursorPositions.put(documentUri, position);
    }

    public record SwlsSettings(@Nullable List<String> ontologies) {
    }

    public record Settings(
            @Nullable RmlSettings rml,
            @Nullable SwlsSettings swls
    ) {
    }

    public record RmlSettings(
            @Nullable String baseIRI,
            @Nullable InlineHintsSettings inlineHints,
            @Nullable Integer iterationSampleLimit,
            @Nullable List<String> ontologies
    ) {
    }

    public record InlineHintsSettings(
            @Nullable Boolean enableEvaluation,
            @Nullable InlineHintsEvaluationMode evaluationMode,
            @Nullable Integer joinIndexLimit
    ) {
    }

    public List<String> getConfiguredOntologies() {
        Set<String> all = new LinkedHashSet<>();
        if (rmlSettings.ontologies() != null) {
            all.addAll(rmlSettings.ontologies());
        }
        if (swlsSettings.ontologies() != null) {
            all.addAll(swlsSettings.ontologies());
        }
        return new ArrayList<>(all);
    }

    public SwlsSettings getSwlsSettings() {
        return swlsSettings;
    }

    public void updateSettings(@Nullable Object rawSettings) {
        if (rawSettings == null) return;
        try {
            Gson gson = new GsonBuilder().serializeNulls().create();
            JsonElement jsonElement = (rawSettings instanceof JsonElement je) ? je : gson.toJsonTree(rawSettings);
            Settings settings = gson.fromJson(jsonElement, Settings.class);

            // Check swls settings
            SwlsSettings incomingSwls = (settings != null && settings.swls != null)
                    ? settings.swls
                    : gson.fromJson(jsonElement, SwlsSettings.class);
            if (incomingSwls != null && incomingSwls.ontologies() != null) {
                this.swlsSettings = incomingSwls;
                clearOntologyRegistries();
            }

            // Check rml settings
            RmlSettings incoming = (settings != null && settings.rml != null)
                    ? settings.rml
                    : gson.fromJson(jsonElement, RmlSettings.class);

            if (incoming != null && (incoming.baseIRI != null || incoming.inlineHints != null || incoming.iterationSampleLimit != null || incoming.ontologies != null)) {
                String newBase = incoming.baseIRI != null
                        ? ((!incoming.baseIRI.isBlank()) ? incoming.baseIRI : null)
                        : rmlSettings.baseIRI();
                Integer newSampleLimit = incoming.iterationSampleLimit != null
                        ? incoming.iterationSampleLimit
                        : rmlSettings.iterationSampleLimit();
                List<String> newOntologies = incoming.ontologies != null
                        ? incoming.ontologies
                        : rmlSettings.ontologies();

                InlineHintsSettings currentHints = rmlSettings.inlineHints();
                InlineHintsSettings incomingHints = incoming.inlineHints;
                InlineHintsSettings newHints;
                if (incomingHints != null) {
                    newHints = new InlineHintsSettings(
                            incomingHints.enableEvaluation != null ? incomingHints.enableEvaluation : (currentHints != null ? currentHints.enableEvaluation() : true),
                            incomingHints.evaluationMode != null ? incomingHints.evaluationMode : (currentHints != null ? currentHints.evaluationMode() : InlineHintsEvaluationMode.COHERENT),
                            incomingHints.joinIndexLimit != null ? incomingHints.joinIndexLimit : (currentHints != null ? currentHints.joinIndexLimit() : null)
                    );
                } else {
                    newHints = currentHints;
                }

                this.rmlSettings = new RmlSettings(newBase, newHints, newSampleLimit, newOntologies);
                clearOntologyRegistries();
            }
        } catch (Exception ignored) {
        }
    }

    public Path getCurrentWorkingDirectory() {
        return currentWorkingDirectory;
    }

    public void setCurrentWorkingDirectory(@Nullable Path currentWorkingDirectory) {
        this.currentWorkingDirectory = currentWorkingDirectory != null ? currentWorkingDirectory : Path.of("");
    }

    public void updateDocumentText(String uri, String text) {
        openDocuments.put(uri, text);
        invalidateOntologyRegistry(uri);
    }

    public void removeDocument(String uri) {
        openDocuments.remove(uri);
        invalidateOntologyRegistry(uri);
    }

    private final Map<String, OntologyRegistry> documentOntologies = new ConcurrentHashMap<>();

    public OntologyRegistry getOntologyRegistry(@Nullable Model mappingModel, @Nullable String mappingFileUri) {
        if (mappingFileUri != null) {
            return documentOntologies.computeIfAbsent(mappingFileUri, uri ->
                    OntologyLoader.loadForWorkspace(this, mappingModel, uri)
            );
        }
        return OntologyLoader.loadForWorkspace(this, mappingModel, null);
    }

    public void invalidateOntologyRegistry(String mappingFileUri) {
        documentOntologies.remove(mappingFileUri);
    }

    public void clearOntologyRegistries() {
        documentOntologies.clear();
    }

    private final DevServerCache cache = new DevServerCache();
    private final MappingCompleter mappingCompleter = new MappingCompleter();
    private final LspInlineHintProvider inlayHintProvider = new LspInlineHintProvider();
    private final LspCodeLensProvider codeLensProvider = new LspCodeLensProvider();
    private final RmlEvaluator evaluator = new RmlEvaluator(cache);

    public DevServerCache getCache() {
        return cache;
    }

    public RmlEvaluator getEvaluator() {
        return evaluator;
    }

    private final TextDocumentService textDocumentService = new TextDocumentService() {
        @Override
        public void didOpen(DidOpenTextDocumentParams params) {
            String uri = params.getTextDocument().getUri();
            openDocuments.put(uri, params.getTextDocument().getText());
            invalidateOntologyRegistry(uri);
            validationService.onDocumentOpened(uri, MappingWorkspace.this, client);
        }

        @Override
        public void didChange(DidChangeTextDocumentParams params) {
            String uri = params.getTextDocument().getUri();
            if (!params.getContentChanges().isEmpty()) {
                openDocuments.put(uri, params.getContentChanges().getFirst().getText());
                invalidateOntologyRegistry(uri);
                validationService.onDocumentChanged(uri, MappingWorkspace.this, client);
            }
        }

        @Override
        public void didClose(DidCloseTextDocumentParams params) {
            String uri = params.getTextDocument().getUri();
            openDocuments.remove(uri);
            invalidateOntologyRegistry(uri);
            validationService.onDocumentClosed(uri, client);
        }

        @Override
        public void didSave(DidSaveTextDocumentParams params) {
            String uri = params.getTextDocument().getUri();
            if (params.getText() != null) {
                openDocuments.put(uri, params.getText());
            }
            invalidateOntologyRegistry(uri);
            validationService.onDocumentSaved(uri, MappingWorkspace.this, client);
        }

        @Override
        public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams params) {
            return mappingCompleter.complete(params, MappingWorkspace.this);
        }

        @Override
        public CompletableFuture<List<InlayHint>> inlayHint(InlayHintParams params) {
            return inlayHintProvider.provideInlayHints(params, MappingWorkspace.this, evaluator);
        }

        @Override
        public CompletableFuture<List<? extends CodeLens>> codeLens(CodeLensParams params) {
            return codeLensProvider.provideCodeLenses(params, MappingWorkspace.this);
        }
    };

    public TextDocumentService getTextDocumentService() {
        return textDocumentService;
    }

    public record ResolvedNode(PlanNode targetNode, MappingDocument mappingDocument) {
    }

    public ResolvedNode resolveNode(@Nullable StructureSelector selector) throws Exception {
        if (selector == null) {
            throw new IllegalArgumentException("Structure selector cannot be null");
        }
        String mappingFileUri = getMappingFileUri(selector);
        var mappingDocument = loadMappingWithStableIds(mappingFileUri);
        PlanNode found = findNodeBySelector(selector, mappingDocument);
        if (found == null && !mappingDocument.triplesMaps.isEmpty()) {
            found = mappingDocument.triplesMaps.getFirst();
        }
        if (found == null) {
            throw new IllegalArgumentException("Could not resolve node for structure selector: " + selector);
        }
        return new ResolvedNode(found, mappingDocument);
    }

    public record LoadedMapping(
            MappingDocument document,
            RmlLoader loader,
            @Nullable Model model,
            RmlExecutionReport report
    ) {
    }

    public LoadedMapping loadMappingDetailed(String mappingFileUri) throws Exception {
        return loadMappingDetailed(mappingFileUri, ValidationMode.LENIENT);
    }

    public LoadedMapping loadMappingDetailed(String mappingFileUri, ValidationMode validationMode) {
        String documentText = getOpenDocumentText(mappingFileUri);
        Path mappingPath = normalizePath(mappingFileUri);
        if (!mappingPath.isAbsolute()) {
            mappingPath = currentWorkingDirectory.resolve(mappingPath).normalize();
        }

        RmlExecutionReport report = new RmlExecutionReport();
        RmlLoader loader = (documentText != null)
                ? new RmlLoader(documentText).withMappingPath(mappingPath)
                : new RmlLoader(mappingPath);
        loader.withCurrentDirectory(currentWorkingDirectory)
                .withReport(report)
                .withValidationMode(validationMode);

        MappingDocument document = loader.loadMappingDocument();
        if (!report.getErrors().isEmpty() && document.triplesMaps.isEmpty()) {
            throw new BurpException(report.getErrors().getFirst());
        }
        documentPrefixes.put(mappingFileUri, new HashMap<>(document.prefixMap));
        return new LoadedMapping(document, loader, loader.getMappingModel(), report);
    }

    public List<TriplesMap> loadMapping(String mappingFileUri) throws Exception {
        return loadMappingDetailed(mappingFileUri, ValidationMode.LENIENT).document().triplesMaps;
    }

    public Path normalizePath(String uriOrPath) {
        if (uriOrPath.startsWith("file:///")) {
            try {
                return Path.of(URI.create(uriOrPath));
            } catch (Exception ignored) {
            }
        } else if (uriOrPath.startsWith("file://")) {
            return Path.of(uriOrPath.substring(7));
        } else if (uriOrPath.startsWith("file:")) {
            return Path.of(uriOrPath.substring(5));
        }
        return Path.of(uriOrPath);
    }

    public Map<String, String> getPrefixMap(String mappingFileUri) {
        Map<String, String> map = new LinkedHashMap<>(RmlEvaluationResultFormatter.DEFAULT_PREFIXES);
        Map<String, String> docMap = documentPrefixes.get(mappingFileUri);
        if (docMap != null) {
            map.putAll(docMap);
        }
        return map;
    }

    public MappingDocument loadMappingWithStableIds(String mappingFileUri) throws Exception {
        List<TriplesMap> triplesMaps = loadMapping(mappingFileUri);
        MappingDocument document = new MappingDocument(triplesMaps);

        PlanNodeIdRegistry.clear();

        // Generate and assign deterministic IDs to all nodes
        List<PlanNode> allNodes = new ArrayList<>();
        collectAllNodes(document, allNodes);
        for (PlanNode node : allNodes) {
            PlanNodeIdRegistry.getId(node);
        }

        return document;
    }


    public String getMappingFileUri(StructureSelector selector) {
        return switch (selector) {
            case CursorSelector cursorSel -> cursorSel.mappingFileUri();
            case IdSelector idSel -> idSel.mappingFileUri();
            case IriSelector iriSel -> iriSel.mappingFileUri();
            case DocumentSelector docSel -> docSel.mappingFileUri();
        };
    }

    public @Nullable String getOpenDocumentText(@Nullable String mappingFileUri) {
        if (mappingFileUri == null) {
            return null;
        }
        if (openDocuments.containsKey(mappingFileUri)) {
            return openDocuments.get(mappingFileUri);
        }
        if (!mappingFileUri.startsWith("file://")) {
            String withPrefix = "file://" + (mappingFileUri.startsWith("/") ? "" : "/") + mappingFileUri;
            if (openDocuments.containsKey(withPrefix)) {
                return openDocuments.get(withPrefix);
            }
            String withOneSlash = "file:" + (mappingFileUri.startsWith("/") ? "" : "/") + mappingFileUri;
            if (openDocuments.containsKey(withOneSlash)) {
                return openDocuments.get(withOneSlash);
            }
        }
        return null;
    }

    public @Nullable PlanNode findNodeBySelector(@Nullable StructureSelector selector, MappingDocument mappingDocument) {
        if (selector == null) {
            return null;
        }

        List<PlanNode> allNodes = new ArrayList<>();
        collectAllNodes(mappingDocument, allNodes);

        switch (selector) {
            case CursorSelector cursorSelector -> {
                List<PlanNode> candidates = allNodes.stream()
                        .filter(node -> NodeSelectorMatcher.matchesExact(node, cursorSelector))
                        .toList();
                if (candidates.isEmpty()) {
                    candidates = allNodes.stream()
                            .filter(node -> NodeSelectorMatcher.matches(node, cursorSelector))
                            .toList();
                }
                if (candidates.isEmpty()) return null;

                PlanNode bestMatch = candidates.getFirst();
                int maxDepth = getNodeDepth(bestMatch);
                for (PlanNode node : candidates) {
                    int depth = getNodeDepth(node);
                    if (depth > maxDepth) {
                        maxDepth = depth;
                        bestMatch = node;
                    }
                }
                return bestMatch;
            }
            case IdSelector idSel -> {
                PlanNode node = PlanNodeIdRegistry.getNodeById(idSel.id());
                if (node != null) {
                    return node;
                }
                for (PlanNode n : allNodes) {
                    if (NodeSelectorMatcher.matches(n, idSel)) {
                        return n;
                    }
                }
            }
            case IriSelector iriSel -> {
                for (PlanNode node : allNodes) {
                    if (NodeSelectorMatcher.matches(node, iriSel)) {
                        return node;
                    }
                }
                String fileUri = iriSel.mappingFileUri();
                if (fileUri != null) {
                    var prefixMap = getPrefixMap(fileUri);
                    // FIXME Instead expand iriSelector thanks to prefixes, if the expansion was possible search again.
                    if (!prefixMap.isEmpty()) {
                        for (PlanNode node : allNodes) {
                            if (node.getIri() != null) {
                                String rawIri = PlanNode.resourceToIriOrBNode(node.getIri());
                                String compacted = RmlEvaluationResultFormatter.compactIri(rawIri, prefixMap);
                                if (compacted.equals(iriSel.iri())) {
                                    return node;
                                }
                            }
                        }
                    }
                }
            }
            case DocumentSelector docSel -> {
                return !mappingDocument.triplesMaps.isEmpty() ? mappingDocument.triplesMaps.getFirst() : null;
            }
            default -> {
            }
        }
        return null;
    }

    /**
     * Get all the children of a node added to the list.
     *
     * @param node will collect itself and its children
     * @param list list accumulator of children
     * @see PlanNode#descendants(Class) to collect all children of a given type.
     */
    public void collectAllNodes(PlanNode node, List<PlanNode> list) {
        if (list.contains(node)) return;
        list.add(node);
        if (node.children() != null) {
            for (PlanNode child : node.children()) {
                collectAllNodes(child, list);
            }
        }
        if (node.dependencies() != null) {
            for (PlanNode dep : node.dependencies()) {
                collectAllNodes(dep, list);
            }
        }
        if (node.references() != null) {
            for (PlanNode ref : node.references()) {
                collectAllNodes(ref, list);
            }
        }
    }

    public int getNodeDepth(PlanNode node) {
        int depth = 0;
        PlanNode current = node;
        while (current != null && current.getParent() != null) {
            depth++;
            current = current.getParent();
        }
        return depth;
    }

    public boolean isDescendantOf(PlanNode node, @Nullable PlanNode potentialAncestor) {
        PlanNode p = node.getParent();
        while (p != null) {
            if (p == potentialAncestor) return true;
            p = p.getParent();
        }
        return false;
    }
}
