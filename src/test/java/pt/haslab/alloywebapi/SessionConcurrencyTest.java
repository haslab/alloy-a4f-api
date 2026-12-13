package pt.haslab.alloywebapi;

import edu.mit.csail.sdg.translator.A4Solution;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SessionConcurrencyTest {
    private static final int SESSION_COUNT = 100;

    @TestHTTPResource
    URI baseUri;

    @Test
    void independentHttpSessionsProgressWhileOneEnumerationIsStalled() throws Exception {
        ExecutorService network = Executors.newFixedThreadPool(16);
        HttpClient client = HttpClient.newBuilder().executor(network)
                .connectTimeout(Duration.ofSeconds(10)).build();
        String prefix = "concurrency-" + UUID.randomUUID() + "-";
        String blockedId = prefix + "blocked";
        CountDownLatch stalled = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> sessionIds = new ArrayList<>();
        sessionIds.add(blockedId);
        try {
            JSONObject original = instanceResult(post(client, "/getInstances",
                    instanceRequest(blockedId, "Blocked")).get(120, TimeUnit.SECONDS), blockedId, "Blocked", 0);
            pauseEnumeration(blockedId, stalled, release);
            var blockedRequest = post(client, "/getInstances", instanceRequest(blockedId, "Blocked"));
            try {
                assertTrue(stalled.await(15, TimeUnit.SECONDS), "Enumeration did not reach the test barrier");
                // Projection of an already completed answer must also remain
                // available in the session whose next answer is stalled.
                String blockedAtom = firstAtom(original, "Blocked");
                projectedResult(post(client, "/getProjection", projectionRequest(blockedId, blockedAtom))
                        .get(120, TimeUnit.SECONDS), "Blocked");

                List<CompletableFuture<HttpResponse<String>>> requests = new ArrayList<>();
                for (int i = 0; i < SESSION_COUNT; i++) {
                    String id = prefix + i;
                    sessionIds.add(id);
                    requests.add(post(client, "/getInstances", instanceRequest(id, "Owner" + i)));
                }
                awaitAll(requests);
                List<String> focusedAtoms = new ArrayList<>();
                for (int i = 0; i < SESSION_COUNT; i++) {
                    JSONObject answer = instanceResult(requests.get(i).join(), prefix + i, "Owner" + i, 0);
                    focusedAtoms.add(firstAtom(answer, "Owner" + i));
                }

                requests.clear();
                for (int i = 0; i < SESSION_COUNT; i++)
                    requests.add(post(client, "/getInstances", instanceRequest(prefix + i, "Owner" + i)));
                awaitAll(requests);
                for (int i = 0; i < SESSION_COUNT; i++)
                    instanceResult(requests.get(i).join(), prefix + i, "Owner" + i, 1);

                requests.clear();
                for (int i = 0; i < SESSION_COUNT; i++)
                    requests.add(post(client, "/getProjection", projectionRequest(prefix + i, focusedAtoms.get(i))));
                awaitAll(requests);
                for (int i = 0; i < SESSION_COUNT; i++)
                    projectedResult(requests.get(i).join(), "Owner" + i);

                assertFalse(blockedRequest.isDone(), "Stalled enumeration completed before it was released");
            } finally {
                release.countDown();
            }
            instanceResult(blockedRequest.get(120, TimeUnit.SECONDS), blockedId, "Blocked", 1);
            System.out.println("Concurrency audit: 100 independent sessions completed creation, continuation, "
                    + "and projection while one HTTP enumeration remained stalled; all session IDs, "
                    + "solution counts, and model signatures matched.");
        } finally {
            release.countDown();
            for (String id : sessionIds) SolutionManager.remove(id);
            network.shutdownNow();
            network.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    private CompletableFuture<HttpResponse<String>> post(HttpClient client, String path, JSONObject body) {
        HttpRequest request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private JSONObject instanceRequest(String id, String signature) {
        return new JSONObject().put("model", "sig " + signature + " { r: " + signature
                + " } run { some r } for exactly 2 " + signature)
                .put("numberOfInstances", 1).put("commandIndex", 0)
                .put("sessionId", id).put("parentId", "");
    }

    private JSONObject projectionRequest(String id, String atom) {
        return new JSONObject().put("sessionId", id).put("index", 0)
                .put("type", new JSONArray().put(atom));
    }

    private void awaitAll(List<CompletableFuture<HttpResponse<String>>> requests) throws Exception {
        CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).get(120, TimeUnit.SECONDS);
    }

    private JSONObject instanceResult(HttpResponse<String> response, String id, String signature, int count) {
        assertEquals(200, response.statusCode(), response.body());
        JSONArray results = new JSONArray(response.body());
        JSONObject answer = results.getJSONObject(0);
        assertEquals(id, answer.getString("sessionId"));
        assertEquals(count, answer.getInt("cnt"));
        assertFalse(answer.getBoolean("unsat"));
        firstAtom(answer, signature);
        JSONArray types = answer.getJSONArray("instance").getJSONObject(0).getJSONArray("types");
        for (int i = 0; i < types.length(); i++) {
            String name = types.getJSONObject(i).getString("name").replaceFirst("^this/", "");
            assertFalse(name.startsWith("Owner") && !name.equals(signature), "Model leaked from another session: " + name);
        }
        return answer;
    }

    private String firstAtom(JSONObject answer, String signature) {
        JSONArray types = answer.getJSONArray("instance").getJSONObject(0).getJSONArray("types");
        for (int i = 0; i < types.length(); i++) {
            JSONObject type = types.getJSONObject(i);
            if (type.getString("name").equals("this/" + signature)) return type.getJSONArray("atoms").getString(0);
        }
        throw new AssertionError("Missing signature " + signature);
    }

    private void projectedResult(HttpResponse<String> response, String projectedSignature) {
        assertEquals(200, response.statusCode(), response.body());
        JSONArray types = new JSONArray(response.body()).getJSONObject(0).getJSONArray("types");
        for (int i = 0; i < types.length(); i++)
            assertFalse(types.getJSONObject(i).getString("name").equals(projectedSignature),
                    "Projection did not remove " + projectedSignature);
    }

    private void pauseEnumeration(String id, CountDownLatch stalled, CountDownLatch release) throws Exception {
        Field field = SolutionManager.class.getDeclaredField("answers");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, List<A4Solution>> answers = (Map<String, List<A4Solution>>) field.get(null);
        synchronized (SolutionManager.class) {
            List<A4Solution> paused = new ArrayList<>(answers.get(id)) {
                @Override
                public A4Solution get(int index) {
                    if (Thread.holdsLock(this)) {
                        stalled.countDown();
                        try {
                            if (!release.await(180, TimeUnit.SECONDS))
                                throw new AssertionError("Stalled enumeration was not released");
                        } catch (InterruptedException error) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(error);
                        }
                    }
                    return super.get(index);
                }
            };
            answers.put(id, paused);
        }
    }
}
