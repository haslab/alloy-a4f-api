package pt.haslab.alloywebapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.StringReader;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;

/** Optional read-only audit of private exports; no historical data is shipped. */
class SavedInstanceCorpusTest {
    private static final jakarta.json.JsonReaderFactory READERS = Json.createReaderFactory(Map.of());
    private static final jakarta.json.JsonBuilderFactory BUILDERS = Json.createBuilderFactory(Map.of());
    @Test
    void enrichesSavedCorpusWithoutChangingAtomsOrTuples() throws Exception {
        String modelsPath = System.getenv("ALLOY_SAVED_MODELS");
        String instancesPath = System.getenv("ALLOY_SAVED_INSTANCES");
        assumeTrue(modelsPath != null && instancesPath != null,
                "Set ALLOY_SAVED_MODELS and ALLOY_SAVED_INSTANCES to local JSON exports");

        List<JsonObject> instances = records(Path.of(instancesPath));
        String sinceYear = System.getenv("ALLOY_SAVED_SINCE_YEAR");
        if (sinceYear != null) {
            int minimumYear = Integer.parseInt(sinceYear);
            instances.removeIf(instance -> {
                var year = Pattern.compile("(?:19|20)\\d{2}").matcher(instance.get("time").toString());
                if (!year.find()) throw new IllegalArgumentException("Unrecognized saved timestamp");
                return Integer.parseInt(year.group()) < minimumYear;
            });
        }
        assertTrue(!instances.isEmpty(), "The audit corpus must not be empty");
        Set<JsonValue> modelIds = new HashSet<>();
        for (JsonObject instance : instances) modelIds.add(instance.get("model_id"));
        Map<JsonValue, JsonObject> models = new HashMap<>();
        readRecords(Path.of(modelsPath), model -> {
            if (modelIds.contains(model.get("_id"))) models.put(model.get("_id"), model);
        }, true);
        String outputDirectory = System.getenv("ALLOY_ENRICHED_OUTPUT");
        int index = 0;
        List<String> failures = new ArrayList<>();
        Map<String, Integer> rejectionCounts = new HashMap<>();
        Map<String, Integer> rejectionExamples = new HashMap<>();
        for (JsonObject instance : instances) {
            try {
                audit(instance, models, index, outputDirectory);
            } catch (edu.mit.csail.sdg.alloy4.Err e) {
                failures.add("Entry " + index + ": associated model cannot be parsed/type-checked");
                rejectionCounts.merge("invalid-model", 1, Integer::sum);
                rejectionExamples.putIfAbsent("invalid-model", index);
            } catch (IllegalArgumentException | AssertionError e) {
                String message = String.valueOf(e.getMessage());
                failures.add("Entry " + index + ": " + message.substring(0, Math.min(message.length(), 200)));
                String category = category(message);
                rejectionCounts.merge(category, 1, Integer::sum);
                rejectionExamples.putIfAbsent(category, index);
            }
            index++;
        }
        System.out.println("Saved-instance corpus: " + index + " examined, "
                + (index - failures.size()) + " enriched with atoms/tuples preserved; "
                + failures.size() + " rejected");
        System.out.println("Rejection summary: " + rejectionCounts);
        System.out.println("First failing entry indices: " + rejectionExamples);
        if (System.getenv("ALLOY_AUDIT_FAILURES") != null) failures.forEach(System.out::println);
        assertTrue(failures.isEmpty(), () -> "Unrecoverable corpus entries (first 20): "
                + failures.stream().limit(20).toList());
    }

    private static String category(String message) {
        for (String prefix : List.of("Unknown set or unrecoverable skolem/function",
                "Unknown relation or unrecoverable skolem/function",
                "Unknown primitive signature", "Ambiguous Analyzer declaration name",
                "Missing relation declaration(s)", "Missing split subset variant/declaration",
                "Incorrect parent", "Unknown/ambiguous split parent")) {
            if (message.startsWith(prefix)) return prefix;
        }
        return message.split(":", 2)[0];
    }

    private static void audit(JsonObject instance, Map<JsonValue, JsonObject> models,
            int index, String outputDirectory) throws Exception {
        JsonObject model = models.get(instance.get("model_id"));
        assertNotNull(model, "Associated model missing for corpus entry " + index);
        JsonObject saved = instance.getJsonObject("graph");
        JsonObject document = EnrichInstanceResource.enrichSaved(model.getString("code"), saved);
        JsonArray before = saved.containsKey("states")
                ? saved.getJsonArray("states") : saved.getJsonArray("instance");
        JsonArray after = document.getJsonArray("states");
        assertEquals(before.size(), after.size(), "State count changed at entry " + index);
        for (int state = 0; state < before.size(); state++) {
            assertEquals(atoms(before.getJsonObject(state)), atoms(after.getJsonObject(state)),
                    "Atom identifiers changed at entry " + index + ", state " + state);
            assertEquals(tuples(before.getJsonObject(state)), tuples(after.getJsonObject(state)),
                    "Field tuple contents changed at entry " + index + ", state " + state);
            assertEquals(unaryFunctionValues(before.getJsonObject(state), false),
                    unaryFunctionValues(after.getJsonObject(state), true),
                    "Unary function values changed at entry " + index + ", state " + state);
        }
        if (outputDirectory != null) {
            // Opt-in test artifacts only. No associated source or model/theme data.
            Files.writeString(Path.of(outputDirectory, "instance-" + index + ".json"), document.toString());
        }
    }

    private static List<JsonObject> records(Path path) throws Exception {
        List<JsonObject> records = new ArrayList<>();
        readRecords(path, records::add);
        return records;
    }

    private static void readRecords(Path path, Consumer<JsonObject> accept) throws Exception {
        readRecords(path, accept, false);
    }

    private static void readRecords(Path path, Consumer<JsonObject> accept, boolean modelExport) throws Exception {
        try (InputStream raw = Files.newInputStream(path);
                InputStream input = path.toString().endsWith(".gz") ? new GZIPInputStream(raw) : raw;
                BufferedReader lines = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            lines.mark(8192);
            int first;
            do { first = lines.read(); } while (first >= 0 && Character.isWhitespace(first));
            lines.reset();
            if (first == '[') {
                // JSON arrays are streamed too: the large model export is never retained.
                try (var parser = Json.createParser(lines)) {
                    while (parser.hasNext()) {
                        if (parser.next() == jakarta.json.stream.JsonParser.Event.START_OBJECT) {
                            accept.accept(parser.getObject());
                        }
                    }
                }
                return;
            }
            String line;
            while ((line = lines.readLine()) != null) {
                if (line.isBlank()) continue;
                if (modelExport) {
                    // Historical Mongo exports contain NaN in unrelated theme
                    // annotations. Read only identity and source, retaining the
                    // source string exactly; never repair or re-save the export.
                    var rawModel = new org.json.JSONObject(line);
                    JsonValue id;
                    try (var reader = READERS.createReader(new StringReader(
                            org.json.JSONObject.valueToString(rawModel.get("_id"))))) {
                        id = reader.readValue();
                    }
                    var model = BUILDERS.createObjectBuilder().add("_id", id);
                    if (rawModel.has("code")) model.add("code", rawModel.getString("code"));
                    accept.accept(model.build());
                    continue;
                }
                try (var reader = READERS.createReader(new StringReader(line))) {
                    accept.accept(reader.readObject());
                }
            }
        }
    }

    private static Set<String> atoms(JsonObject state) {
        Set<String> atoms = new HashSet<>();
        for (String kind : List.of("types", "sets")) {
            for (JsonValue declaration : state.getJsonArray(kind)) {
                for (JsonValue atom : declaration.asJsonObject().getJsonArray("atoms")) atoms.add(atom.toString());
            }
        }
        return atoms;
    }

    private static Map<String, Set<String>> tuples(JsonObject state) {
        Map<String, Set<String>> tuples = new HashMap<>();
        List<JsonValue> relations = new ArrayList<>(state.getJsonArray("rels"));
        if (state.containsKey("skolems")) for (JsonValue value : state.getJsonArray("skolems")) {
            if (value.asJsonObject().getJsonArray("types").getJsonArray(0).size() > 1) relations.add(value);
        }
        for (JsonValue value : relations) {
            JsonObject relation = value.asJsonObject();
            // A legacy relation absent from the model may be discarded only
            // when it has no tuples; this audit compares retained content.
            if (relation.getJsonArray("atoms").isEmpty()) continue;
            String name = relation.getString("name");
            Set<String> contents = tuples.computeIfAbsent(name, key -> new HashSet<>());
            for (JsonValue tuple : relation.getJsonArray("atoms")) contents.add(tuple.toString());
        }
        return tuples;
    }

    private static Map<String, Set<String>> unaryFunctionValues(JsonObject state, boolean canonical) {
        Map<String, Set<String>> values = new HashMap<>();
        JsonArray records = state.getJsonArray(canonical ? "skolems" : "sets");
        for (JsonValue value : records) {
            JsonObject record = value.asJsonObject();
            String name = record.getString("name");
            if (!name.startsWith("$") || (canonical && record.getJsonArray("types").getJsonArray(0).size() != 1)) continue;
            Set<String> atoms = values.computeIfAbsent(name, key -> new HashSet<>());
            for (JsonValue atom : record.getJsonArray("atoms"))
                atoms.add(canonical ? atom.asJsonArray().get(0).toString() : atom.toString());
        }
        return values;
    }
}
