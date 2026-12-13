package pt.haslab.alloywebapi;

import static pt.haslab.alloywebapi.AlloyInstanceEnricher.array;
import static pt.haslab.alloywebapi.AlloyInstanceEnricher.bad;
import static pt.haslab.alloywebapi.AlloyInstanceEnricher.parent;
import static pt.haslab.alloywebapi.AlloyInstanceEnricher.safeTail;
import static pt.haslab.alloywebapi.AlloyInstanceEnricher.string;
import static pt.haslab.alloywebapi.AlloyInstanceEnricher.text;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import edu.mit.csail.sdg.alloy4.Err;
import edu.mit.csail.sdg.alloy4.Util;
import edu.mit.csail.sdg.ast.ExprQt;
import edu.mit.csail.sdg.ast.Func;
import edu.mit.csail.sdg.ast.Sig;
import edu.mit.csail.sdg.ast.Sig.PrimSig;
import edu.mit.csail.sdg.ast.VisitQuery;
import edu.mit.csail.sdg.parser.CompModule;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;

/**
 * Recovers function results and Skolems omitted from legacy typing metadata.
 * Only uniquely matched declarations are accepted; tuple values never supply types.
 */
final class LegacyWitnessRecovery {
    private final Map<String, Func> functions = new LinkedHashMap<>();
    private final Map<String, List<List<List<PrimSig>>>> witnesses = new LinkedHashMap<>();
    private final Map<String, Sig> primitiveNames;

    LegacyWitnessRecovery(CompModule module, Set<String> fields, Set<String> subsets,
            Map<String, Sig> primitiveNames) throws Err {
        this.primitiveNames = primitiveNames;
        for (Func function : module.getAllFunc()) {
            if (function.count() == 0 && !function.isPred && function.call().type().hasTuple()) {
                String name = safeTail(function.label);
                String label = name.startsWith("$") ? name : "$" + name;
                if (fields.contains(label) || subsets.contains(label)
                        || functions.putIfAbsent(label, function) != null)
                    throw bad("Ambiguous function/declaration name " + label);
            }
        }
        for (Func function : module.getAllFunc())
            function.getBody().accept(new WitnessVisitor(safeTail(function.label)));
        for (var command : module.getAllCommands()) {
            String prefix = command.label.indexOf('$') < 0 ? command.label : "";
            command.formula.accept(new WitnessVisitor(prefix));
        }
    }

    private List<List<PrimSig>> type(String name, JsonObject record, boolean unary) {
        Func function = functions.get(name);
        if (function != null) return function.call().type().fold();
        List<List<List<PrimSig>>> candidates = witnesses.get(name);
        // Repeated Skolem labels may have quote suffixes.
        String base = name;
        while (candidates == null && base.endsWith("'")) {
            base = base.substring(0, base.length() - 1);
            candidates = witnesses.get(base);
        }
        if (candidates == null) return null;
        List<List<List<PrimSig>>> matches = new ArrayList<>();
        for (List<List<PrimSig>> candidate : candidates) {
            if (candidate.size() != 1) continue;
            if (unary) {
                if (candidate.get(0).size() != 1) continue;
                Sig displayParent = primitiveNames.get(parent(record));
                if (hasAncestor(candidate.get(0).get(0), displayParent)) matches.add(candidate);
            } else if (candidate.get(0).size() > 1) matches.add(candidate);
        }
        if (matches.size() != 1) throw bad("Ambiguous Skolem declaration " + name);
        return matches.get(0);
    }

    /** Returns a typed witness, or null if no declaration matches its name. */
    JsonObject recover(JsonObject record, Map<Sig, Set<String>> members, boolean unary,
            Set<String> seen) {
        String name = string(record, "name");
        List<List<PrimSig>> alternatives = type(name, record, unary);
        if (alternatives == null) return null;
        if (!seen.add(name)) throw bad("Duplicate witness " + name);
        if (alternatives.size() != 1 || (unary && alternatives.get(0).size() != 1)
                || (!unary && alternatives.get(0).size() < 2))
            throw bad("Unsupported split/arity for witness " + name);
        List<PrimSig> columns = alternatives.get(0);
        if (unary && !hasAncestor(columns.get(0), primitiveNames.get(parent(record))))
            throw bad("Incorrect witness display parent " + name);
        JsonArrayBuilder tuples = Json.createArrayBuilder();
        for (JsonValue value : array(record, "atoms")) {
            // Unary legacy sets store atoms directly; relations already store tuples.
            if (!unary && !(value instanceof JsonArray)) throw bad("Witness tuple arity mismatch " + name);
            List<JsonValue> tuple = unary ? List.of(value) : (JsonArray) value;
            if (tuple.size() != columns.size()) throw bad("Witness tuple arity mismatch " + name);
            for (int i = 0; i < columns.size(); i++) {
                String atom = text(tuple.get(i), "witness atom");
                if (!members.get(columns.get(i)).contains(atom)) throw bad("Witness membership mismatch " + name);
            }
            tuples.add(unary ? Json.createArrayBuilder().add(value).build() : value);
        }
        JsonArrayBuilder types = Json.createArrayBuilder(), columnTypes = Json.createArrayBuilder();
        for (PrimSig column : columns) columnTypes.add(column.label);
        types.add(columnTypes);
        return Json.createObjectBuilder().add("name", name)
                .add("types", types).add("atoms", tuples).build();
    }

    private static boolean hasAncestor(PrimSig type, Sig ancestor) {
        for (PrimSig current = type; current != null; current = current.parent)
            if (current == ancestor) return true;
        return false;
    }

    private final class WitnessVisitor extends VisitQuery<Void> {
        private final String prefix;

        WitnessVisitor(String prefix) { this.prefix = prefix; }

        @Override
        public Void visit(ExprQt quantifier) throws Err {
            // Checks can Skolemize universal binders after negation.
            for (var declaration : quantifier.decls) {
                for (var variable : declaration.names) {
                    String name = "$" + (prefix.isEmpty() ? "" : prefix + "_") + Util.tail(variable.label);
                    List<List<PrimSig>> alternatives = variable.type().fold();
                    if (!alternatives.isEmpty()) {
                        List<List<List<PrimSig>>> candidates = witnesses.computeIfAbsent(name, key -> new ArrayList<>());
                        if (!candidates.contains(alternatives)) candidates.add(alternatives);
                    }
                }
            }
            quantifier.sub.accept(this);
            return null;
        }
    }
}
