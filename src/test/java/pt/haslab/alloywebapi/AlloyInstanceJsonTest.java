package pt.haslab.alloywebapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.alloy4.XMLNode;
import edu.mit.csail.sdg.ast.Module;
import edu.mit.csail.sdg.parser.CompUtil;
import edu.mit.csail.sdg.translator.A4Options;
import edu.mit.csail.sdg.translator.A4Solution;
import edu.mit.csail.sdg.translator.TranslateAlloyToKodkod;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;

class AlloyInstanceJsonTest {
    private static final String BOUNDS = " bitwidth='3' maxseq='2' mintrace='-1' maxtrace='-1' tracelength='1' looplength='1'";
    private static final String BUILTINS = """
            <sig ID='0' label='univ' builtin='yes'/>
            <sig ID='1' label='Int' parentID='0' builtin='yes'/>
            <sig ID='2' label='seq/Int' parentID='1' builtin='yes'/>
            <sig ID='3' label='String' parentID='0' builtin='yes'/>
            """;

    @Test
    void preservesDeclarationsOwnersAlternativesAndFullMembership() throws Exception {
        JsonObject result = parse(document("""
                <sig ID='4' label='m/A' parentID='0' abstract='yes' private='no'><atom label='A$0'/></sig>
                <sig ID='5' label='m/B' parentID='4' one='yes'><atom label='B$0'/></sig>
                <sig ID='6' label='m/X' exact='yes'><atom label='B$0'/><type ID='4'/><type ID='3'/></sig>
                <field ID='7' label='r' parentID='6' var='yes' meta='no'>
                  <types><type ID='4'/><type ID='1'/></types>
                  <types><type ID='3'/><type ID='1'/></types>
                </field>
                <field ID='8' label='r' parentID='5'><types><type ID='5'/><type ID='1'/></types></field>
                <skolem ID='9' label='$fun' private='yes'><tuple><atom label='B$0'/></tuple><types><type ID='4'/></types></skolem>
                """));
        JsonObject state = result.getJsonArray("states").getJsonObject(0);
        assertEquals(-1, result.getInt("loop"));
        JsonObject a = named(state, "types", "m/A");
        assertEquals(List.of("A$0", "B$0"), a.getJsonArray("atoms").getValuesAs(v -> v.toString().replace("\"", "")));
        assertTrue(a.getBoolean("isAbstract"));
        assertFalse(a.getBoolean("isPrivate"));
        assertEquals("univ", a.getString("parent"));
        assertFalse(a.containsKey("parents"));
        assertEquals(8, named(state, "types", "Int").getJsonArray("atoms").size());
        assertEquals(2, named(state, "types", "seq/Int").getJsonArray("atoms").size());
        assertEquals(10, named(state, "types", "univ").getJsonArray("atoms").size());
        assertEquals(2, named(state, "sets", "m/X").getJsonArray("parents").size());
        JsonObject field = state.getJsonArray("rels").getJsonObject(0);
        assertEquals("m/X", field.getString("owner"));
        assertEquals(2, field.getJsonArray("types").size());
        assertTrue(field.getJsonArray("atoms").isEmpty());
        assertTrue(field.getBoolean("isVar"));
        assertFalse(field.getBoolean("isMeta"));
        assertEquals(2, state.getJsonArray("rels").size());
        assertFalse(state.getJsonArray("skolems").getJsonObject(0).containsKey("owner"));
        assertEquals("$fun", state.getJsonArray("skolems").getJsonObject(0).getString("name"));
    }

    @Test
    void usesEmittedStateCountForLoopAndRetainsSources() throws Exception {
        String instance = "<instance" + BOUNDS.replace("maxtrace='-1'", "maxtrace='2'")
                .replace("looplength='1'", "looplength='2'") + " metamodel='no'>" + BUILTINS + "</instance>";
        JsonObject result = parse("<alloy builddate='today'>" + instance.repeat(4)
                + "<source filename='m.als' content='a &amp; b&#10;next'/></alloy>");
        assertEquals(2, result.getInt("loop"));
        assertEquals(1, result.getJsonObject("metadata").getInt("tracelength"));
        assertEquals("today", result.getJsonObject("metadata").getString("builddate"));
        assertFalse(result.getJsonObject("metadata").getBoolean("metamodel"));
        assertEquals("a & b\nnext", result.getJsonObject("metadata").getJsonObject("sources").getString("m.als"));
    }

    @Test
    void acceptsCapAndEmptyIntegerDomain() throws Exception {
        assertEquals(65536, named(parse(document("").replace("bitwidth='3'", "bitwidth='16'"))
                .getJsonArray("states").getJsonObject(0), "types", "Int").getJsonArray("atoms").size());
        assertTrue(named(parse(document("").replace("bitwidth='3'", "bitwidth='0'").replace("maxseq='2'", "maxseq='0'"))
                .getJsonArray("states").getJsonObject(0), "types", "Int").getJsonArray("atoms").isEmpty());
    }

    @Test
    void supportsExplicitIntegerLimitWithoutChangingTheDefault() throws Exception {
        XMLNode root = new XMLNode(new StringReader(document("")));
        assertThrows(IllegalArgumentException.class, () -> AlloyInstanceJson.fromXml(root, 7));
        assertThrows(IllegalArgumentException.class, () -> AlloyInstanceJson.fromXml(root, -1));
        assertEquals(AlloyInstanceJson.fromXml(root), AlloyInstanceJson.fromXml(root, Integer.MAX_VALUE));
        XMLNode wider = new XMLNode(new StringReader(document("").replace("bitwidth='3'", "bitwidth='17'")));
        assertThrows(IllegalArgumentException.class, () -> AlloyInstanceJson.fromXml(wider));
        assertEquals(131072, named(AlloyInstanceJson.fromXml(wider, 131072)
                .getJsonArray("states").getJsonObject(0), "types", "Int").getJsonArray("atoms").size());
    }

    @Test
    void importsNativeSolvedXmlIncludingEvaluatedFunction() throws Exception {
        Module module = CompUtil.parseEverything_fromString(A4Reporter.NOP,
                "one sig A { r: set A }\nfun value: set A { A }\nrun { some r } for 3");
        A4Solution solution = TranslateAlloyToKodkod.execute_command(A4Reporter.NOP,
                module.getAllReachableSigs(), module.getAllCommands().get(0), new A4Options());
        assertTrue(solution.satisfiable());
        StringWriter xml = new StringWriter();
        solution.writeXML(new PrintWriter(xml), module.getAllFunc(), Map.of("model.als", "source"));
        JsonObject state = parse(xml.toString()).getJsonArray("states").getJsonObject(0);
        assertEquals("this/A", state.getJsonArray("rels").getJsonObject(0).getString("owner"));
        assertFalse(state.getJsonArray("skolems").isEmpty());
        assertEquals(1, named(state, "types", "this/A").getJsonArray("atoms").size());
    }

    /** Optional external conformance corpus; no sibling checkout is required by default. */
    @Test
    void matchesExplicitlyConfiguredNativeFixturePairs() throws Exception {
        String directory = System.getenv("ALLOY_INSTANCE_XML_FIXTURES");
        Assumptions.assumeTrue(directory != null && !directory.isBlank(), "Set ALLOY_INSTANCE_XML_FIXTURES to fixtures/xml");
        Path root = Path.of(directory);
        List<Path> files;
        try (var paths = Files.list(root)) {
            files = paths.filter(p -> p.toString().endsWith(".xml")).sorted().toList();
        }
        assertFalse(files.isEmpty(), "Native conformance corpus must not be empty");
        try (var reader = Json.createReader(Files.newBufferedReader(root.resolve("manifest.json")))) {
            assertEquals(reader.readObject().getJsonArray("fixtures").size(), files.size(),
                    "Native fixture inventory must agree with its manifest");
        }
        for (Path file : files) {
            JsonObject actual = AlloyInstanceJson.fromXml(new XMLNode(file.toFile()));
            Path pair = root.resolve("json").resolve(file.getFileName().toString().replace(".xml", ".json"));
            try (var reader = Json.createReader(Files.newBufferedReader(pair))) {
                assertEquals(normalize(reader.readObject(), false), normalize(actual, false), file.toString());
            }
        }
    }

    // Preserve state order and columns inside tuples/alternatives; other arrays are sets.
    private static Object normalize(JsonValue value, boolean ordered) {
        if (value instanceof JsonObject object) {
            Map<String, Object> result = new TreeMap<>();
            object.forEach((key, child) -> result.put(key, normalize(child, key.equals("states"))));
            return result;
        }
        if (value instanceof JsonArray array) {
            List<Object> result = new ArrayList<>();
            for (JsonValue child : array) result.add(normalize(child, child instanceof JsonArray));
            if (!ordered) result.sort(Comparator.comparing(Object::toString));
            return result;
        }
        return value;
    }

    private static String document(String declarations) {
        return "<alloy><instance" + BOUNDS + ">" + BUILTINS + declarations + "</instance></alloy>";
    }

    private static JsonObject parse(String xml) throws Exception {
        return AlloyInstanceJson.fromXml(new XMLNode(new StringReader(xml)));
    }

    private static JsonObject named(JsonObject state, String collection, String name) {
        return state.getJsonArray(collection).getValuesAs(JsonObject.class).stream()
                .filter(record -> name.equals(record.getString("name"))).findFirst().orElseThrow();
    }
}
