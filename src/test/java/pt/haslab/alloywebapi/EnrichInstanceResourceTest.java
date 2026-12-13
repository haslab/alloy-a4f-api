package pt.haslab.alloywebapi;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.StringReader;

import org.junit.jupiter.api.Test;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.json.Json;
import jakarta.json.JsonObject;

@QuarkusTest
class EnrichInstanceResourceTest {
    private static final String SAVED = """
            {"static":true,"loop":0,"instance":[{
              "types":[{"name":"A","parent":"univ","atoms":["A0"]},
                       {"name":"Int","parent":"univ","atoms":[]},
                       {"name":"seq/Int","parent":"Int","atoms":[]},
                       {"name":"String","parent":"univ","atoms":[]},
                       {"name":"univ","parent":"null","atoms":[]}],
              "sets":[],"rels":[{"name":"r","atoms":[["A0","A0"]]}]
            }]}
            """;

    @Test
    void enrichesSavedTuplesWithoutExecutingUnsatisfiableModel() {
        // No instance can satisfy this fact. Successful enrichment therefore must
        // not depend on solving the model or checking its facts.
        String request = Json.createObjectBuilder()
                .add("model", "sig A { r: set A } fact { no A } run { some A }")
                .add("instance", read(SAVED)).build().toString();
        JsonObject result = read(given().contentType(ContentType.JSON).body(request)
                .when().post("/enrichInstance").then().statusCode(200)
                .contentType(ContentType.JSON).extract().asString());
        assertEquals(-1, result.getInt("loop"));
        JsonObject relation = result.getJsonArray("states").getJsonObject(0)
                .getJsonArray("rels").getJsonObject(0);
        assertEquals("this/A", relation.getString("owner"));
        assertEquals("this/A", relation.getJsonArray("types").getJsonArray(0).getString(1));
        assertEquals("A0", relation.getJsonArray("atoms").getJsonArray(0).getString(0));
    }

    @Test
    void rejectsMalformedRequestWithoutInternalServerError() {
        for (String request : new String[] { "", "null", "not json", "[]", "{}", "{\"model\":7,\"instance\":{}}" }) {
            given().contentType(ContentType.JSON).body(request)
                    .when().post("/enrichInstance").then().statusCode(400);
        }
    }

    @Test
    void reportsUnrecoverableRecordWithoutReturningPartialDocument() {
        String request = Json.createObjectBuilder().add("model", "sig B {}")
                .add("instance", read(SAVED)).build().toString();
        JsonObject result = read(given().contentType(ContentType.JSON).body(request)
                .when().post("/enrichInstance").then().statusCode(422).extract().asString());
        assertEquals("instance-enrichment-failed", result.getString("error"));
        assertEquals(false, result.containsKey("states"));
    }

    @Test
    void reportsInvalidAssociatedModel() {
        String request = Json.createObjectBuilder().add("model", "sig A {")
                .add("instance", read(SAVED)).build().toString();
        JsonObject result = read(given().contentType(ContentType.JSON).body(request)
                .when().post("/enrichInstance").then().statusCode(422).extract().asString());
        assertEquals("invalid-model", result.getString("error"));
    }

    @Test
    void acceptsHistoricalDisjointKeywordOnlyInEnrichment() {
        String oldSource = "sig A { r: set A } pred p { all disjoint x,y: A | x != y } "
                + "// disjoint\n/* disjoint */";
        assertThrows(edu.mit.csail.sdg.alloy4.Err.class,
                () -> AlloyInstanceEnricher.enrich(oldSource, read(SAVED)));
        String request = Json.createObjectBuilder().add("model", oldSource)
                .add("instance", read(SAVED)).build().toString();
        given().contentType(ContentType.JSON).body(request)
                .when().post("/enrichInstance").then().statusCode(200);
        assertEquals("all disj x, disjointed // disjoint\n/* disjoint */ \"disjoint\" this/disjoint",
                EnrichInstanceResource.normalizeLegacySyntax(
                        "all disjoint x, disjointed // disjoint\n/* disjoint */ \"disjoint\" this/disjoint"));
    }

    @Test
    void documentedEnrichmentExampleWorks() {
        JsonObject specification = read(given().accept(ContentType.JSON)
                .when().get("/q/openapi?format=json").then().statusCode(200).extract().asString());
        JsonObject example = specification.getJsonObject("paths").getJsonObject("/enrichInstance")
                .getJsonObject("post").getJsonObject("requestBody").getJsonObject("content")
                .getJsonObject("application/json").getJsonObject("example");
        given().contentType(ContentType.JSON).body(example.toString())
                .when().post("/enrichInstance").then().statusCode(200);
    }

    private static JsonObject read(String text) {
        try (var reader = Json.createReader(new StringReader(text))) {
            return reader.readObject();
        }
    }
}
