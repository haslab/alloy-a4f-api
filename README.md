# Alloy A4F API

Standalone Quarkus web API for Alloy model validation, instance enumeration,
and projection. The endpoint implementations originate in Alloy4Fun; instance
serialization uses the released Alloy Instance Format XML importer (0.1.0).
The API retains its existing solving/session response envelope.
The project is maintained at [haslab/alloy-a4f-api](https://github.com/haslab/alloy-a4f-api).

The service currently exposes:

- `POST /validate`
- `POST /getInstances`
- `POST /getProjection`
- `POST /enrichInstance`

For an interactive API explorer, start the service and open
`http://localhost:4001/q/swagger-ui`. The OpenAPI document is at
`http://localhost:4001/q/openapi`. The explorer is included in packaged runs
as well as development mode.

The solver session is maintained by the service in memory. Build and run with Java 17 or newer. The
`alloy-instance-format` library is distributed from its reviewed Git tag; install it locally first:

```sh
git clone --branch v0.1.0 https://github.com/haslab/alloy-instance-format.git ../alloy-instance-format
mvn -f ../alloy-instance-format/pom.xml install -DskipTests
mvn verify
java -Dquarkus.http.port=4001 -jar target/alloy-a4f-api-0.1.0-runner.jar
```

CI installs the same tagged library and runs its native XML fixture conformance
test. For development, `mvn quarkus:dev` starts the API without packaging it.

### Try the API

Open `http://localhost:4001/q/swagger-ui`. Expand each operation, click
**Try it out**, then **Execute**:

1. `/validate`: run the supplied example to check model parsing.
2. `/getInstances`: run its example and note the first result's `sessionId`
   and an atom label from `instance[0].types`, such as `A$0`.
3. `/getProjection`: use that session ID, `index: 0`, and the exact atom label
   in `type`, including `$`. The projected type `A` should disappear.
4. `/enrichInstance`: run its separate example; it should return `states` and
   `loop: -1` without creating a solver session.

Keep the same API process running for steps 2–3: solver sessions are in memory.

The starter model test suite covers static and dynamic valid, syntactically
invalid, and warning-producing models. See
[`src/test/resources/models/README.md`](src/test/resources/models/README.md)
and run it with `mvn test`.

`/getInstances` returns an array for enumeration results, including warnings
and unsatisfiable results. Parsing/solving failures instead return an object
with `alloy_error: true` and `msg`, still with HTTP status 200. Clients must
check the response body, not just the status. These inherited response shapes
are documented in [`openapi.yaml`](src/main/resources/META-INF/openapi.yaml).

The project uses the published Alloy 6.2.0 distribution artifact from Maven
Central.

`/getInstances` serializes native Analyzer XML before it is lowered to a
visualization model. This preserves full signature membership, qualified names
(`this/A`), primitive `parent` values, subset `parents` arrays, field owners and grouped typing alternatives,
skolems/evaluated functions and optional declaration annotations. A field has
`{name, owner, types: [[...], ...], atoms: [[...], ...]}`, even when empty.
Atoms retain their native XML labels, such as `A$0`.

The existing enumeration envelope remains: each satisfiable result has `instance`
(the states array), `loop`, `static`, session/command/counter fields and optional
`scope`/`metadata`. To obtain the shared document, use:

```js
const document = {
  states: result.instance,
  loop: result.loop,
  scope: result.scope,
  metadata: result.metadata
}
```

The response of `/getProjection` is a state array with split typed variants, flat relation `types`,
visualization labels and no original field owners.

### Saved instances

`POST /enrichInstance` accepts `{model, instance}`: the associated Alloy source
and a historical instance envelope. It returns a shared `states`/`loop`
document, preserving saved atoms and tuples while recovering missing typing
from the model. Callers must supply the source that was actually executed.
The service parses but does not solve the model or access a database.

Conversion is conservative: it never guesses types from tuple contents.
Malformed requests return HTTP 400; invalid models or unrecoverable instances
return HTTP 422 with `{error, message}`. Themes and persistence remain the
caller's responsibility.

The normative schema, semantic rules and conformance fixtures belong to the
independent [Alloy Instance Format project](https://github.com/haslab/alloy-instance-format),
version 0.1.0. Enumeration produces state payloads;
the REST/session response envelope is separate from the shared `states`/`loop`
document. The specification is not a Java runtime dependency.

Source code is licensed under the [MIT License](LICENSE).
