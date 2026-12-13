package pt.haslab.alloywebapi;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;

@QuarkusTest
class AlloyModelExamplesTest {

	@Test
	void validatesStaticModel() throws IOException {
		validate("static/valid.als", true);
	}

	@Test
	void validatesDynamicModel() throws IOException {
		validate("dynamic/valid.als", true);
	}

	@Test
	void rejectsSyntacticallyInvalidStaticModel() throws IOException {
		validate("static/invalid.als", false);
	}

	@Test
	void rejectsSyntacticallyInvalidDynamicModel() throws IOException {
		validate("dynamic/invalid.als", false);
	}

	@Test
	void enumerationReportsInvalidStaticModelAsAnErrorObject() throws IOException {
		enumerationError("static/invalid.als");
	}

	@Test
	void enumerationReportsInvalidDynamicModelAsAnErrorObject() throws IOException {
		enumerationError("dynamic/invalid.als");
	}

	@Test
	void openApiExamplesCreateAProjectableInstance() {
		JSONObject document = new JSONObject(given()
				.accept(ContentType.JSON)
				.when().get("/q/openapi?format=json")
				.then().statusCode(200).extract().asString());
		JSONObject paths = document.getJSONObject("paths");
		JSONObject instancesOperation = paths.getJSONObject("/getInstances").getJSONObject("post");
		JSONArray responseShapes = instancesOperation.getJSONObject("responses")
				.getJSONObject("200").getJSONObject("content").getJSONObject("text/json")
				.getJSONObject("schema").getJSONArray("oneOf");
		Assertions.assertEquals("array", responseShapes.getJSONObject(0).getString("type"));
		Assertions.assertEquals("#/components/schemas/AlloyError", responseShapes.getJSONObject(1).getString("$ref"));
		JSONObject request = instancesOperation.getJSONObject("requestBody")
				.getJSONObject("content").getJSONObject("application/json").getJSONObject("example");
		String sessionId = "openapi-" + UUID.randomUUID();
		request.put("sessionId", sessionId);
		try {
			given().contentType(ContentType.JSON).body(request.toString())
					.when().post("/getInstances")
					.then().statusCode(200).body("[0].unsat", is(false));
			JSONObject projection = paths.getJSONObject("/getProjection").getJSONObject("post")
					.getJSONObject("requestBody").getJSONObject("content")
					.getJSONObject("application/json").getJSONObject("example");
			projection.put("sessionId", sessionId);
			String projected = given().contentType(ContentType.JSON).body(projection.toString())
					.when().post("/getProjection")
					.then().statusCode(200).body("[0].types", notNullValue()).extract().asString();
			List<String> remainingTypes = JsonPath.from(projected).getList("[0].types.name");
			Assertions.assertFalse(remainingTypes.contains("A"), "The documented atom must actually project A");
		} finally {
			if (SolutionManager.alive(sessionId)) {
				SolutionManager.remove(sessionId);
			}
		}
	}

	private void enumerationError(String fixture) throws IOException {
		given().contentType(ContentType.JSON).body(jsonInstancesRequest(fixture, "invalid"))
				.when().post("/getInstances")
				.then().statusCode(200)
					.body("alloy_error", is(true))
					.body("msg", notNullValue())
					.body("line", notNullValue())
					.body("column", notNullValue());
	}

	@Test
	void enumeratesStaticModelInstances() throws IOException {
		enumerate("static/valid.als", "static");
	}

	@Test
	void enumeratesDynamicModelInstances() throws IOException {
		enumerate("dynamic/valid.als", "dynamic");
	}

	@Test
	void projectsAnInstanceFromAnExistingSolverSession() throws IOException {
		String sessionId = "projection-" + UUID.randomUUID();
		String model = "sig A { r: B -> C }\nsig B {}\nsig C {}\nrun { some A.r } for 2";

		String instances = given()
				.contentType(ContentType.JSON)
				.body(jsonInstancesRequestForModel(model, sessionId))
				.when().post("/getInstances")
				.then().statusCode(200)
					.body("[0].unsat", is(false))
					.extract().asString();
		Assertions.assertEquals(List.of("this/A", "this/B", "this/C"), relationTypes(instances,
				"[0].instance[0].rels", "r"));
		assertStateContract(new JSONArray(instances).getJSONObject(0).getJSONArray("instance").getJSONObject(0));
		List<Map<String, Object>> instanceTypes = JsonPath.from(instances)
				.getList("[0].instance[0].types");
		String focusedAtom = instanceTypes.stream()
				.filter(type -> "this/A".equals(type.get("name")))
				.map(type -> (List<String>) type.get("atoms"))
				.filter(atoms -> !atoms.isEmpty())
				.findFirst()
				.orElseThrow(() -> new AssertionError("Fixture produced no A atoms"))
				.get(0);

		String projected = given()
				.contentType(ContentType.JSON)
				.body("{\"sessionId\":\"" + sessionId
						+ "\",\"type\":[\"" + focusedAtom + "\"],\"index\":0}")
				.when().post("/getProjection")
				.then().statusCode(200)
					.body("[0].types", notNullValue())
					.extract().asString();
		Assertions.assertFalse(relationTypes(projected, "[0].rels", "r").isEmpty());
		assertProjectionStateContract(new JSONArray(projected).getJSONObject(0));
	}

	@Test
	void projectsParentTypeWhenFocusedAtomBelongsToSubtype() {
		String sessionId = "subtype-projection-" + UUID.randomUUID();
		String model = "sig Person {} sig Child extends Person {} run { some Child } for 2";
		String instances = given().contentType(ContentType.JSON)
				.body(jsonInstancesRequestForModel(model, sessionId))
				.when().post("/getInstances")
				.then().statusCode(200).body("[0].unsat", is(false))
				.extract().asString();
		List<Map<String, Object>> types = JsonPath.from(instances).getList("[0].instance[0].types");
		String childAtom = types.stream()
				.filter(type -> "this/Child".equals(type.get("name")))
				.map(type -> (List<String>) type.get("atoms"))
				.findFirst().orElseThrow().get(0);
		String projected = given().contentType(ContentType.JSON)
				.body(new JSONObject().put("sessionId", sessionId)
						.put("type", new JSONArray().put(childAtom)).put("index", 0).toString())
				.when().post("/getProjection")
				.then().statusCode(200).extract().asString();
		Assertions.assertFalse(JsonPath.from(projected).<String>getList("[0].types.name").contains("Person"));
	}

	@Test
	void serializesPrimitiveParentAndSubsetParents() {
		String sessionId = "parents-" + UUID.randomUUID();
		String model = "sig A {}\nsig B extends A {}\nsig C in A {}\nrun { some B and some C } for 3";
		try {
			String response = given().contentType(ContentType.JSON)
					.body(jsonInstancesRequestForModel(model, sessionId))
					.when().post("/getInstances")
					.then().statusCode(200).body("[0].unsat", is(false)).extract().asString();
			JSONObject state = new JSONArray(response).getJSONObject(0).getJSONArray("instance").getJSONObject(0);
			assertStateContract(state);
			Assertions.assertFalse(state.getJSONArray("sets").isEmpty(), "Fixture must exercise subset serialization");
			for (Object value : state.getJSONArray("types")) {
				JSONObject type = (JSONObject) value;
				if ("univ".equals(type.getString("name"))) {
					Assertions.assertTrue(type.isNull("parent"));
				} else if ("this/B".equals(type.getString("name"))) {
					Assertions.assertEquals("this/A", type.getString("parent"));
				} else if ("this/A".equals(type.getString("name"))) {
					Assertions.assertEquals("univ", type.getString("parent"));
				}
			}
		} finally {
			if (SolutionManager.alive(sessionId)) {
				SolutionManager.remove(sessionId);
			}
		}
	}

	@Test
	void keepsDistinctAtomsWhenSignatureNamesDifferByNumericSuffix() {
		String sessionId = "atom-names-" + UUID.randomUUID();
		String model = "one sig KleeneStar0 {}\nsig KleeneStar {}\nrun {#KleeneStar = 2} for 2";
		try {
			String response = given().contentType(ContentType.JSON)
					.body(jsonInstancesRequestForModel(model, sessionId))
					.when().post("/getInstances")
					.then().statusCode(200).body("[0].unsat", is(false)).extract().asString();
			JSONObject state = new JSONArray(response).getJSONObject(0).getJSONArray("instance").getJSONObject(0);
			java.util.Set<String> names = new java.util.HashSet<>();
			for (Object value : state.getJSONArray("types")) {
				JSONObject type = (JSONObject) value;
				if ("this/KleeneStar".equals(type.getString("name"))
						|| "this/KleeneStar0".equals(type.getString("name"))) {
					for (Object atom : type.getJSONArray("atoms"))
						Assertions.assertTrue(names.add((String) atom), "Duplicate atom name: " + atom);
				}
			}
			Assertions.assertEquals(3, names.size());
			Assertions.assertEquals(java.util.Set.of("KleeneStar$0", "KleeneStar$1", "KleeneStar0$0"), names);
		} finally {
			if (SolutionManager.alive(sessionId)) SolutionManager.remove(sessionId);
		}
	}

	private void assertStateContract(JSONObject state) {
		for (String collection : List.of("types", "sets")) {
			for (Object value : state.getJSONArray(collection)) {
				JSONObject signature = (JSONObject) value;
				if ("types".equals(collection)) {
					Assertions.assertFalse(signature.has("parents"));
					Assertions.assertTrue(signature.has("parent"));
					if (!signature.isNull("parent"))
						Assertions.assertInstanceOf(String.class, signature.get("parent"));
				} else {
					Assertions.assertFalse(signature.has("parent"));
					JSONArray parents = signature.getJSONArray("parents");
					for (Object parent : parents) {
						Assertions.assertInstanceOf(String.class, parent);
						Assertions.assertNotEquals("null", parent);
					}
				}
			}
		}
		for (Object value : state.getJSONArray("rels")) {
			JSONObject relation = (JSONObject) value;
			JSONArray types = relation.getJSONArray("types");
			Assertions.assertFalse(types.isEmpty());
			Assertions.assertFalse(relation.getString("owner").isEmpty());
			int arity = types.getJSONArray(0).length();
			for (Object alternative : types) {
				Assertions.assertEquals(arity, ((JSONArray) alternative).length());
			}
			for (Object tuple : relation.getJSONArray("atoms")) {
				Assertions.assertEquals(arity, ((JSONArray) tuple).length());
			}
		}
	}

	@Test
	void preservesNativeDeclarationsOwnersUnionTypingAndFullMembership() {
		String sessionId = "shared-format-" + UUID.randomUUID();
		String model = "enum Flag { On, Off }\n"
				+ "sig A {} sig B {} sig C {}\n"
				+ "sig X in A+B { r: set C }\n"
				+ "sig Z { r: set (A+B), s: C -> (A+B) }\n"
				+ "sig E = A+B {} sig N in Int {}\n"
				+ "fact { X=A+B N=0+1 X<:r=X->C Z<:r=Z->(A+B) s=Z->C->(A+B) }\n"
				+ "fun selected: set A { A }\n"
				+ "run {} for 3 but exactly 1 A, exactly 1 B, exactly 1 C, exactly 1 Z, 4 Int";
		try {
			String response = given().contentType(ContentType.JSON)
					.body(jsonInstancesRequestForModel(model, sessionId)).when().post("/getInstances")
					.then().statusCode(200).body("[0].unsat", is(false)).extract().asString();
			JSONObject answer = new JSONArray(response).getJSONObject(0);
			Assertions.assertEquals(-1, answer.getInt("loop"));
			JSONObject state = answer.getJSONArray("instance").getJSONObject(0);
			assertStateContract(state);
			JSONObject subset = named(state.getJSONArray("sets"), "this/X");
			Assertions.assertEquals(List.of("this/A", "this/B"), subset.getJSONArray("parents").toList());
			Assertions.assertEquals(2, subset.getJSONArray("atoms").length());
			Assertions.assertTrue(named(state.getJSONArray("sets"), "this/E").getBoolean("isExact"));
			Assertions.assertTrue(named(state.getJSONArray("types"), "this/Flag").getBoolean("isEnum"));
			Assertions.assertEquals(2, named(state.getJSONArray("types"), "this/Flag").getJSONArray("atoms").length());
			Assertions.assertEquals(16, named(state.getJSONArray("types"), "Int").getJSONArray("atoms").length());
			Assertions.assertEquals(List.of("0", "1"), named(state.getJSONArray("sets"), "this/N").getJSONArray("atoms").toList());
			int overloads = 0;
			for (Object value : state.getJSONArray("rels")) {
				JSONObject field = (JSONObject) value;
				if (field.getString("name").equals("r")) {
					overloads++;
					Assertions.assertTrue(List.of("this/X", "this/Z").contains(field.getString("owner")));
					Assertions.assertEquals(2, field.getJSONArray("types").length());
				}
			}
			Assertions.assertEquals(2, overloads);
			Assertions.assertFalse(state.getJSONArray("skolems").isEmpty());
		} finally {
			if (SolutionManager.alive(sessionId)) SolutionManager.remove(sessionId);
		}
	}

	@Test
	void retainsPastTimeFunctionUnrollingsRatherThanTruncatingTheTrace() {
		String sessionId = "past-functions-" + UUID.randomUUID();
		String model = "sig Node { var links: set Node }\n"
				+ "fact { no links always links' = Node -> Node - links }\n"
				+ "fun seen: set Node { { n: Node | once some n.links } }\n"
				+ "run {} for 2 but exactly 1 Node, 2..2 steps";
		try {
			String response = given().contentType(ContentType.JSON)
					.body(jsonInstancesRequestForModel(model, sessionId)).when().post("/getInstances")
					.then().statusCode(200).body("[0].unsat", is(false)).extract().asString();
			JSONObject answer = new JSONArray(response).getJSONObject(0);
			Assertions.assertEquals(4, answer.getJSONArray("instance").length());
			Assertions.assertEquals(2, answer.getInt("loop"));
			Assertions.assertEquals(2, answer.getJSONObject("metadata").getInt("tracelength"));
			for (Object state : answer.getJSONArray("instance")) assertStateContract((JSONObject) state);
		} finally {
			if (SolutionManager.alive(sessionId)) SolutionManager.remove(sessionId);
		}
	}

	private JSONObject named(JSONArray records, String name) {
		for (Object value : records) {
			JSONObject record = (JSONObject) value;
			if (record.getString("name").equals(name)) return record;
		}
		throw new AssertionError("Missing declaration " + name);
	}

	private void assertProjectionStateContract(JSONObject state) {
		// Native projected visualization relations no longer have declaration
		// owners. Keep this oracle separate from canonical source instances.
		for (Object value : state.getJSONArray("types")) {
			JSONObject type = (JSONObject) value;
			Assertions.assertTrue(type.has("parent"));
			Assertions.assertFalse(type.has("parents"));
		}
		for (Object value : state.getJSONArray("sets")) {
			JSONObject set = (JSONObject) value;
			Assertions.assertTrue(set.has("parent"));
			Assertions.assertFalse(set.has("parents"));
		}
		for (Object value : state.getJSONArray("rels")) {
			JSONObject relation = (JSONObject) value;
			for (Object tuple : relation.getJSONArray("atoms")) {
				Assertions.assertEquals(relation.getJSONArray("types").length(), ((JSONArray) tuple).length());
			}
		}
	}

	@SuppressWarnings("unchecked")
	private List<String> relationTypes(String response, String relationsPath, String relationName) {
		List<Map<String, Object>> relations = JsonPath.from(response).getList(relationsPath);
		return relations.stream()
				.filter(relation -> relationName.equals(relation.get("name")))
				.map(relation -> (List<?>) relation.get("types"))
				.map(types -> (List<String>) (types.isEmpty() || types.get(0) instanceof String ? types : types.get(0)))
				.findFirst()
				.orElseThrow(() -> new AssertionError("Missing relation " + relationName));
	}

	@Test
	void reportsStaticModelWarning() throws IOException {
		reportsWarning("static/warning.als");
	}

	@Test
	void reportsDynamicModelWarning() throws IOException {
		reportsWarning("dynamic/warning.als");
	}

	private void validate(String fixture, boolean expectedSuccess) throws IOException {
		String response = given()
				.contentType(ContentType.JSON)
				.body(jsonModel(fixture))
				.when().post("/validate")
				.then().statusCode(200)
					.body("success", equalTo(expectedSuccess))
					.extract().asString();

		if (!expectedSuccess) {
			JsonPath result = JsonPath.from(response);
			org.junit.jupiter.api.Assertions.assertNotNull(result.getString("errorMessage"));
			org.junit.jupiter.api.Assertions.assertNotNull(result.get("errorLocation.line"));
		}
	}

	private void enumerate(String fixture, String sessionPrefix) throws IOException {
		String response = given()
				.contentType(ContentType.JSON)
				.body(jsonInstancesRequest(fixture, sessionPrefix))
				.when().post("/getInstances")
				.then().statusCode(200)
					.body("[0].unsat", is(false))
					.body("[0].instance", notNullValue())
					.extract().asString();

		if ("static".equals(sessionPrefix)) {
			given().contentType(ContentType.JSON).body(response)
					.then().body("[0].static", is(true));
		} else {
			given().contentType(ContentType.JSON).body(response)
					.then().body("[0].static", is(false));
		}
		for (Object value : new JSONArray(response).getJSONObject(0).getJSONArray("instance")) {
			assertStateContract((JSONObject) value);
		}
	}

	private void reportsWarning(String fixture) throws IOException {
		given()
				.contentType(ContentType.JSON)
				.body(jsonInstancesRequest(fixture, "warning"))
				.when().post("/getInstances")
				.then().statusCode(200)
					.body("[0].warning_error", equalTo(true))
					.body("[0].msg", notNullValue());
	}

	private String jsonModel(String fixture) throws IOException {
		return "{\"model\":" + quote(readFixture(fixture)) + "}";
	}

	private String jsonInstancesRequest(String fixture, String prefix) throws IOException {
		return jsonInstancesRequestForModel(readFixture(fixture), prefix + "-" + UUID.randomUUID());
	}

	private String jsonInstancesRequestForModel(String model, String sessionId) {
		return "{\"model\":" + quote(model)
				+ ",\"numberOfInstances\":1,\"commandIndex\":0"
				+ ",\"sessionId\":" + quote(sessionId)
				+ ",\"parentId\":\"\"}";
	}

	private String readFixture(String fixture) throws IOException {
		String resource = "/models/" + fixture;
		try (InputStream stream = getClass().getResourceAsStream(resource)) {
			if (stream == null) {
				throw new IllegalArgumentException("Missing test model fixture: " + resource);
			}
			return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private String quote(String value) {
		return "\"" + value.replace("\\", "\\\\")
				.replace("\"", "\\\"")
				.replace("\n", "\\n")
				.replace("\r", "\\r") + "\"";
	}
}
