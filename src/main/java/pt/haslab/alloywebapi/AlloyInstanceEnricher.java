package pt.haslab.alloywebapi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import edu.mit.csail.sdg.alloy4.A4Reporter;
import edu.mit.csail.sdg.alloy4.Err;
import edu.mit.csail.sdg.alloy4.Util;
import edu.mit.csail.sdg.ast.Sig;
import edu.mit.csail.sdg.ast.Sig.Field;
import edu.mit.csail.sdg.ast.Sig.PrimSig;
import edu.mit.csail.sdg.ast.Sig.SubsetSig;
import edu.mit.csail.sdg.parser.CompModule;
import edu.mit.csail.sdg.parser.CompUtil;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;

/**
 * Restores declaration typing in saved visualization records without solving.
 * Input uses the historical {@code instance} array; output uses the shared
 * format's {@code states} array. Atom labels and tuples are preserved.
 */
public final class AlloyInstanceEnricher {
    private AlloyInstanceEnricher() { }

    public static JsonObject enrich(String model, JsonObject saved) throws Err {
        if (model == null || saved == null) throw bad("Model and saved document are required");
        JsonArray states = array(saved, "instance");
        if (states.isEmpty()) throw bad("Trace must contain a state");
        int loop;
        try { loop = saved.getJsonNumber("loop").intValueExact(); }
        catch (RuntimeException e) { throw bad("Expected integer loop"); }
        boolean isStatic = false;
        if (saved.containsKey("static")) {
            JsonValue flag = saved.get("static");
            if (flag != JsonValue.TRUE && flag != JsonValue.FALSE) throw bad("Expected boolean static flag");
            isStatic = flag == JsonValue.TRUE;
        } else if (states.size() == 1 && loop == 0) {
            throw bad("Ambiguous single state loop 0: explicit static flag required");
        }
        if (isStatic) {
            if (states.size() != 1 || (loop != 0 && loop != -1)) throw bad("Invalid static trace");
            loop = -1;
        } else if (loop < -1 || loop >= states.size() || (loop == -1 && states.size() != 1)
                || (saved.containsKey("static") && loop == -1)) {
            throw bad("Invalid temporal loop");
        }
        Schema schema = new Schema(CompUtil.parseEverything_fromString(A4Reporter.NOP, model));
        JsonArrayBuilder result = Json.createArrayBuilder();
        for (JsonValue state : states) result.add(schema.state(object(state, "state")));
        return Json.createObjectBuilder().add("states", result).add("loop", loop).build();
    }

    /** Parsed declarations and the aliases used by saved visualization records. */
    private static final class Schema {
        final Set<Sig> sigs = new LinkedHashSet<>(List.of(Sig.UNIV, Sig.SIGINT, Sig.SEQIDX, Sig.STRING));
        final Map<String, Sig> primitiveNames = new LinkedHashMap<>();
        final Map<String, Sig> subsetNames = new LinkedHashMap<>();
        final Map<String, List<Field>> fields = new LinkedHashMap<>();
        final List<Field> allFields = new ArrayList<>();
        final LegacyWitnessRecovery witnesses;
        final Map<Sig, List<List<PrimSig>>> subsets = new LinkedHashMap<>();

        Schema(CompModule module) throws Err {
            for (Sig sig : module.getAllReachableSigs()) if (sig != Sig.NONE) sigs.add(sig);
            for (Sig sig : sigs) {
                if (sig instanceof PrimSig) {
                    unique(primitiveNames, Util.tailThis(sig.label), sig);
                    unique(primitiveNames, sig.label, sig);
                } else {
                    unique(subsetNames, safeTail(sig.label), sig);
                    unique(subsetNames, sig.label, sig);
                    subsets.put(sig, sig.type().fold());
                }
                for (Field field : sig.getFields()) {
                    fields.computeIfAbsent(safeTail(field.label), key -> new ArrayList<>()).add(field);
                    allFields.add(field);
                }
            }
            witnesses = new LegacyWitnessRecovery(module, fields.keySet(), subsetNames.keySet(), primitiveNames);
        }

        JsonObject state(JsonObject state) {
            if (state.containsKey("skolems") && !array(state, "skolems").isEmpty())
                throw bad("Skolem/function witness types cannot be recovered from saved values");
            Map<Sig, Set<String>> members = new LinkedHashMap<>();
            Set<String> directAtoms = new LinkedHashSet<>();
            for (JsonValue value : array(state, "types")) {
                JsonObject record = object(value, "declaration");
                Sig sig = primitiveNames.get(string(record, "name"));
                if (sig == null) throw bad("Unknown primitive signature " + string(record, "name"));
                if (members.containsKey(sig)) throw bad("Duplicate signature " + sig.label);
                PrimSig primitive = (PrimSig) sig;
                String parent = parent(record);
                Sig resolvedParent = parent == null ? null : primitiveNames.get(parent);
                if ((parent != null && resolvedParent == null) || resolvedParent != primitive.parent)
                    throw bad("Incorrect parent for " + sig.label + ": " + parent);
                Set<String> atoms = atoms(record);
                if (sig == Sig.UNIV && !atoms.isEmpty()) throw bad("Legacy univ must have empty direct membership");
                for (String atom : atoms) if (!directAtoms.add(atom))
                    throw bad("Atom has multiple primitive direct types: " + atom);
                members.put(sig, atoms);
            }
            for (Sig sig : sigs) if (sig instanceof PrimSig && !members.containsKey(sig))
                throw bad("Missing primitive signature " + sig.label);
            // Legacy records contain exclusive membership; propagate only explicit atoms.
            for (Sig sig : sigs) if (sig instanceof PrimSig) {
                for (PrimSig p = ((PrimSig) sig).parent; p != null; p = p.parent)
                    members.get(p).addAll(members.get(sig));
            }
            // Legacy subsets are split into one record per primitive parent.
            Map<Sig, Set<Sig>> seenVariants = new LinkedHashMap<>();
            JsonArrayBuilder skolems = Json.createArrayBuilder();
            Set<String> seenWitnesses = new LinkedHashSet<>();
            for (JsonValue value : array(state, "sets")) {
                JsonObject record = object(value, "declaration");
                Sig sig = subsetNames.get(string(record, "name"));
                if (sig == null) {
                    JsonObject witness = witnesses.recover(record, members, true, seenWitnesses);
                    if (witness == null)
                        throw bad("Unknown set or unrecoverable skolem/function " + string(record, "name"));
                    skolems.add(witness);
                    continue;
                }
                String parent = parent(record);
                Sig resolvedParent = parent == null ? null : primitiveNames.get(parent);
                if (resolvedParent == null || !subsets.get(sig).contains(List.of(resolvedParent)))
                    throw bad("Unknown/ambiguous split parent for " + sig.label + ": " + parent);
                if (!seenVariants.computeIfAbsent(sig, k -> new LinkedHashSet<>()).add(resolvedParent))
                    throw bad("Duplicate subset variant " + sig.label + ": " + parent);
                Set<String> atoms = atoms(record);
                if (!members.get(resolvedParent).containsAll(atoms)) throw bad("Subset membership mismatch for " + sig.label);
                members.computeIfAbsent(sig, k -> new LinkedHashSet<>()).addAll(atoms);
            }
            for (Sig sig : subsets.keySet()) {
                if (seenVariants.getOrDefault(sig, Set.of()).size() != subsets.get(sig).size())
                    throw bad("Missing split subset variant/declaration " + sig.label);
            }
            // Folded primitive types alone do not establish subset parentage.
            for (Sig sig : subsets.keySet()) {
                Set<String> allowed = new LinkedHashSet<>();
                for (Sig p : ((SubsetSig) sig).parents) allowed.addAll(members.get(p));
                if (!allowed.containsAll(members.get(sig))) throw bad("Declared subset parent mismatch for " + sig.label);
            }
            JsonArrayBuilder rels = Json.createArrayBuilder();
            Map<Field, List<JsonObject>> fieldRecords = new LinkedHashMap<>();
            Map<String, List<JsonObject>> emptyOverloads = new LinkedHashMap<>();
            for (JsonValue value : array(state, "rels")) {
                JsonObject record = object(value, "declaration");
                List<Field> candidates = fields.get(string(record, "name"));
                if (candidates == null) {
                    JsonObject witness = witnesses.recover(record, members, false, seenWitnesses);
                    if (witness != null) {
                        skolems.add(witness);
                        continue;
                    }
                    // An empty unknown relation has no tuples or declaration to type.
                    if (array(record, "atoms").isEmpty()) continue;
                    throw bad("Unknown relation or unrecoverable skolem/function " + string(record, "name"));
                }
                if (candidates.size() > 1 && array(record, "atoms").isEmpty()) {
                    emptyOverloads.computeIfAbsent(string(record, "name"), key -> new ArrayList<>()).add(record);
                    continue;
                }
                Field field = candidates.size() == 1 ? candidates.get(0) : ownerFromTuples(record, candidates, members);
                fieldRecords.computeIfAbsent(field, k -> new ArrayList<>()).add(record);
            }
            assignEmptyOverloads(fieldRecords, emptyOverloads);
            if (fieldRecords.size() != allFields.size()) throw bad("Missing relation declaration(s): " + missingFields(fieldRecords.keySet()));
            for (Field field : allFields) {
                List<List<PrimSig>> alternatives = field.type().fold();
                List<JsonObject> records = fieldRecords.get(field);
                if (records.size() != alternatives.size())
                    throw bad("Missing or extra split relation variants for " + field.sig.label + " <: " + field.label
                            + ": expected " + alternatives.size() + ", got " + records.size());
                Set<JsonArray> tuples = fieldTuples(field, records, alternatives, members);
                JsonArrayBuilder types = Json.createArrayBuilder();
                for (List<PrimSig> alternative : alternatives) {
                    List<String> names = new ArrayList<>();
                    for (PrimSig sig : alternative) names.add(sig.label);
                    types.add(strings(names));
                }
                JsonArrayBuilder values = Json.createArrayBuilder();
                tuples.forEach(values::add);
                rels.add(Json.createObjectBuilder().add("name", field.label).add("owner", field.sig.label)
                        .add("types", types).add("atoms", values).add("isVar", field.isVariable != null));
            }
            JsonArrayBuilder types = Json.createArrayBuilder(), sets = Json.createArrayBuilder();
            for (Sig sig : sigs) {
                JsonObjectBuilder record = Json.createObjectBuilder().add("name", sig.label)
                        .add("atoms", strings(members.get(sig))).add("isVar", sig.isVariable != null);
                if (sig instanceof PrimSig primitive) {
                    if (primitive.parent == null) record.addNull("parent");
                    else record.add("parent", primitive.parent.label);
                    types.add(record);
                } else {
                    JsonArrayBuilder parents = Json.createArrayBuilder();
                    for (Sig parent : ((SubsetSig) sig).parents) parents.add(parent.label);
                    sets.add(record.add("parents", parents));
                }
            }
            return Json.createObjectBuilder().add("types", types).add("sets", sets).add("rels", rels)
                    .add("skolems", skolems).build();
        }

        // Empty records have no owner atom; assign them only if every remaining variant is present.
        private void assignEmptyOverloads(Map<Field, List<JsonObject>> records,
                Map<String, List<JsonObject>> overloads) {
            for (var entry : overloads.entrySet()) {
                List<JsonObject> empties = entry.getValue();
                int missing = 0;
                for (Field field : fields.get(entry.getKey()))
                    missing += field.type().fold().size() - records.getOrDefault(field, List.of()).size();
                if (missing != empties.size()) throw bad("Ambiguous Analyzer declaration name " + entry.getKey());
                int index = 0;
                for (Field field : fields.get(entry.getKey())) {
                    int slots = field.type().fold().size() - records.getOrDefault(field, List.of()).size();
                    for (int i = 0; i < slots; i++)
                        records.computeIfAbsent(field, k -> new ArrayList<>()).add(empties.get(index++));
                }
            }
        }

        // Folded type alternatives determine typing; tuples only check membership.
        private Set<JsonArray> fieldTuples(Field field, List<JsonObject> records,
                List<List<PrimSig>> alternatives, Map<Sig, Set<String>> members) {
            Set<JsonArray> tuples = new LinkedHashSet<>();
            for (JsonObject record : records) {
                for (JsonValue value : array(record, "atoms")) {
                    if (!(value instanceof JsonArray)) throw bad("Expected tuple for " + field.label);
                    JsonArray tuple = (JsonArray) value;
                    List<String> labels = new ArrayList<>();
                    for (JsonValue atom : tuple) labels.add(text(atom, "tuple atom"));
                    boolean valid = false;
                    for (List<PrimSig> alternative : alternatives) {
                        boolean fits = labels.size() == alternative.size();
                        for (int i = 0; fits && i < labels.size(); i++)
                            fits = members.get(alternative.get(i)).contains(labels.get(i));
                        valid |= fits;
                    }
                    if (!valid || labels.isEmpty() || !members.get(field.sig).contains(labels.get(0)))
                        throw bad("Tuple arity/membership mismatch for " + field.sig.label + " <: " + field.label + ": " + tuple);
                    tuples.add(tuple);
                }
            }
            return tuples;
        }

        // Only a nonempty first column can distinguish fields with the same name.
        Field ownerFromTuples(JsonObject record, List<Field> candidates, Map<Sig, Set<String>> members) {
            List<Field> matches = new ArrayList<>();
            for (Field field : candidates) {
                boolean fits = true;
                for (JsonValue value : array(record, "atoms")) {
                    if (!(value instanceof JsonArray) || ((JsonArray) value).isEmpty()) throw bad("Expected field tuple");
                    fits &= members.get(field.sig).contains(text(((JsonArray) value).get(0), "field owner atom"));
                }
                if (fits) matches.add(field);
            }
            if (matches.size() != 1) throw bad("Ambiguous Analyzer declaration name " + string(record, "name"));
            return matches.get(0);
        }

        String missingFields(Set<Field> seen) {
            List<String> missing = new ArrayList<>();
            for (Field f : allFields) if (!seen.contains(f)) missing.add(f.sig.label + " <: " + f.label);
            return missing.toString();
        }
    }

    private static <T> void unique(Map<String, T> map, String name, T value) {
        T previous = map.putIfAbsent(name, value);
        if (previous != null && previous != value) throw bad("Ambiguous Analyzer declaration name " + name);
    }

    // Avoid confusing user declarations with Alloy's built-in signatures.
    static String safeTail(String label) {
        String name = Util.tail(label);
        while (List.of("univ", "Int", "seq/Int", "String").contains(name)) name += "'";
        return name;
    }

    // Historical records encoded a missing parent as either null or "null".
    static String parent(JsonObject record) {
        if (!record.containsKey("parent")) throw bad("Missing legacy parent");
        if (record.isNull("parent")) return null;
        String name = string(record, "parent");
        return name.equals("null") ? null : name;
    }

    private static Set<String> atoms(JsonObject record) {
        Set<String> result = new LinkedHashSet<>();
        for (JsonValue value : array(record, "atoms")) result.add(text(value, "atom"));
        return result;
    }

    private static JsonObject object(JsonValue value, String context) {
        if (!(value instanceof JsonObject)) throw bad("Expected object for " + context);
        return (JsonObject) value;
    }

    static JsonArray array(JsonObject object, String key) {
        if (!(object.get(key) instanceof JsonArray)) throw bad("Expected array " + key);
        return object.getJsonArray(key);
    }

    static String string(JsonObject object, String key) { return text(object.get(key), key); }
    static String text(JsonValue value, String context) {
        if (!(value instanceof JsonString)) throw bad("Expected string " + context);
        return ((JsonString) value).getString();
    }
    private static JsonArrayBuilder strings(Iterable<String> values) {
        JsonArrayBuilder result = Json.createArrayBuilder();
        values.forEach(result::add);
        return result;
    }
    static IllegalArgumentException bad(String message) { return new IllegalArgumentException(message); }
}
