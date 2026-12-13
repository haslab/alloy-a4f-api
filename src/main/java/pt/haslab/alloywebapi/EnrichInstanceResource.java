package pt.haslab.alloywebapi;

import java.io.StringReader;

import edu.mit.csail.sdg.alloy4.Err;
import jakarta.json.Json;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** Model-based conversion of a saved instance; never starts a solver session. */
@Path("/enrichInstance")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class EnrichInstanceResource {
    @POST
    public Response doPost(String body) {
        if (body == null || body.isBlank()) {
            return error(400, "invalid-request", "Expected a JSON request object");
        }
        JsonObject request;
        try (JsonReader reader = Json.createReader(new StringReader(body))) {
            request = reader.readObject();
            if (!(request.get("model") instanceof jakarta.json.JsonString)
                    || !(request.get("instance") instanceof JsonObject)) {
                return error(400, "invalid-request", "Expected model string and instance object");
            }
        } catch (JsonException | IllegalStateException e) {
            return error(400, "invalid-request", "Expected a JSON request object");
        }

        try {
            JsonObject document = enrichSaved(
                    request.getString("model"), request.getJsonObject("instance"));
            return Response.ok(document.toString()).build();
        } catch (Err e) {
            // Do not include the saved model source or parser snippets in the response.
            return error(422, "invalid-model", "The associated model could not be parsed and type-checked");
        } catch (IllegalArgumentException e) {
            return error(422, "instance-enrichment-failed", e.getMessage());
        }
    }

    /** Compatibility is confined to saved-instance enrichment. A model that
     * parses under the current grammar is never rewritten. */
    static JsonObject enrichSaved(String model, JsonObject saved) throws Err {
        try {
            return AlloyInstanceEnricher.enrich(model, saved);
        } catch (Err original) {
            String normalized = normalizeLegacySyntax(model);
            if (normalized.equals(model)) throw original;
            return AlloyInstanceEnricher.enrich(normalized, saved);
        }
    }

    /** The old Alloy lexer accepted `disjoint` as an alias for `disj`.
     * Rewrite only standalone tokens, outside strings and comments. */
    static String normalizeLegacySyntax(String source) {
        StringBuilder result = new StringBuilder(source.length());
        int i = 0;
        while (i < source.length()) {
            if (source.startsWith("//", i) || source.startsWith("--", i)) {
                int end = source.indexOf('\n', i);
                if (end < 0) end = source.length();
                result.append(source, i, end);
                i = end;
            } else if (source.startsWith("/*", i)) {
                int end = source.indexOf("*/", i + 2);
                end = end < 0 ? source.length() : end + 2;
                result.append(source, i, end);
                i = end;
            } else if (source.charAt(i) == '"') {
                int end = i + 1;
                while (end < source.length()) {
                    if (source.charAt(end) == '\\' && end + 1 < source.length()) end += 2;
                    else if (source.charAt(end++) == '"') break;
                }
                result.append(source, i, end);
                i = end;
            } else if (source.startsWith("disjoint", i)
                    && (i == 0 || !nameCharacter(source.charAt(i - 1)))
                    && (i + 8 == source.length() || !nameCharacter(source.charAt(i + 8)))) {
                result.append("disj");
                i += 8;
            } else {
                result.append(source.charAt(i++));
            }
        }
        return result.toString();
    }

    private static boolean nameCharacter(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '/' || c == '\'';
    }

    private static Response error(int status, String code, String message) {
        return Response.status(status).entity(Json.createObjectBuilder()
                .add("error", code).add("message", message).build().toString()).build();
    }
}
