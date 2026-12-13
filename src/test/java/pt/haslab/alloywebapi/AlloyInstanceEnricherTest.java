package pt.haslab.alloywebapi;

import static org.junit.jupiter.api.Assertions.*;

import java.io.StringReader;
import java.util.List;

import org.junit.jupiter.api.Test;

import edu.mit.csail.sdg.alloy4.Err;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;

class AlloyInstanceEnricherTest {
    private static final String BUILTINS = """
            {"name":"univ","parent":"null","atoms":[]},
            {"name":"Int","parent":"univ","atoms":["-1"]},
            {"name":"seq/Int","parent":"Int","atoms":["0"]},
            {"name":"String","parent":"univ","atoms":[]}
            """;

    @Test
    void restoresHierarchyBuiltinsAndEmptyDeclarationsWithoutChangingValues() throws Exception {
        String model = "sig Photo { date: set Day } sig Ad extends Photo {} sig Day {}";
        JsonObject state = state("""
                {"name":"Photo","parent":"univ","atoms":["Photo"]},
                {"name":"Ad","parent":"Photo","atoms":["Ad","Ad0"]},
                {"name":"Day","parent":"univ","atoms":["Day"]}
                """, "", """
                {"name":"date","atoms":[["Ad","Day"],["Ad0","Day"],["Photo","Day"]]}
                """);
        JsonObject saved = envelope(state);
        JsonObject result = AlloyInstanceEnricher.enrich(model, saved);
        assertEquals(saved, envelope(state)); // input immutable and not replaced
        assertEquals(-1, result.getInt("loop"));
        assertEquals(2, result.size());
        JsonObject output = result.getJsonArray("states").getJsonObject(0);
        assertEquals(jsonArray("[\"Photo\",\"Ad\",\"Ad0\"]"), named(output, "types", "this/Photo").getJsonArray("atoms"));
        assertEquals(jsonArray("[\"-1\",\"0\"]"), named(output, "types", "Int").getJsonArray("atoms"));
        assertEquals(6, named(output, "types", "univ").getJsonArray("atoms").size());
        assertEquals("this/Photo", named(output, "types", "this/Ad").getString("parent"));
        assertTrue(named(output, "types", "univ").isNull("parent"));
        JsonObject field = named(output, "rels", "date");
        assertEquals("this/Photo", field.getString("owner"));
        assertEquals(jsonArray("[[\"this/Photo\",\"this/Day\"]]"), field.getJsonArray("types"));
        assertEquals(state.getJsonArray("rels").getJsonObject(0).getJsonArray("atoms"), field.getJsonArray("atoms"));
        JsonObject empty = AlloyInstanceEnricher.enrich(model, envelope(state("""
                {"name":"Photo","parent":"univ","atoms":[]},
                {"name":"Ad","parent":"Photo","atoms":[]},
                {"name":"Day","parent":"univ","atoms":[]}
                """, "", "{\"name\":\"date\",\"atoms\":[]}"))).getJsonArray("states").getJsonObject(0);
        assertEquals(field.getJsonArray("types"), named(empty, "rels", "date").getJsonArray("types"));
        assertTrue(named(empty, "rels", "date").getJsonArray("atoms").isEmpty());
    }

    @Test
    void mergesAllUnionFieldVariantsIncludingEmptyOnes() throws Exception {
        String model = "sig A { r: set (B + C) } sig B, C {}";
        String types = """
                {"name":"A","parent":"univ","atoms":["a"]},
                {"name":"B","parent":"univ","atoms":["b"]},
                {"name":"C","parent":"univ","atoms":["c"]}
                """;
        for (String tuples : List.of("[]", "[[\"a\",\"b\"],[\"a\",\"c\"]]")) {
            JsonObject output = enrichedState(model, state(types, "",
                    "{\"name\":\"r\",\"atoms\":" + tuples + "},{\"name\":\"r\",\"atoms\":[]}"));
            assertEquals(1, output.getJsonArray("rels").size());
            JsonObject r = named(output, "rels", "r");
            assertEquals(2, r.getJsonArray("types").size());
            assertEquals(jsonArray(tuples), r.getJsonArray("atoms"));
        }
        rejects(model, state(types, "", "{\"name\":\"r\",\"atoms\":[]}"), "split relation variants");
        rejects(model, state(types, "", ""), "Missing relation");
        rejects(model, state(types, "", "{\"name\":\"r\",\"atoms\":[]},".repeat(2)
                + "{\"name\":\"r\",\"atoms\":[]}"), "split relation variants");
    }

    @Test
    void mergesSubsetVariantsAndChecksDeclaredSubsetParents() throws Exception {
        String types = """
                {"name":"A","parent":"univ","atoms":["a"]},
                {"name":"B","parent":"univ","atoms":["b"]}
                """;
        String sets = """
                {"name":"S","parent":"A","atoms":["a"]},
                {"name":"S","parent":"B","atoms":["b"]}
                """;
        JsonObject output = enrichedState("sig A, B {} sig S in A+B {}", state(types, sets, ""));
        assertEquals(1, output.getJsonArray("sets").size());
        assertEquals(jsonArray("[\"a\",\"b\"]"), named(output, "sets", "this/S").getJsonArray("atoms"));
        assertEquals(jsonArray("[\"this/A\",\"this/B\"]"), named(output, "sets", "this/S").getJsonArray("parents"));
        rejects("sig A, B {} sig S in A+B {}", state(types,
                "{\"name\":\"S\",\"parent\":\"A\",\"atoms\":[]}", ""), "Missing split subset");
        rejects("sig A, B {} sig S in A+B {}", state(types, sets.replace("[\"a\"]", "[\"b\"]"), ""), "membership mismatch");
        rejects("sig A, B {} sig S in A {} sig T in S {}", state(types,
                "{\"name\":\"S\",\"parent\":\"A\",\"atoms\":[]},"
                + "{\"name\":\"T\",\"parent\":\"A\",\"atoms\":[\"a\"]}", ""), "subset parent mismatch");
    }

    @Test
    void acceptsExactSignatureAliasesAndResolvesParentsByDeclarationIdentity() throws Exception {
        String model = "sig A {} sig B extends A {} sig LoggedIn in A+B {}";
        String types = """
                {"name":"this/A","parent":"univ","atoms":["a"]},
                {"name":"this/B","parent":"this/A","atoms":["b"]}
                """;
        // A+B folds to A because B extends A, so the subset has one variant.
        String shortSet = "{\"name\":\"LoggedIn\",\"parent\":\"A\",\"atoms\":[\"a\",\"b\"]}";
        String fullSet = "{\"name\":\"this/LoggedIn\",\"parent\":\"this/A\",\"atoms\":[\"a\",\"b\"]}";
        assertEquals(enrichedState(model, state(types, shortSet, "")), enrichedState(model, state(types, fullSet, "")));
        rejects(model, state(types, shortSet + "," + fullSet, ""), "Duplicate subset variant");
        rejects(model, state(types, fullSet.replace("this/LoggedIn", "other/LoggedIn"), ""), "Unknown set");
        rejects(model, state(types, fullSet.replace("this/A", "other/A"), ""), "Unknown/ambiguous split parent");
        rejects(model, state(types + ",{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[]}", fullSet, ""), "Duplicate signature");

        String unionModel = "sig A, B {} sig Root in A+B {}";
        JsonObject union = enrichedState(unionModel, state(types.replace("\"parent\":\"this/A\"", "\"parent\":\"univ\""),
                "{\"name\":\"this/Root\",\"parent\":\"this/A\",\"atoms\":[\"a\"]},"
                + "{\"name\":\"Root\",\"parent\":\"B\",\"atoms\":[\"b\"]}", ""));
        assertEquals(jsonArray("[\"a\",\"b\"]"), named(union, "sets", "this/Root").getJsonArray("atoms"));
    }

    @Test
    void preservesTemporalLoopsStatesAndParsedVarMetadata() throws Exception {
        String model = "var sig A { var r: set A }";
        JsonObject first = state("{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[\"Ad\"]}", "", "{\"name\":\"r\",\"atoms\":[]}");
        JsonObject second = state("{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[\"Ad0\"]}", "", "{\"name\":\"r\",\"atoms\":[[\"Ad0\",\"Ad0\"]]}");
        JsonArray trace = Json.createArrayBuilder().add(first).add(second).build();
        for (int loop : List.of(0, 1)) {
            JsonObject output = AlloyInstanceEnricher.enrich(model, Json.createObjectBuilder().add("instance", trace)
                    .add("static", false).add("loop", loop).build());
            assertEquals(loop, output.getInt("loop"));
            assertEquals(2, output.getJsonArray("states").size());
            JsonObject state = output.getJsonArray("states").getJsonObject(1);
            assertTrue(named(state, "types", "this/A").getBoolean("isVar"));
            assertTrue(named(state, "rels", "r").getBoolean("isVar"));
            assertEquals(second.getJsonArray("rels").getJsonObject(0).getJsonArray("atoms"), named(state, "rels", "r").getJsonArray("atoms"));
        }
        JsonObject singleTemporal = Json.createObjectBuilder().add("instance", Json.createArrayBuilder().add(first))
                .add("static", false).add("loop", 0).build();
        assertEquals(0, AlloyInstanceEnricher.enrich(model, singleTemporal).getInt("loop"));
        assertThrows(IllegalArgumentException.class, () -> AlloyInstanceEnricher.enrich(model,
                Json.createObjectBuilder(singleTemporal).remove("static").build()));
        for (int loop : List.of(-2, -1, 2)) assertThrows(IllegalArgumentException.class,
                () -> AlloyInstanceEnricher.enrich(model, Json.createObjectBuilder(singleTemporal).add("loop", loop).build()));
        assertThrows(IllegalArgumentException.class, () -> AlloyInstanceEnricher.enrich(model,
                Json.createObjectBuilder().add("instance", trace).add("static", true).add("loop", 0).build()));
    }

    @Test
    void resolvesDisjointFieldOwnersAndEmptyOverloads() throws Exception {
        String types = """
                {"name":"A","parent":"univ","atoms":[]},
                {"name":"B","parent":"univ","atoms":[]}
                """;
        JsonObject bothEmpty = enrichedState("sig A { r: set A } sig B { r: set B }", state(types, "",
                "{\"name\":\"r\",\"atoms\":[]},{\"name\":\"r\",\"atoms\":[]}"));
        assertEquals(2, bothEmpty.getJsonArray("rels").size());
        rejects("sig A { r: set A } sig B { r: set B }", state(types, "",
                "{\"name\":\"r\",\"atoms\":[]}"), "Ambiguous Analyzer");
        String populated = """
                {"name":"A","parent":"univ","atoms":["a"]},
                {"name":"B","parent":"univ","atoms":["b"]}
                """;
        JsonObject resolved = enrichedState("sig A { r: set A } sig B { r: set B }", state(populated, "",
                "{\"name\":\"r\",\"atoms\":[[\"a\",\"a\"]]},{\"name\":\"r\",\"atoms\":[[\"b\",\"b\"]]}"));
        assertEquals(2, resolved.getJsonArray("rels").size());
        assertEquals("this/A", resolved.getJsonArray("rels").getJsonObject(0).getString("owner"));
        assertEquals("this/B", resolved.getJsonArray("rels").getJsonObject(1).getString("owner"));
        JsonObject oneEmpty = enrichedState("sig A { r: set A } sig B { r: set B }", state(populated, "",
                "{\"name\":\"r\",\"atoms\":[[\"a\",\"a\"]]},{\"name\":\"r\",\"atoms\":[]}"));
        assertEquals("this/B", oneEmpty.getJsonArray("rels").getJsonObject(1).getString("owner"));
    }

    @Test
    void rejectsUnknownOrMissingDeclarationsAndWitnesses() {
        JsonObject base = state("{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[]}", "", "");
        rejects("sig A {}", state("{\"name\":\"Other\",\"parent\":\"univ\",\"atoms\":[]}", "", ""), "Unknown primitive");
        rejects("sig A {}", state("", "", ""), "Missing primitive");
        JsonObject withoutUndeclaredEmpty = assertDoesNotThrow(() -> enrichedState("sig A {}", state(
                "{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[]}", "",
                "{\"name\":\"obsoleteField\",\"atoms\":[]}")));
        assertTrue(withoutUndeclaredEmpty.getJsonArray("rels").isEmpty());
        rejects("sig A {}", state("{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[\"a\"]}", "",
                "{\"name\":\"obsoleteField\",\"atoms\":[[\"a\"]]}"), "Unknown relation");
        rejects("sig A {}", state("{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[]}", "{\"name\":\"$w\",\"parent\":\"A\",\"atoms\":[]}", ""), "Unknown set");
        rejects("sig A {}", Json.createObjectBuilder(base).add("skolems", Json.createArrayBuilder()
                .add(Json.createObjectBuilder().add("name", "$w"))).build(), "witness types");
        rejects("sig A {}", Json.createObjectBuilder(base).add("types", Json.createArrayBuilder()
                .add(Json.createObjectBuilder().add("name", "A").add("parent", "univ").add("atoms", Json.createArrayBuilder()))).build(), "Missing primitive");
    }

    @Test
    void recoversZeroArgumentFunctionResultsFromDeclaredTypes() throws Exception {
        String model = "sig A {} fun oneA: A { A } fun pair: A -> A { A -> A }";
        String types = "{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[\"A0\"]}";
        JsonObject output = enrichedState(model, state(types,
                "{\"name\":\"$oneA\",\"parent\":\"A\",\"atoms\":[\"A0\"]}",
                "{\"name\":\"$pair\",\"atoms\":[[\"A0\",\"A0\"]]}"));
        assertEquals(2, output.getJsonArray("skolems").size());
        assertEquals("$oneA", output.getJsonArray("skolems").getJsonObject(0).getString("name"));
        assertEquals(jsonArray("[[\"A0\"]]"), output.getJsonArray("skolems").getJsonObject(0).getJsonArray("atoms"));
        assertEquals(jsonArray("[[\"this/A\",\"this/A\"]]"), output.getJsonArray("skolems").getJsonObject(1).getJsonArray("types"));
        rejects(model, state(types,
                "{\"name\":\"$oneA\",\"parent\":\"A\",\"atoms\":[\"other\"]}",
                "{\"name\":\"$pair\",\"atoms\":[[\"A0\",\"A0\"]]}"), "membership mismatch");
    }

    @Test
    void recoversExistentialSkolemFromBoundVariableType() throws Exception {
        String model = "abstract sig Infrastructure {} sig Track extends Infrastructure {} "
                + "pred Hjallese { some trk1: Track | some trk1 } run Hjallese";
        String types = "{\"name\":\"Infrastructure\",\"parent\":\"univ\",\"atoms\":[]},"
                + "{\"name\":\"Track\",\"parent\":\"Infrastructure\",\"atoms\":[\"Track0\"]}";
        JsonObject output = enrichedState(model, state(types,
                "{\"name\":\"$Hjallese_trk1\",\"parent\":\"Infrastructure\",\"atoms\":[\"Track0\"]}", ""));
        JsonObject witness = output.getJsonArray("skolems").getJsonObject(0);
        assertEquals("$Hjallese_trk1", witness.getString("name"));
        assertEquals(jsonArray("[[\"this/Infrastructure\"]]"), witness.getJsonArray("types"));
        assertEquals(jsonArray("[[\"Track0\"]]"), witness.getJsonArray("atoms"));
        rejects(model, state(types, "{\"name\":\"$Hjallese_trk1\",\"parent\":\"Infrastructure\",\"atoms\":[\"wrong\"]}", ""),
                "membership mismatch");
    }

    @Test
    void recoversCheckSkolemFromUniversallyQuantifiedVariable() throws Exception {
        String model = "sig Node {} assert Two { all n: Node | some n } check Two";
        JsonObject output = enrichedState(model, state(
                "{\"name\":\"Node\",\"parent\":\"univ\",\"atoms\":[\"Node0\"]}",
                "{\"name\":\"$Two_n\",\"parent\":\"Node\",\"atoms\":[\"Node0\"]}", ""));
        assertEquals("$Two_n", output.getJsonArray("skolems").getJsonObject(0).getString("name"));
    }

    @Test
    void distinguishesSameNamedBindersBySavedParentAndAcceptsQuotedSkolemName() throws Exception {
        String model = "sig A {} sig B {} pred P { (some x: A | some x) and (some x: B | some x) } run P";
        String types = "{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[\"A0\"]},"
                + "{\"name\":\"B\",\"parent\":\"univ\",\"atoms\":[\"B0\"]}";
        JsonObject output = enrichedState(model, state(types,
                "{\"name\":\"$P_x'\",\"parent\":\"B\",\"atoms\":[\"B0\"]}", ""));
        JsonObject witness = output.getJsonArray("skolems").getJsonObject(0);
        assertEquals("$P_x'", witness.getString("name"));
        assertEquals(jsonArray("[[\"this/B\"]]"), witness.getJsonArray("types"));
        JsonObject twiceQuoted = enrichedState(model, state(types,
                "{\"name\":\"$P_x''\",\"parent\":\"B\",\"atoms\":[\"B0\"]}", ""));
        assertEquals("$P_x''", twiceQuoted.getJsonArray("skolems").getJsonObject(0).getString("name"));
    }

    @Test
    void rejectsTupleArityMembershipAndWrongOwnerWithoutNormalizingLabels() {
        String types = """
                {"name":"A","parent":"univ","atoms":["Ad"]},
                {"name":"B","parent":"univ","atoms":["b"]}
                """;
        for (String tuple : List.of("[\"Ad\"]", "[\"Ad\",\"b\",\"b\"]", "[\"b\",\"Ad\"]", "[\"Ad0\",\"b\"]"))
            rejects("sig A { r: set B } sig B {}", state(types, "", "{\"name\":\"r\",\"atoms\":[" + tuple + "]}"), "Tuple arity/membership");
        rejects("sig A, B {} sig S in A { r: set B }", state(types,
                "{\"name\":\"S\",\"parent\":\"A\",\"atoms\":[]}", "{\"name\":\"r\",\"atoms\":[[\"Ad\",\"b\"]]}"), "Tuple arity/membership");
        rejects("sig A, B {}", state(types.replace("[\"b\"]", "[\"Ad\"]"), "", ""), "multiple primitive");
        rejects("sig A, B {}", state(types.replace("\"parent\":\"univ\"", "\"parent\":\"B\""), "", ""), "Incorrect parent");
    }

    @Test
    void parsingTypechecksButDoesNotSolveFacts() throws Exception {
        JsonObject state = state("{\"name\":\"A\",\"parent\":\"univ\",\"atoms\":[\"a\"]}", "", "");
        assertNotNull(enrichedState("sig A {} fact { no A }", state));
        assertThrows(Err.class, () -> enrichedState("sig A { r: Missing }", state));
        assertThrows(Err.class, () -> enrichedState("not Alloy syntax", state));
    }

    @Test
    void acceptsNullRootParentAndNeverExpandsEmptyBuiltinDomains() throws Exception {
        JsonObject legacy = state("", "", "");
        JsonObject empty = Json.createReader(new StringReader(legacy.toString()
                .replace("\"parent\":\"null\"", "\"parent\":null")
                .replace("[\"-1\"]", "[]").replace("[\"0\"]", "[]"))).readObject();
        JsonObject output = enrichedState("pred p {}", empty);
        for (JsonValue value : output.getJsonArray("types")) assertTrue(value.asJsonObject().getJsonArray("atoms").isEmpty());
        assertEquals(4, output.getJsonArray("types").size());
    }

    private static JsonObject enrichedState(String model, JsonObject state) throws Err {
        return AlloyInstanceEnricher.enrich(model, envelope(state)).getJsonArray("states").getJsonObject(0);
    }

    private static void rejects(String model, JsonObject state, String message) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AlloyInstanceEnricher.enrich(model, envelope(state)));
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }

    private static JsonObject envelope(JsonObject state) {
        return Json.createObjectBuilder().add("instance", Json.createArrayBuilder().add(state))
                .add("static", true).add("loop", 0).add("theme", "ignored").build();
    }

    private static JsonObject state(String types, String sets, String rels) {
        return Json.createReader(new StringReader("{\"types\":[" + BUILTINS + (types.isBlank() ? "" : "," + types)
                + "],\"sets\":[" + sets + "],\"rels\":[" + rels + "]}")).readObject();
    }

    private static JsonArray jsonArray(String value) { return Json.createReader(new StringReader(value)).readArray(); }

    private static JsonObject named(JsonObject state, String collection, String name) {
        for (JsonValue value : state.getJsonArray(collection)) if (value.asJsonObject().getString("name").equals(name)) return value.asJsonObject();
        throw new AssertionError("Missing " + collection + ": " + name);
    }
}
