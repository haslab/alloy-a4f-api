package pt.haslab.alloywebapi;

import java.io.StringReader;

import edu.mit.csail.sdg.alloy4.XMLNode;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import pt.uminho.haslab.alloy.instance.XmlImporter;

/** Adapts the shared XML importer to the API's Jakarta JSON response envelope. */
public final class AlloyInstanceJson {
    private static final int MAX_INTEGER_ATOMS = 65536;

    private AlloyInstanceJson() { }

    public static JsonObject fromXml(XMLNode root) {
        return fromXml(root, MAX_INTEGER_ATOMS);
    }

    public static JsonObject fromXml(XMLNode root, int maxIntegerAtoms) {
        if (root == null) throw new IllegalArgumentException("Expected an <alloy> document");
        return fromXml(root.toString(), maxIntegerAtoms);
    }

    public static JsonObject fromXml(String xml, int maxIntegerAtoms) {
        String json = XmlImporter.fromXml(xml, maxIntegerAtoms).toString();
        try (var reader = Json.createReader(new StringReader(json))) {
            return reader.readObject();
        }
    }
}
