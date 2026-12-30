# Chainline design

Chainline is a Java 21 Spring Boot service that runs configuration-defined integration chains. A caller saves connections, scripts, and workflows as JSON or YAML. The engine then runs those workflows with no application code for each new chain.

The service listens on port `43147`. Runtime state is an H2 file at `./data/chainline`. Sample catalog files load from `./config` on startup when an id is not already stored. The same process also runs as a single Kubernetes replica, with `/app/data` on a persistent volume and the API key supplied by the `chainline` secret. The Angular operator console is served from that process. Locally it also runs on port `43148` and proxies `/api`, `/health`, and `/mock` to `43147`. The console saves the API key in the browser session, then manages connections, scripts, and workflows. A workflow page sets the number of tries and the retry gap. A failed run page names `failedStepId` and highlights that step. A successful run page can retrigger the workflow with the stored input. Each step shows the resolved endpoint and payload from the stored step input. The Failures page groups failed runs by day and by reason, failed step, and workflow.

## 1. Purpose

A workflow is an ordered set of steps. Each step can call REST, GraphQL, SOAP, MySQL, SQL Server, Snowflake, Oracle, H2, Active Directory over JNDI, a saved bash or PowerShell script, a local file, SFTP, or object storage. Later steps read the run input, local variables, or any earlier step output through templates such as `{{input.orderId}}`, `{{vars.region}}`, and `{{steps.fetchOrder.body.customerId}}`.

The service also owns run control: start, pause, resume, retrigger, cancel, and callback. It records an audit trail and returns either the run view or a caller-defined response.

## 2. System context

```mermaid
flowchart LR
  Operator[Operator or client] -->|API key| API[Chainline HTTP API]
  External[External system] -->|webhook secret, HMAC, or auth type none| Hook[POST /api/hooks]
  API --> Catalog[Catalog]
  API --> Engine
  Hook --> Engine
  Catalog --> Store[(H2 state)]
  Engine --> Store
  Engine --> Audit[Audit log]
  Engine --> Connectors[Connectors]
  Connectors --> Targets[REST, databases, AD, files, SFTP, storage, scripts]
```

| Actor | How it enters | What it can do |
| --- | --- | --- |
| Operator or client | `/api/**` with `Authorization: Bearer` or `X-Chainline-Key` | Save catalog objects, start and control runs, read runs and audit |
| External system | `POST /api/hooks/{workflowId}` | Start a run. Webhook auth is required unless the workflow sets `auth.type` to `none` |
| Wait timer | In-process, every 250 ms | Fail a paused wait whose deadline has passed |

`/health` stays open and reports whether the catalog database is up and whether audit is stored in H2 or MySQL. `/mock/**` accepts loopback callers only. Mock endpoints are local fixtures for the sample workflows.

## 3. Runtime shape

```mermaid
flowchart TB
  subgraph http [HTTP]
    SameOrigin[Same-origin filter]
    ApiKey[API key and payload filter]
    Controllers[Controllers]
  end
  subgraph core [Core]
    Catalog[CatalogService]
    Engine[ChainEngine]
    Templates[TemplateResolver]
    Guards[Input, assertion, empty-result, circuit breaker]
  end
  subgraph io [Connectors]
    Rest[REST / GraphQL / SOAP / storage]
    Jdbc[JDBC pool]
    Jndi[JNDI]
    Script[Script]
    File[File]
    Sftp[SFTP]
  end
  SameOrigin --> ApiKey --> Controllers
  Controllers --> Catalog
  Controllers --> Engine
  Engine --> Templates
  Engine --> Guards
  Engine --> Rest
  Engine --> Jdbc
  Engine --> Jndi
  Engine --> Script
  Engine --> File
  Engine --> Sftp
  Catalog --> H2[(H2)]
  Engine --> H2
```

| Layer | Responsibility |
| --- | --- |
| Filters | Block cross-site writes when `Sec-Fetch-Site` is present and is not `same-origin` or `none`. Reject bodies over `chainline.max-payload-bytes`. Require the API key on management and run routes |
| Controllers | Connections, scripts, workflows, runs, hooks, audit, health, mocks |
| Catalog | Persist connections, scripts, and workflows. Merge blank secrets on update. Redact secrets on read |
| Engine | Create runs, walk steps, checkpoint, pause, resume, retrigger, cancel, compensate, and map the caller response |
| Connectors | Perform one external call and return a `StepResult` |
| Store | JPA entities for connections, scripts, workflows, runs, run steps, and audit events |

Connector calls run on virtual threads, limited by `chainline.thread-pool-size` (default 32). JDBC uses one Hikari pool per saved connection.

## 4. Configuration model

A connection has `id`, `name`, `kind`, and `config`. Kinds are `rest`, `mysql`, `sqlserver`, `snowflake`, `oracle`, `h2`, `ad`, `script`, `file`, `sftp`, and `storage`. Secrets in config can be literal values or `${ENV_NAME}` placeholders resolved at call time. A saved connection can be tested or dry-run. A failed test returns HTTP 502.

A script has `id`, `runtime` (`bash` or `powershell`), `source`, and optional `timeoutMs`.

A workflow definition has:

- `steps`: required non-empty array. Each step needs `id`
- `input`: optional required fields and property types
- `variables`: optional local variables, read later as `{{vars.name}}`
- `resilience`: number of tries and the gap between retries
- `timeoutMs`: optional whole-run deadline from `startedAt`
- `mode`: `serial` (default) or `parallel`
- `trigger.webhook`
- `response`: optional caller body and HTTP status
- `compensate`: optional steps run after a failure

On startup, `BootstrapLoader` inserts catalog ids that are not already stored. A later restart does not overwrite a saved id.

## 5. Request flow

```mermaid
sequenceDiagram
  participant Client
  participant Origin as Same-origin filter
  participant Key as API key filter
  participant API as Controller
  participant Engine as Chain engine
  participant Store as H2

  Client->>Origin: HTTP request
  Origin->>Key: Allow same-origin, none, or missing header
  Key->>Key: Reject oversized Content-Length
  alt /api management or run route
    Key->>Key: Require API key
  else /api/hooks
    Key->>API: Mark actor webhook
  end
  API->>Engine: Start, control, or read
  Engine->>Store: Load workflow and persist run
  Engine-->>Client: Run view or mapped response
```

Management authentication:

1. If `chainline.api-auth-enabled` is false, the route proceeds and the audit actor is `local`.
2. Otherwise the key comes from `CHAINLINE_API_KEY`, `chainline.api-key`, or `./data/api-key`.
3. The caller sends `Authorization: Bearer <key>` or `X-Chainline-Key`.
4. A missing or wrong key returns 401 and writes `api.auth.fail`.

Webhook authentication is separate from the management API key. A hook is rejected unless the workflow sets `trigger.webhook.auth`. `sharedSecret` compares a header with the configured secret. `hmac` checks an HMAC-SHA256 signature of the raw body. A local sample can opt out with `"auth": { "type": "none" }`.

## 6. Run lifecycle

```mermaid
stateDiagram-v2
  [*] --> running: start
  running --> paused: pause or wait
  running --> succeeded: all steps succeed
  running --> failed: step or timeout failure
  running --> cancelled: cancel
  paused --> running: resume or callback
  paused --> cancelled: cancel
  paused --> failed: wait timeout
  failed --> running: resume
```

| Status | Meaning |
| --- | --- |
| `running` | The engine is executing, or an async start has been accepted |
| `paused` | Execution stopped at a checkpoint. A `wait` step also pauses the run |
| `failed` | A step failed after retries, a guard failed, or a wait timed out. The checkpoint remains |
| `succeeded` | Every required step finished. The run stays finished. Retrigger starts a new run with the stored input |
| `cancelled` | Cancel was requested from `running` or `paused` |

### Start

```mermaid
flowchart TD
  A[Start request] --> B{Workflow enabled?}
  B -->|no| C[409]
  B -->|yes| D{Idempotency key already stored?}
  D -->|yes| E[Return the existing run]
  D -->|no| F{Input valid?}
  F -->|no| G[400]
  F -->|yes| H[Create run running]
  H --> I[Audit run.start]
  I --> J{async?}
  J -->|yes| K[Return run view and execute in background]
  J -->|no| L[Execute, then return run view or mapped response]
```

The run context starts as `{ input, steps: {} }`. Each successful step writes its output under `steps.<stepId>`.

A successful run stays finished. Retriggering it starts a new run of the same workflow with the stored input. `POST /api/runs/{id}` with `{ "action": "retrigger" }` does that and returns the new run view. The console Retrigger button uses the same action. Starting the workflow again also works. An idempotency key that already belongs to the successful run returns that run on start. Retrigger rejects that same key with 409. Retrigger is allowed for a succeeded run.

### Execute

1. Abort immediately if the run is already `cancelled` or cancel was requested.
2. Load the current workflow definition.
3. Reject the run if the declared step count, including nested steps, exceeds `chainline.max-steps`.
4. Walk steps in order, or together when the workflow `mode` is `parallel`.
5. Before each step, honor cancel, then pause.
6. If a stored step already succeeded, restore its output and skip the call.
7. Dispatch the step. A failed, paused, or cancelled outcome stops the walk.
8. After the last step, cancel wins if cancel was requested. Otherwise the run becomes `succeeded`.

Resume loads the latest saved workflow definition and continues from checkpoints. Steps that already succeeded are skipped.

### Pause, cancel, wait, and callback

Pause sets `pauseRequested`. If the run is not currently executing, the status becomes `paused` immediately. If it is executing, the engine pauses before the next step.

Cancel is allowed from `running` or `paused`. A paused or idle run becomes `cancelled` at once. A running step finishes its current call, then the engine stops before the next step. Cancel does not run compensation.

A `wait` step stores an optional deadline, marks the step running, and pauses the run. A callback is accepted only while the run is paused. The payload is stored under `callbacks.<stepId>`, then the run resumes. The wait step then succeeds with that callback payload. If the deadline has passed, the wait fails with `Wait timed out`. The wait timer checks paused runs every 250 ms.

## 7. Step flow

```mermaid
flowchart TD
  A[Next step] --> B{when condition fails and step is not if?}
  B -->|yes| C[Skip and record step.skip]
  B -->|no| D{Control or data step?}
  D -->|yes| E[Run nested steps or transform context]
  D -->|no| F[Resolve templates]
  F --> G[Audit step.start]
  G --> H[Acquire worker slot]
  H --> I{Circuit open?}
  I -->|yes| J[Fail this attempt]
  I -->|no| K[Invoke connector]
  K --> L{Call succeeded?}
  L -->|yes| M[Empty-result and assertion guards]
  L -->|no| N[Record circuit failure]
  M --> O{Guards passed?}
  O -->|yes| P[Checkpoint success and remember compensation]
  O -->|no| Q{Attempts remain?}
  N --> Q
  J --> Q
  Q -->|yes| R[Backoff and retry]
  R --> H
  Q -->|no| S{continueOnError?}
  S -->|yes| T[Keep output and continue]
  S -->|no| U[Fail run and compensate]
```

### Step types

| Type | Behavior |
| --- | --- |
| Connector step | `rest`, `graphql`, `soap`, database kinds, `ad`, `script`, `file`, `sftp`, `storage` |
| `if` | Runs `then` or `else` |
| `switch` | Runs the first matching case, otherwise `default` |
| `serial` | Runs child steps in order |
| `parallel` | Runs child steps together, then joins |
| `foreach` | Runs nested steps for each item. `mode: parallel` runs items together |
| `workflow` | Runs another workflow. Nesting is limited to depth 8 |
| `map` | Writes a mapped object into the step output |
| `transform` | Renames, defaults, omits, or picks fields on a value |
| `paginate` | Repeats a REST or database call across pages |
| `poll` | Repeats until a condition passes or attempts run out |
| `try` | Runs `try`, then `catch` on failure, then `finally` |
| `set` | Writes local variables onto `vars` |
| `delay` | Sleeps for milliseconds, seconds, minutes, hours, a duration string, or until a date |
| `while` | Repeats while a condition holds, with a loop guard |
| `wait` | Pauses until callback or timeout |
| `filter`, `flatten`, `groupBy`, `aggregate`, `chunk` | Array helpers |
| `transaction` | Runs several database steps on one connection and commits or rolls back |

A step `when` can use `path` with `equals`, `notEquals`, `truthy`, or `exists`. Templates resolve against `input`, `vars`, `steps`, and loop variables. A `transform` step applies rename, defaults, omit, and pick in that order.

### Retry and circuit breaker

Workflow `resilience` supplies defaults. A step can override them. `maxAttempts` is the number of tries. `tries` and `maxTries` are accepted as the same setting. The gap is `backoffMs`, and `retryGapMs`, `gapMs`, `retryGapSeconds`, and `backoffSeconds` are also accepted. Defaults are 3 tries, a 400 ms gap, and multiplier 2.0. Saving a workflow writes the try and gap defaults when they are missing. Every failure is retried until attempts are exhausted. A failed run stores `failedStepId`.

Each connection has an in-memory circuit. After `circuit-failure-threshold` failures (default 5), the circuit opens for `circuit-reset-ms` (default 30000). The next call after that window is a half-open trial. A success closes the circuit.

`failOnEmpty` turns an otherwise successful empty result into a step failure. `assert` rules check the step output. `continueOnError` keeps the run going after the final failed attempt.

### Compensation

A successful connector step can declare a `compensate` object. On failure, the engine runs remembered compensations in reverse order, then any workflow-level `compensate` steps. A compensation failure is audited and does not hide the original run failure. Wait timeout and cancel currently fail or stop the run with an empty compensation list.

## 8. Connector flow

Every connector step names a `connectionId`. The engine loads the connection, resolves `${ENV}` secrets, checks that the step type matches the connection kind, and calls the connector.

| Connector | Call path | Guards |
| --- | --- | --- |
| REST | HTTP method, JSON, form, multipart, or download. Auth: none, basic, bearer, API key, custom headers, OAuth2 client credentials, refresh token, JWT bearer, Azure AD, managed identity, mTLS | HTTP scheme, outbound host check, redirect check, GraphQL `errors`, SOAP `Fault` |
| JDBC | MySQL, SQL Server, Snowflake, Oracle, and H2. Table select/insert/update/delete/upsert, bulk update, procedure, parameterized `query`/`execute`, or a transaction | Identifier quoting, bound parameters, JDBC URL kind check, no SQL comments or stacked statements |
| JNDI | search, lookup, authenticate, add, modify, delete, compare | `ldap://` or `ldaps://` only. Structured filters escape values. Referrals ignored by default |
| Script | Writes the saved source to an owner-only temp file and runs bash or PowerShell. Stdin is `{ input, args, steps }` | Runtime allow-list, timeout, output size limit |
| File | read, write, list, delete under the connection root | Normalized path and real-path check, including symbolic links |
| SFTP | Same operations on the remote host | Host-key check on by default, `knownHosts` required, optional `root` |
| Storage | GET, PUT, DELETE against the connection `baseUrl` through the REST connector | Same outbound checks as REST |

REST auth tokens are cached in memory until shortly before expiry. GraphQL HTTP 200 with a non-empty `errors` array fails unless `acceptGraphqlErrors` is true. SOAP HTTP 200 with a Fault fails unless `acceptSoapFault` is true.

## 9. Data and checkpoints

```mermaid
erDiagram
  WORKFLOW ||--o{ RUN : starts
  RUN ||--o{ RUN_STEP : checkpoints
  RUN ||--o{ AUDIT_EVENT : records
  CONNECTION ||--o{ RUN_STEP : used_by
  SCRIPT ||--o{ RUN_STEP : used_by

  WORKFLOW {
    string id
    string definitionJson
    boolean enabled
  }
  CONNECTION {
    string id
    string kind
    string configJson
  }
  SCRIPT {
    string id
    string runtime
    string source
  }
  RUN {
    string id
    string workflowId
    string status
    string contextJson
    string idempotencyKey
    boolean pauseRequested
    boolean cancelRequested
  }
  RUN_STEP {
    string id
    string runId
    string status
    string inputJson
    string outputJson
  }
  AUDIT_EVENT {
    string id
    string actor
    string action
    string detailJson
  }
```

The engine keeps the full checkpoint, including secrets, so resume can continue. API reads of runs, workflows, connections, and audit events pass through secret redaction. A redacted field is returned as an empty string with `<field>Set: true`.

`GET /api/runs` returns 100 runs by default and accepts `limit` and `offset`. `GET /api/audit` returns 200 events by default and accepts the same paging parameters.

## 10. Audit flow

```mermaid
flowchart LR
  Event[Catalog change, run, step, or auth failure] --> Redact[Redact secret fields and copied secret values]
  Redact --> Trim[Trim detail to 16384 characters]
  Trim --> DB[(audit_events)]
  Trim --> Log[Application log]
```

Audit events stay in the catalog H2 database unless `CHAINLINE_AUDIT_JDBC_URL` is set. When that URL is set, the same redacted events are written to MySQL.

| Actor | When |
| --- | --- |
| `api` | Management or run call with a valid API key |
| `local` | Management call while API authentication is disabled |
| `webhook` | Hook call |
| `system` | Wait-timeout check |
| `anonymous` | Failed API key check |
| `system` | Any other internal record |

Recorded actions include catalog create, update, delete, and test; `run.start`, `run.pause`, `run.paused`, `run.resume`, `run.callback`, `run.cancel`, `run.cancelled`, `run.succeed`, and `run.fail`; and `step.start`, `step.succeed`, `step.fail`, `step.retry`, `step.skip`, `step.continue`, `step.compensate`, and `step.compensate.fail`.

## 11. Caller response flow

If the workflow has no `response`, the API returns the run view. Otherwise the engine builds a response context from the redacted run and selects a body:

1. A static value
2. `if` / `then` / `else`
3. `switch` / `cases` / `default`
4. `success` or `failure` from the run status
5. `paused` or `running` when those keys exist

Templates in the body resolve against `input`, `steps`, and `run`. Pause and cancel return the run view. Resume and callback use the mapped response.

## 12. Security boundaries

| Boundary | Rule |
| --- | --- |
| Management API | API key required when authentication is enabled |
| Webhook | Required shared secret or HMAC of the raw body, unless the workflow sets `auth.type` to `none` |
| Mock fixtures | Loopback callers only |
| Browser write | Cross-site mutating request blocked when `Sec-Fetch-Site` is present and is not `same-origin` or `none` |
| Payload | `Content-Length` and hook bodies cannot exceed `max-payload-bytes` |
| State database | Local H2 file. Console disabled. Not opened for other processes |
| Secrets | Environment substitution at call time. Redaction on API and audit reads |
| Files | Path must stay inside the connection root after normalization and real-path resolution |
| SFTP | Strict host-key checking by default. Paths stay under `root` when set |
| JDBC | URL must match the connection kind. Script and local-file options rejected |
| LDAP | Structured filters only |
| Outbound HTTP | Link-local and metadata addresses blocked. Credentials in the URL blocked. Redirects rechecked. Authorization and cookies dropped on a cross-host redirect |

A caller who holds the API key can still save and run scripts and parameterized SQL. That is the operator path for this service.

## 13. Process limits

These are current design limits of the single process:

- Circuit-breaker state lives in memory.
- Kubernetes runs one replica because the H2 file cannot be shared.
- A run left `running` by a process stop is not automatically recovered on the next start.
- Resume uses the latest saved workflow definition.
- Retries apply to every failure. There is no `retryOn` list and no `Retry-After` handling.
- There is no failure webhook.
- Templates are path lookup only.
- Input validation checks required fields and simple types.
- SFTP sessions are opened per call.
- Object storage is an HTTP call to `baseUrl`, not a native S3 or Blob SDK.

## 14. Dataflow

Level 0 shows data crossing the service boundary. External entities are the operator, the webhook caller, the environment, and the systems a step calls.

```mermaid
flowchart LR
  Operator[Operator or client]
  HookCaller[Webhook caller]
  Env[Environment]
  Targets[External systems]
  Chainline((Chainline))

  Operator -->|API key, catalog JSON, run control| Chainline
  Chainline -->|redacted catalog, run view, audit| Operator
  HookCaller -->|hook body, optional secret or HMAC| Chainline
  Chainline -->|caller response| HookCaller
  Env -->|secret values for ENV placeholders| Chainline
  Chainline -->|connector request| Targets
  Targets -->|connector response| Chainline
```

Level 1 shows the processes and stores inside Chainline.

```mermaid
flowchart TB
  Operator[Operator or client]
  HookCaller[Webhook caller]
  Clock[Wait timer]
  Env[Environment]
  Targets[External systems]

  P1((1 Accept request))
  P2((2 Manage catalog))
  P3((3 Control run))
  P4((4 Execute steps))
  P5((5 Call connector))
  P6((6 Record audit))

  D1[(D1 Catalog)]
  D2[(D2 Runs and checkpoints)]
  D3[(D3 Audit log)]
  D4[(D4 API key)]
  D5[(D5 Config files)]

  Operator -->|API key and request| P1
  HookCaller -->|hook body| P1
  D4 -->|stored key| P1
  P1 -->|catalog write or read| P2
  P1 -->|start, pause, resume, retrigger, cancel, callback| P3
  P1 -->|audit query| D3
  D5 -->|missing catalog ids| P2
  P2 -->|connection, script, workflow| D1
  D1 -->|redacted catalog| P2
  P2 -->|catalog response| Operator
  Clock -->|expired wait| P3
  P3 -->|run record and context| D2
  D1 -->|workflow definition| P3
  P3 -->|run to execute| P4
  D2 -->|checkpoint and context| P4
  P4 -->|resolved step| P5
  D1 -->|connection and script| P5
  Env -->|resolved secrets| P5
  P5 -->|request| Targets
  Targets -->|response| P5
  P5 -->|step result| P4
  P4 -->|step output and status| D2
  P3 -->|run view or mapped response| Operator
  P3 -->|caller response| HookCaller
  P1 --> P6
  P2 --> P6
  P3 --> P6
  P4 --> P6
  P5 --> P6
  P6 -->|redacted event| D3
```

Run data moves in this order:

```mermaid
flowchart LR
  Input[Run input] --> Context[Run context]
  Context --> Resolve[Template resolve]
  Catalog[(Connection and script)] --> Resolve
  Env[Environment secrets] --> Resolve
  Resolve --> Call[Connector call]
  Call --> Output[Step output]
  Output --> Context
  Output --> Checkpoint[(Run step checkpoint)]
  Context --> Response[Run view or caller response]
  Checkpoint --> Resume[Resume skips succeeded steps]
```

| Store | Data written | Data read |
| --- | --- | --- |
| D1 Catalog | Connections, scripts, workflows | Engine loads definition, connection config, and script source |
| D2 Runs and checkpoints | Run status, context, step input and output | Resume, run reads, wait timeout |
| D3 Audit log | Redacted catalog, run, step, and auth events | Audit API |
| D4 API key | Generated key when none is configured | Request authentication |
| D5 Config files | Sample catalog on disk | Startup insert of ids that are not already stored |

The engine keeps the full checkpoint, including secrets, in D2. Reads returned to a caller pass through redaction first.

## 15. API map

| Method | Path | Auth | Purpose |
| --- | --- | --- | --- |
| GET | `/health` | Open | Liveness, catalog database, and audit store |
| GET/POST | `/api/connections` | API key | List or create connections |
| GET/PUT/DELETE | `/api/connections/{id}` | API key | Read, update, or delete a connection. PUT returns 404 when the id is missing. DELETE returns 409 while a workflow still references it |
| POST | `/api/connections/{id}/test` | API key | Test a saved connection. A failed probe returns HTTP 502 |
| POST | `/api/connections/dry-run` | API key | Plan an unsaved connection check without calling it |
| GET/POST | `/api/scripts` | API key | List or create scripts |
| GET/PUT/DELETE | `/api/scripts/{id}` | API key | Read, update, or delete a script |
| GET | `/api/schema` | API key | Connection kinds, step types, and the agent loop |
| GET/POST | `/api/workflows` | API key | List or create workflows |
| GET/PUT/DELETE | `/api/workflows/{id}` | API key | Read, update, or delete a workflow. PUT returns 404 when the id is missing |
| POST | `/api/workflows/validate` | API key | Validate a definition without saving |
| POST | `/api/workflows/{id}/validate` | API key | Validate a saved workflow |
| POST | `/api/workflows/{id}/dry-run` | API key | Plan a run without side effects |
| POST | `/api/workflows/{id}/runs` | API key | Start, pause, resume, retrigger, or cancel |
| POST | `/api/hooks/{workflowId}` | Webhook auth required unless type is none | Start a run from a webhook body |
| POST | `/api/connections/test` | API key | Test an unsaved connection |
| POST | `/api/connections/{id}/dry-run` | API key | Plan a connection check without calling it |
| GET | `/api/dashboard/daily-failures` | API key | Daily failure counts and reasons. Optional `days` and `zone` |
| GET | `/api/runs` | API key | Runs filtered by `workflowId`, `status`, `limit`, and `offset`. The default page is 100 |
| GET | `/api/runs/{id}` | API key | Run state, `failedStepId`, and step checkpoints |
| POST | `/api/runs` | API key | Pause, resume, callback, retrigger, or cancel |
| POST | `/api/runs/{id}` | API key | Same control actions for that run |
| GET | `/api/audit` | API key | Audit events. Optional `limit` and `offset`. The default page is 200 |
| GET | `/api/audit/runs/{runId}` | API key | Audit events for one run |
