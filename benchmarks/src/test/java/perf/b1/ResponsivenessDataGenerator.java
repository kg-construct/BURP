package perf.b1;

import org.jspecify.annotations.NullMarked;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

/// Generates parameterized JSON datasets and RML mappings for B1 responsiveness
/// and B3 slicing/lineage benchmarks.
@NullMarked
public final class ResponsivenessDataGenerator {

    private static final String[] SPORTS = {
            "Football", "Basketball", "Tennis", "Swimming", "Athletics",
            "Volleyball", "Rugby", "Badminton", "Cricket", "Handball",
            "Cycling", "Rowing", "Fencing", "Archery", "Gymnastics",
            "Judo", "Karate", "Taekwondo", "Boxing", "Wrestling",
            "Hockey", "Ice Hockey", "Baseball", "Softball", "Golf",
            "Table Tennis", "Squash", "Climbing", "Sailing", "Kayaking",
            "Triathlon", "Skiing", "Snowboarding", "Skating", "Equestrian",
            "Water Polo", "Lacrosse", "Polo", "Surfing", "Skateboarding"
    };

    private ResponsivenessDataGenerator() {}

    public static int expectedFirstIterationTriples(int numTriplesMaps, int joinFanOut) {
        int joinTriples = numTriplesMaps >= 2 ? joinFanOut : 0;
        int extraTmTriples = Math.max(0, numTriplesMaps - 2);
        return 1 + joinTriples + extraTmTriples;
    }

    public static void generateDataset(Path dir, int rows, int numTriplesMaps, int joinFanOut) throws IOException {
        if (rows < 1) {
            throw new IllegalArgumentException("rows must be >= 1");
        }
        if (numTriplesMaps < 1) {
            throw new IllegalArgumentException("numTriplesMaps must be >= 1");
        }
        if (joinFanOut < 1) {
            throw new IllegalArgumentException("joinFanOut must be >= 1");
        }

        Files.createDirectories(dir);

        int numGroups = Math.max(10, rows / 10);

        // students.json
        Path studentsFile = dir.resolve("students.json");
        try (BufferedWriter writer = Files.newBufferedWriter(studentsFile, CREATE, TRUNCATE_EXISTING, WRITE)) {
            writer.write("{\n  \"students\": [\n");
            for (int i = 1; i <= rows; i++) {
                int groupId = ((i - 1) % numGroups) + 1;
                writer.write(String.format(
                        "    { \"ID\": \"%d\", \"Name\": \"Student %d\", \"SportGroup\": \"%d\", \"AltSportGroup\": \"alt_%d\" }%s%n",
                        i, i, groupId, groupId, (i == rows ? "" : ",")
                ));
            }
            writer.write("  ]\n}\n");
        }

        // sports.json: joinFanOut sports per GroupID
        Path sportsFile = dir.resolve("sports.json");
        int totalSports = numGroups * joinFanOut;
        try (BufferedWriter writer = Files.newBufferedWriter(sportsFile, CREATE, TRUNCATE_EXISTING, WRITE)) {
            writer.write("{\n  \"sports\": [\n");
            int idx = 0;
            for (int g = 1; g <= numGroups; g++) {
                for (int f = 1; f <= joinFanOut; f++) {
                    idx++;
                    String sportName = SPORTS[(idx - 1) % SPORTS.length] + " " + g + "-" + f;
                    writer.write(String.format(
                            "    { \"ID\": \"%d\", \"GroupID\": \"%d\", \"AltGroupID\": \"alt_%d\", \"Name\": \"%s\" }%s%n",
                            idx, g, g, sportName, (idx == totalSports ? "" : ",")
                    ));
                }
            }
            writer.write("  ]\n}\n");
        }

        Files.writeString(dir.resolve("mapping_base.ttl"), buildMapping(numTriplesMaps, EditKind.BASE));
        Files.writeString(dir.resolve("mapping_edited.ttl"), buildMapping(numTriplesMaps, EditKind.LEAF_POM));
        Files.writeString(dir.resolve("mapping_edited_parent_subject.ttl"), buildMapping(numTriplesMaps, EditKind.PARENT_SUBJECT));
        Files.writeString(dir.resolve("mapping_edited_join.ttl"), buildMapping(numTriplesMaps, EditKind.JOIN_KEY));
    }

    private enum EditKind {
        BASE, LEAF_POM, PARENT_SUBJECT, JOIN_KEY
    }

    public static void main(String[] args) throws IOException {
        Path dir = args.length > 0 ? Path.of(args[0]) : Path.of("target/perf-work/generated");
        int rows = args.length > 1 ? Integer.parseInt(args[1]) : 100_000;
        int numTriplesMaps = args.length > 2 ? Integer.parseInt(args[2]) : 2;
        int joinFanOut = args.length > 3 ? Integer.parseInt(args[3]) : 1;
        generateDataset(dir, rows, numTriplesMaps, joinFanOut);
        System.out.printf("Generated dataset in %s (rows=%d, tms=%d, fanOut=%d)%n", dir, rows, numTriplesMaps, joinFanOut);
    }

    private static String buildMapping(int numTriplesMaps, EditKind editKind) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                @prefix foaf: <http://xmlns.com/foaf/0.1/> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
                @prefix rml: <http://w3id.org/rml/> .
                @prefix ex: <http://example.com/> .

                """);

        String namePredicate = editKind == EditKind.LEAF_POM ? "rdfs:label" : "foaf:name";
        String nameTemplate = editKind == EditKind.LEAF_POM ? "Edited: {$.Name}" : "{$.Name}";
        String childJoinRef = editKind == EditKind.JOIN_KEY ? "$.AltSportGroup" : "$.SportGroup";
        String parentJoinRef = editKind == EditKind.JOIN_KEY ? "$.AltGroupID" : "$.GroupID";
        String parentSubjectTpl = editKind == EditKind.PARENT_SUBJECT
                ? "http://example.com/activity/{$.ID}"
                : "http://example.com/sport/{$.ID}";

        sb.append(String.format("""
                ex:StudentMapping a rml:TriplesMap ;
                  rml:logicalSource [
                    a rml:LogicalSource ;
                    rml:iterator "$.students[*]" ;
                    rml:referenceFormulation rml:JSONPath ;
                    rml:source [
                      a rml:RelativePathSource ;
                      rml:root rml:MappingDirectory ;
                      rml:path "students.json"
                    ]
                  ] ;
                  rml:subjectMap [
                    rml:template "http://example.com/student/{$.ID}"
                  ] ;
                  rml:predicateObjectMap [
                    rml:predicate %s ;
                    rml:objectMap [ rml:template "%s" ; rml:termType rml:Literal ]
                  ]""", namePredicate, nameTemplate));

        if (numTriplesMaps >= 2) {
            sb.append(String.format("""
                     ;
                      rml:predicateObjectMap [
                        rml:predicate ex:practises ;
                        rml:objectMap [
                          a rml:RefObjectMap ;
                          rml:parentTriplesMap ex:SportMapping ;
                          rml:joinCondition [
                            rml:child "%s" ;
                            rml:parent "%s"
                          ]
                        ]
                      ] .

                    ex:SportMapping a rml:TriplesMap ;
                      rml:logicalSource [
                        a rml:LogicalSource ;
                        rml:iterator "$.sports[*]" ;
                        rml:referenceFormulation rml:JSONPath ;
                        rml:source [
                          a rml:RelativePathSource ;
                          rml:root rml:MappingDirectory ;
                          rml:path "sports.json"
                        ]
                      ] ;
                      rml:subjectMap [
                        rml:template "%s"
                      ] ;
                      rml:predicateObjectMap [
                        rml:predicate rdfs:label ;
                        rml:objectMap [ rml:reference "$.Name" ]
                      ] .
                    """, childJoinRef, parentJoinRef, parentSubjectTpl));
        } else {
            sb.append(" .\n");
        }

        for (int tm = 3; tm <= numTriplesMaps; tm++) {
            sb.append(String.format("""

                    ex:Attr%dMapping a rml:TriplesMap ;
                      rml:logicalSource [
                        a rml:LogicalSource ;
                        rml:iterator "$.students[*]" ;
                        rml:referenceFormulation rml:JSONPath ;
                        rml:source [
                          a rml:RelativePathSource ;
                          rml:root rml:MappingDirectory ;
                          rml:path "students.json"
                        ]
                      ] ;
                      rml:subjectMap [
                        rml:template "http://example.com/student/{$.ID}"
                      ] ;
                      rml:predicateObjectMap [
                        rml:predicate ex:attr%d ;
                        rml:objectMap [ rml:template "val-%d-{$.ID}" ; rml:termType rml:Literal ]
                      ] .
                    """, tm, tm, tm));
        }

        return sb.toString();
    }
}
