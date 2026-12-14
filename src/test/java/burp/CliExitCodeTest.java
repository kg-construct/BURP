package burp;

import burp.reporting.RmlError;
import burp.reporting.RmlExecutionReport;
import burp.vocabularies.RER;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class CliExitCodeTest {

    @Test
    void exitCodeIsZeroForEmptyReport() {
        RmlExecutionReport report = new RmlExecutionReport();
        assertThat(Main.exitCode(report)).isZero();
    }

    @Test
    void exitCodeIsZeroWhenReportHasOnlyInformation() {
        RmlExecutionReport report = new RmlExecutionReport();
        report.addLog(new RmlError("Loaded 37 functions.", null, RER.Information));

        assertThat(Main.exitCode(report)).isZero();
    }

    @Test
    void exitCodeIsZeroWhenReportHasOnlyWarnings() {
        RmlExecutionReport report = new RmlExecutionReport();
        report.addLog(new RmlError("Generic warning.", null, RER.Warning));
        report.addLog(new RmlError("Unused element.", null, RER.UnusedRmlElement));
        report.addLog(new RmlError("Datatype mismatch.", null, RER.OntologyDatatypeMismatch));
        report.addLog(new RmlError("Unknown param IRI.", null, RER.UnknownFunctionParameterIRI));

        assertThat(Main.exitCode(report)).isZero();
    }

    @Test
    void exitCodeIsZeroWhenReportHasInformationAndWarnings() {
        RmlExecutionReport report = new RmlExecutionReport();
        report.addLog(new RmlError("Loaded functions.", null, RER.Information));
        report.addLog(new RmlError("Unused element.", null, RER.UnusedRmlElement));

        assertThat(Main.exitCode(report)).isZero();
    }

    @Test
    void exitCodeIsNonZeroWhenReportHasErrors() {
        RmlExecutionReport report = new RmlExecutionReport();
        report.addLog(new RmlError("Invalid IRI.", null, RER.InvalidIRI));

        assertThat(Main.exitCode(report)).isNotZero();
    }

    @Test
    void exitCodeIsNonZeroWhenReportHasInfoWarningAndError() {
        RmlExecutionReport report = new RmlExecutionReport();
        report.addLog(new RmlError("Loaded functions.", null, RER.Information));
        report.addLog(new RmlError("Unused element.", null, RER.UnusedRmlElement));
        report.addLog(new RmlError("No triples map.", null, RER.NoTriplesMap));

        assertThat(Main.exitCode(report)).isNotZero();
    }

    @Test
    void validRmlCoreMappingExitsZeroOnRunAndValidate(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("data.csv"), "id,name\n1,Alice\n");
        Path mapping = tempDir.resolve("mapping.ttl");
        Files.writeString(mapping, """
                @prefix rml: <http://w3id.org/rml/> .
                @prefix foaf: <http://xmlns.com/foaf/0.1/> .

                <#TM>
                    rml:logicalSource [
                        rml:source [
                            a rml:RelativePathSource ;
                            rml:root rml:MappingDirectory ;
                            rml:path "data.csv"
                        ] ;
                        rml:referenceFormulation rml:CSV
                    ] ;
                    rml:subjectMap [
                        rml:template "http://example.com/person/{id}"
                    ] ;
                    rml:predicateObjectMap [
                        rml:predicate foaf:name ;
                        rml:objectMap [ rml:reference "name" ]
                    ] .
                """);
        Path output = tempDir.resolve("out.nq");

        int runExit = Main.doMain(new String[]{"-m", mapping.toString(), "-o", output.toString()}, tempDir);
        int validateExit = Main.doMain(new String[]{"-v", "-m", mapping.toString()}, tempDir);

        assertThat(runExit).isZero();
        assertThat(validateExit).isZero();
        assertThat(Files.readString(output)).contains("<http://example.com/person/1> <http://xmlns.com/foaf/0.1/name> \"Alice\" .");
    }

    @Test
    void validRmlFnmlMappingExitsZero(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("student.csv"), "Name\nVenus\n");
        Path mapping = tempDir.resolve("mapping.ttl");
        Files.writeString(mapping, """
                @prefix foaf: <http://xmlns.com/foaf/0.1/> .
                @prefix rml: <http://w3id.org/rml/> .
                @prefix idlab-fn: <https://w3id.org/imec/idlab/function#> .

                <#TM>
                    rml:logicalSource [
                        rml:source [
                            a rml:RelativePathSource ;
                            rml:root rml:MappingDirectory ;
                            rml:path "student.csv"
                        ] ;
                        rml:referenceFormulation rml:CSV
                    ] ;
                    rml:subjectMap [
                        rml:template "http://example.com/{Name}"
                    ] ;
                    rml:predicateObjectMap [
                        rml:predicate foaf:name ;
                        rml:objectMap [
                            rml:functionExecution <#Execution> ;
                            rml:return idlab-fn:_stringOut
                        ]
                    ] .

                <#Execution>
                    rml:function idlab-fn:alwaysReturnsABC .
                """);
        Path output = tempDir.resolve("out.nq");

        int exit = Main.doMain(new String[]{"-m", mapping.toString(), "-o", output.toString()}, tempDir);

        assertThat(exit).isZero();
        assertThat(Files.readString(output)).contains("<http://example.com/Venus> <http://xmlns.com/foaf/0.1/name> \"ABC\" .");
    }

    @Test
    void mappingWithNoTriplesMapExitsNonZero(@TempDir Path tempDir) throws Exception {
        Path mapping = tempDir.resolve("empty.ttl");
        Files.writeString(mapping, """
                @prefix ex: <http://example.com/> .
                ex:a ex:b ex:c .
                """);
        Path output = tempDir.resolve("out.nq");

        int exit = Main.doMain(new String[]{"-m", mapping.toString(), "-o", output.toString()}, tempDir);

        assertThat(exit).isNotZero();
    }

    @Test
    void invalidMappingExitsNonZeroOnRunAndValidate(@TempDir Path tempDir) throws Exception {
        Path mapping = tempDir.resolve("invalid.ttl");
        Files.writeString(mapping, """
                @prefix rml: <http://w3id.org/rml/> .
                <#TM> rml:logicalSource [ rml:referenceFormulation rml:CSV ] .
                """);
        Path output = tempDir.resolve("out.nq");

        int runExit = Main.doMain(new String[]{"-m", mapping.toString(), "-o", output.toString()}, tempDir);
        int validateExit = Main.doMain(new String[]{"-v", "-m", mapping.toString()}, tempDir);

        assertThat(runExit).isNotZero();
        assertThat(validateExit).isNotZero();
    }

    @Test
    void cliFlagsReturnExpectedExitCodes(@TempDir Path tempDir) {
        assertThat(Main.doMain(new String[]{"--help"}, tempDir)).isZero();
        assertThat(Main.doMain(new String[]{}, tempDir)).isNotZero();
        assertThat(Main.doMain(new String[]{"--unknown-flag"}, tempDir)).isNotZero();
    }
}
