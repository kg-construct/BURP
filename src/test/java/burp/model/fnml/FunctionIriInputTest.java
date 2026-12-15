package burp.model.fnml;

import burp.model.LogicalTarget;
import burp.model.MappingDocument;
import burp.model.RdfStatement;
import burp.model.rdf.BlankNodeTerm;
import burp.model.rdf.IRITerm;
import burp.model.rdf.LiteralTerm;
import burp.model.rdf.RdfSeqTerm;
import burp.parse.RmlLoader;
import burp.processor.RmlProcessor;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/// Tests that function inputs with `rml:termType rml:IRI` pass the IRI string itself
/// (without N-Triples angle brackets `<...>`) to the invoked function.
@NullMarked
public class FunctionIriInputTest {

    private static final Path RESOURCES_DIR = Path.of("src/test/resources/burp/fnml_iri_input");

    // TODO: remove once kg-construct/rml-lv#119 (RMLLVTC0012a) is merged and rml-modules/rml-lv is updated
    @Test
    void functionInputWithIriTermTypeReceivesBareIri() throws Exception {
        MappingDocument doc = new RmlLoader(RESOURCES_DIR.resolve("mapping-template-iri.ttl")).loadMappingDocument();
        List<RdfStatement> statements = new RmlProcessor().executeToStatements(doc).get(LogicalTarget.DEFAULT);

        assertThat(statements)
                .extracting(
                        stmt -> ((IRITerm) stmt.getSubject()).uri(),
                        stmt -> stmt.getPredicate().uri(),
                        stmt -> ((LiteralTerm) stmt.getObject()).value()
                )
                .containsExactlyInAnyOrder(
                        tuple("http://example.org/person/alice", "http://example.org/upper", "HTTP://EXAMPLE.ORG/ALICE"),
                        tuple("http://example.org/person/bob", "http://example.org/upper", "HTTP://EXAMPLE.ORG/BOB")
                );
    }

    // TODO: remove once kg-construct/rml-lv#119 (RMLLVTC0012a) is merged and rml-modules/rml-lv is updated
    @Test
    void logicalViewFieldFunctionInputWithRelativeIriReceivesBareResolvedIri() throws Exception {
        MappingDocument doc = new RmlLoader(RESOURCES_DIR.resolve("mapping-lv-relative-iri.ttl")).loadMappingDocument();
        List<RdfStatement> statements = new RmlProcessor().executeToStatements(doc).get(LogicalTarget.DEFAULT);

        assertThat(statements)
                .extracting(
                        stmt -> ((IRITerm) stmt.getSubject()).uri(),
                        stmt -> stmt.getPredicate().uri(),
                        stmt -> ((LiteralTerm) stmt.getObject()).value()
                )
                .containsExactlyInAnyOrder(
                        tuple("http://example.org/person/alice", "http://example.org/hasName", "HTTP://EXAMPLE.COM/TRIPLESMAP/ALICE"),
                        tuple("http://example.org/person/bob", "http://example.org/hasName", "HTTP://EXAMPLE.COM/TRIPLESMAP/BOB")
                );
    }

    @Test
    void constantIriInputValueFlowsWithoutAngleBrackets() throws Exception {
        MappingDocument doc = new RmlLoader(RESOURCES_DIR.resolve("mapping-constant-iri.ttl")).loadMappingDocument();
        List<RdfStatement> statements = new RmlProcessor().executeToStatements(doc).get(LogicalTarget.DEFAULT);

        assertThat(statements)
                .extracting(
                        stmt -> ((IRITerm) stmt.getSubject()).uri(),
                        stmt -> stmt.getPredicate().uri(),
                        stmt -> ((LiteralTerm) stmt.getObject()).value()
                )
                .containsExactly(
                        tuple("http://example.org/person/alice", "http://example.org/upper", "HTTP://EXAMPLE.ORG/ALICE")
                );
    }

    @Test
    void idlabFunctionWithIriTermInputReceivesBareIri() {
        Object result = new IdlabFunctions.IdlabToUpperCaseURLFunction()
                .apply(
                        Map.of("https://w3id.org/imec/idlab/function#_str", new IRITerm("http://example.org/alice")),
                        null,
                        null
                )
                .getFirst().defaultValue;

        assertThat(result).isEqualTo("HTTP://EXAMPLE.ORG/ALICE");
    }

    @Test
    void idlabConcatSequenceWithIriTermsReceivesBareIris() {
        RdfSeqTerm seq = new RdfSeqTerm(
                List.of(new IRITerm("http://example.org/a"), new IRITerm("http://example.org/b")),
                new BlankNodeTerm("b0"),
                true,
                Set.of(),
                null
        );

        Object result = new IdlabFunctions.IdlabConcatSequenceFunction()
                .apply(
                        Map.of(
                                "https://w3id.org/imec/idlab/function#_seq", seq,
                                "https://w3id.org/imec/idlab/function#_delimiter", new LiteralTerm(",")
                        ),
                        null,
                        null
                )
                .getFirst().defaultValue;

        assertThat(result).isEqualTo("http://example.org/a,http://example.org/b");
    }

    @Test
    void burpToSafeIriWithIriTermReceivesBareIri() {
        Object result = new BurpFunctions.ToSafeIRIFunction()
                .apply(
                        Map.of("http://users.ugent.be/~bjdmeest/function/grel.ttl#valueParam", new IRITerm("http://example.org/a b")),
                        null,
                        null
                )
                .getFirst().defaultValue;

        assertThat(result).isEqualTo("http%3A%2F%2Fexample.org%2Fa%20b");
    }
}
