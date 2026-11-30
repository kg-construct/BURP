package burp;

import burp.model.LogicalTarget;
import burp.model.TriplesMap;
import burp.parse.RmlLoader;
import burp.parse.ValidationMode;
import burp.vocabularies.RML;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RML-IO gives the compression and the encoding of a target to the target (rml:Target), as the
 * test cases RMLTTC0005b and RMLTTC0006b-e do since kg-construct/rml-io 0cb26a2. In strict mode
 * they are read on the target only; in lenient mode on the target, else on the logical target.
 */
public class TargetCompressionTest {

    private static String mapping(String onTarget, String onLogicalTarget) {
        return String.join("\n",
                "@prefix rml: <http://w3id.org/rml/> .",
                "@prefix formats: <http://www.w3.org/ns/formats/> .",
                "<http://example.com/base/TM> a rml:TriplesMap ;",
                "  rml:logicalSource [ rml:source [ a rml:RelativePathSource ; rml:root rml:MappingDirectory ; rml:path \"people.csv\" ] ;",
                "      rml:referenceFormulation rml:CSV ] ;",
                "  rml:subjectMap [ rml:template \"http://example.org/{id}\" ; rml:logicalTarget <http://example.com/base/Dump> ] ;",
                "  rml:predicateObjectMap [ rml:predicate <http://xmlns.com/foaf/0.1/name> ; rml:objectMap [ rml:reference \"name\" ] ] .",
                "<http://example.com/base/Dump> a rml:LogicalTarget ;",
                "  rml:target [ a rml:Target, rml:FilePath ; rml:root rml:CurrentWorkingDirectory ; rml:path \"./dump1.nq.gz\" " + onTarget + " ] ;",
                "  rml:serialization formats:N-Quads " + onLogicalTarget + " .");
    }

    private static LogicalTarget load(String mapping, ValidationMode mode) {
        List<TriplesMap> tms = new RmlLoader(mapping).withValidationMode(mode).loadMapping();
        return tms.getFirst().subjectMap.getLogicalTargets().iterator().next();
    }

    @Test
    public void testCompressionOnTarget() throws Exception {
        Path dir = Files.createTempDirectory("burp-target");
        Files.writeString(dir.resolve("people.csv"), "id,name\n0,Monica\n", StandardCharsets.UTF_8);
        Path mapping = dir.resolve("mapping.ttl");
        Files.writeString(mapping, mapping("; rml:compression rml:gzip", ""), StandardCharsets.UTF_8);
        Path output = dir.resolve("default.nq");
        Main.doMain(new String[]{"-m", mapping.toString(), "-o", output.toString()}, dir);
        try (InputStream in = new GZIPInputStream(Files.newInputStream(dir.resolve("dump1.nq.gz")))) {
            String nquads = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(nquads.contains("\"Monica\""), nquads);
        }
    }

    @Test
    public void testStrictReadsTheTargetOnly() {
        String m = mapping("; rml:compression rml:gzip", "; rml:encoding rml:UTF-16");
        LogicalTarget strict = load(m, ValidationMode.STRICT);
        assertEquals(RML.gzip.getURI(), strict.compression.getURI());
        assertNull(strict.encoding);
        LogicalTarget lenient = load(m, ValidationMode.LENIENT);
        assertEquals(RML.gzip.getURI(), lenient.compression.getURI());
        assertEquals("http://w3id.org/rml/UTF-16", lenient.encoding.getURI());
    }

    @Test
    public void testTargetFirstInLenientMode() {
        LogicalTarget lt = load(mapping("; rml:compression rml:gzip", "; rml:compression rml:zip"), ValidationMode.LENIENT);
        assertEquals(RML.gzip.getURI(), lt.compression.getURI());
    }
}
