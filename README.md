# Chainline

Chainline is a Java microservice that runs configuration-defined integration chains. A workflow can mix REST calls, MySQL, SQL Server, Snowflake, Active Directory JNDI calls, and bash or PowerShell scripts. Each step can read the run input or any earlier step output. No application code is required to add a new chain: connections, scripts, and workflows are JSON or YAML.

## What it does

- REST connections with GET, POST, PUT, PATCH, DELETE, HEAD, and OPTIONS
- REST auth: none, basic, bearer, API key in a header or query string, custom headers, and OAuth2 client credentials
- Database connections for MySQL, SQL Server, and Snowflake
- Active Directory connections over JNDI/LDAP, including search, lookup, authenticate, add, modify, delete, and compare
- Database steps for table select/insert/update/delete and stored procedure calls
- Optional parameterized SQL `query` and `execute` operations
- Saved bash or PowerShell scripts, with step arguments passed as JSON on stdin
- Sequential chaining of any combination of those step types
- Template mapping such as `{{input.orderId}}` and `{{steps.fetchOrder.body.customerId}}`
- Checkpoints after every successful step
- Pause and resume from the request body
- Resume of a paused or failed run that continues from the checkpoint and skips steps that already succeeded
- Retries with backoff, timeouts, and a per-connection circuit breaker
- An audit log for configuration changes, runs, step input and output, retries, pauses, and resumes, with secrets trimmed

## Run locally

Java 21 and Maven are required.

```bash
mvn spring-boot:run
```

The service listens on port `43147`. Sample connections, scripts, and workflows load from `config/` on first start. Runtime state is stored in `./data/chainline`.

## Usage

There are three separate configs:

1. **Connection** — where and how to connect, including authentication.
2. **Workflow** — the chain: which calls run, in which order, and how data moves between them.
3. **Run input** — the payload for one execution, for example `{ "orderId": "1001" }`.

Edit the files in `config/`, or call the API. Secrets in connection configs are omitted from read responses. Send a blank secret on update to keep the stored value.

### Define a chain

Chaining is the ordered `steps` list on a workflow. Each step is one call. The run starts with the JSON you POST as `input`. After a step succeeds, its result is stored under `steps.<stepId>`, and later steps read those values with `{{...}}` templates.

Start a run like this. `action` belongs in the body:

```bash
curl -s http://127.0.0.1:43147/api/workflows/fulfill-order/runs \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "orderId": "1001" } }'
```

That `input` object is available to every step as `{{input.orderId}}`.

You can mix any order: REST → Active Directory → MySQL → script → Snowflake → REST. A later step can reference an earlier step id.

### Call 1 and call 2 inputs

The sample workflow `fulfill-order` is:

| Step | Call | Input | Output used later |
| --- | --- | --- | --- |
| `fetchOrder` | REST GET | path `/mock/orders/{{input.orderId}}` → `/mock/orders/1001` | `steps.fetchOrder.body.customerId` = `c-9` |
| `fetchCustomer` | REST GET | path `/mock/customers/{{steps.fetchOrder.body.customerId}}` → `/mock/customers/c-9` | `steps.fetchCustomer.body` |
| `buildShipment` | bash script | `args.order` from call 1, `args.customer` from call 2 | `steps.buildShipment.output` |
| `createShipment` | REST POST | body `{{steps.buildShipment.output}}` | shipment id |

Call 1 does not take the previous call’s response. Its input comes from the run payload:

```json
{
  "id": "fetchOrder",
  "type": "rest",
  "connectionId": "local-mock",
  "method": "GET",
  "path": "/mock/orders/{{input.orderId}}"
}
```

Call 2 uses call 1’s response:

```json
{
  "id": "fetchCustomer",
  "type": "rest",
  "connectionId": "local-mock",
  "method": "GET",
  "path": "/mock/customers/{{steps.fetchOrder.body.customerId}}"
}
```

A REST step stores this shape:

```json
{
  "status": 200,
  "headers": { "content-type": "application/json" },
  "body": { "id": "1001", "customerId": "c-9", "total": 128.4 }
}
```

Call 2 reads `steps.fetchOrder.body.customerId`. A database select stores `rows`, so the next step can use `{{steps.findCustomer.rows.0.email}}`. A script stores parsed stdout under `output`.

### Example chain

Put the steps in `config/workflows.json`, or POST them to `/api/workflows`:

```json
{
  "id": "order-to-erp",
  "name": "Order to ERP",
  "definition": {
    "steps": [
      {
        "id": "call1",
        "type": "rest",
        "connectionId": "orders-api",
        "method": "GET",
        "path": "/orders/{{input.orderId}}"
      },
      {
        "id": "call2",
        "type": "mysql",
        "connectionId": "orders-mysql",
        "operation": "table",
        "table": {
          "action": "select",
          "name": "customers",
          "where": { "id": "{{steps.call1.body.customerId}}" },
          "limit": 1
        }
      },
      {
        "id": "call3",
        "type": "sqlserver",
        "connectionId": "erp-sqlserver",
        "operation": "procedure",
        "procedure": {
          "schema": "dbo",
          "name": "usp_CreateShipment",
          "parameters": [
            { "name": "OrderId", "mode": "IN", "value": "{{input.orderId}}" },
            { "name": "CustomerEmail", "mode": "IN", "value": "{{steps.call2.rows.0.email}}" }
          ]
        }
      }
    ]
  }
}
```

Here call 1 input is `input.orderId`. Call 2 input is the customer id returned by call 1. Call 3 input is the run’s order id plus the email returned by call 2.

### Authentication types

Authentication lives on the **connection**, not on each step. Every step that uses that `connectionId` gets the same auth.

Create a REST connection:

```bash
curl -s http://127.0.0.1:43147/api/connections -H 'Content-Type: application/json' -d '{
  "id": "orders-api",
  "name": "Orders API",
  "kind": "rest",
  "config": {
    "baseUrl": "https://orders.examplecorp.com",
    "auth": { "type": "bearer", "token": "replace-me" },
    "defaultHeaders": { "Accept": "application/json" },
    "timeoutMs": 10000
  }
}'
```

**None**

```json
"auth": { "type": "none" }
```

**Basic**

```json
"auth": { "type": "basic", "username": "orders_app", "password": "secret" }
```

**Bearer token**

```json
"auth": { "type": "bearer", "token": "eyJhbGciOi..." }
```

**API key in a header**

```json
"auth": { "type": "apiKey", "in": "header", "name": "X-API-Key", "value": "abc123" }
```

**API key in the query string**

```json
"auth": { "type": "apiKey", "in": "query", "name": "api_key", "value": "abc123" }
```

**Custom headers**

```json
"auth": {
  "type": "custom",
  "headers": { "X-Client-Id": "chainline", "X-Tenant": "acme" }
}
```

**OAuth2 client credentials**

```json
"auth": {
  "type": "oauth2ClientCredentials",
  "tokenUrl": "https://auth.examplecorp.com/oauth/token",
  "clientId": "chainline",
  "clientSecret": "secret",
  "scope": "orders.read"
}
```

Database connections do not use those REST auth types. They use username and password. Snowflake can also use account, warehouse, role, and private key. Create a MySQL, SQL Server, or Snowflake connection with `"kind": "mysql"`, `"sqlserver"`, or `"snowflake"`.

Active Directory uses JNDI bind credentials on the connection. `"kind": "ad"`, `"jndi"`, or `"ldap"` all create an AD connection.

```json
{
  "id": "corp-ad",
  "name": "Corporate Active Directory",
  "kind": "ad",
  "config": {
    "providerUrl": "ldaps://ad.examplecorp.com:636",
    "baseDn": "DC=examplecorp,DC=com",
    "bindDn": "CN=chainline,OU=Service Accounts,DC=examplecorp,DC=com",
    "password": "replace-me",
    "authentication": "simple",
    "referral": "follow",
    "timeoutMs": 10000
  }
}
```

If `providerUrl` is omitted, the connector builds `ldap://host:port` or `ldaps://host:port` from `host`, `port`, and `ssl`.

### Other step inputs

REST step fields: `method`, `path`, `query`, `headers`, `body`, `contentType`, `timeoutMs`.

Database table step: `operation: "table"` with `action` `select`, `insert`, `update`, or `delete`, plus `name`, optional `schema`, `columns`, `where`, `values`, and `limit`. `update` and `delete` require `where`.

Table read:

```json
{
  "id": "findCustomer",
  "type": "mysql",
  "connectionId": "orders-mysql",
  "operation": "table",
  "table": {
    "action": "select",
    "name": "customers",
    "where": { "id": "{{input.customerId}}" },
    "limit": 1
  }
}
```

Stored procedure step: `operation: "procedure"` with `name`, optional `schema`, and `parameters` using `mode` `IN`, `OUT`, or `INOUT`.

```json
{
  "id": "createShipment",
  "type": "sqlserver",
  "connectionId": "erp-sqlserver",
  "operation": "procedure",
  "procedure": {
    "schema": "dbo",
    "name": "usp_CreateShipment",
    "parameters": [
      { "name": "OrderId", "mode": "IN", "value": "{{input.orderId}}" },
      { "name": "ShipmentId", "mode": "OUT", "sqlType": "VARCHAR" }
    ]
  }
}
```

Snowflake uses the same table and procedure shapes with `"type": "snowflake"`.

Active Directory JNDI step: `"type": "ad"` with `operation` `search`, `lookup`, `authenticate`, `add`, `modify`, `delete`, or `compare`.

Search a user and use the result in the next call:

```json
{
  "id": "findUser",
  "type": "ad",
  "connectionId": "corp-ad",
  "operation": "search",
  "baseDn": "OU=Users,DC=examplecorp,DC=com",
  "scope": "subtree",
  "filter": {
    "and": [
      { "attribute": "objectClass", "equals": "user" },
      { "attribute": "sAMAccountName", "equals": "{{input.username}}" }
    ]
  },
  "attributes": ["sAMAccountName", "mail", "displayName", "memberOf"]
}
```

A search stores `entries`, `count`, and `first`. The next step can read `{{steps.findUser.first.attributes.mail}}` or `{{steps.findUser.entries.0.dn}}`. Structured filters escape values such as `*`, `(`, and `)`.

Authenticate a user:

```json
{
  "id": "checkPassword",
  "type": "ad",
  "connectionId": "corp-ad",
  "operation": "authenticate",
  "principal": "{{input.username}}",
  "credentials": "{{input.password}}"
}
```

Lookup, add, modify, delete, and compare use `dn`. Modify takes a `modifications` array with `operation` `add`, `replace`, or `remove`.

Script step: `scriptId` and `args`. The script receives JSON on stdin:

```json
{
  "input": { "orderId": "1001" },
  "args": { "order": { "...": "from call 1" }, "customer": { "...": "from call 2" } },
  "steps": { "fetchOrder": { "...": "full call 1 result" } }
}
```

### Pause and resume

Pause and resume are request-body actions. Put `action` in the JSON body. Do not put pause or resume in the URL.

A run status is `running`, `paused`, `failed`, or `succeeded`. After every successful step the run stores a checkpoint: completed step outputs stay in `context.steps`, and `currentStepId` names the next step. Resume skips steps that already succeeded and continues from the paused or failed step.

Start a run from the body. Omit `async`, or set it to `false`, to wait for the run to finish. Set `"async": true` when you want the start call to return immediately so another request can pause the run.

```bash
curl -s http://127.0.0.1:43147/api/workflows/fulfill-order/runs \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "async": true, "input": { "orderId": "1001" } }'
```

The start response includes the new `id`. Use that value as `<runId>`.

Pause a running run. The current step is allowed to finish, then the run status becomes `paused`. While the pause is waiting for that step, the run shows `"pauseRequested": true`.

```bash
curl -s http://127.0.0.1:43147/api/runs/<runId> \
  -H 'Content-Type: application/json' \
  -d '{ "action": "pause" }'
```

Inspect the checkpoint:

```bash
curl -s http://127.0.0.1:43147/api/runs/<runId>
```

A paused run looks like this:

```json
{
  "id": "<runId>",
  "status": "paused",
  "currentStepId": "fetchCustomer",
  "failedStepId": null,
  "pauseRequested": false,
  "context": {
    "input": { "orderId": "1001" },
    "steps": {
      "fetchOrder": { "body": { "id": "1001", "customerId": "c-9" } }
    }
  }
}
```

Resume a paused or failed run from the body. Resume waits for the remaining steps unless `"async": true` is also set.

```bash
curl -s http://127.0.0.1:43147/api/runs/<runId> \
  -H 'Content-Type: application/json' \
  -d '{ "action": "resume" }'
```

The same actions can be sent with `runId` in the body:

```bash
curl -s http://127.0.0.1:43147/api/runs \
  -H 'Content-Type: application/json' \
  -d '{ "action": "pause", "runId": "<runId>" }'
```

```bash
curl -s http://127.0.0.1:43147/api/workflows/fulfill-order/runs \
  -H 'Content-Type: application/json' \
  -d '{ "action": "resume", "runId": "<runId>" }'
```

| Body | Where to POST | Result |
| --- | --- | --- |
| `{ "action": "start", "input": { ... } }` | `/api/workflows/{workflowId}/runs` | Starts a new run |
| `{ "action": "start", "async": true, "input": { ... } }` | `/api/workflows/{workflowId}/runs` | Starts a run and returns immediately |
| `{ "action": "pause" }` | `/api/runs/{runId}` | Pauses that run after the current step |
| `{ "action": "pause", "runId": "<runId>" }` | `/api/runs` or `/api/workflows/{workflowId}/runs` | Pauses the run named in the body |
| `{ "action": "resume" }` | `/api/runs/{runId}` | Resumes a paused or failed run |
| `{ "action": "resume", "runId": "<runId>" }` | `/api/runs` or `/api/workflows/{workflowId}/runs` | Resumes the run named in the body |
| `{ "action": "resume", "async": true }` | `/api/runs/{runId}` | Resumes and returns immediately |

The sample workflow `resume-gate` fails while the mock gate is closed. Close the gate, start the workflow, open the gate, then resume from the body. Resume reruns only `passGate`.

### Audit and secret trimming

Every run writes an audit trail to the database and to the application log. Read it with:

```bash
curl -s http://127.0.0.1:43147/api/audit/runs/<runId>
```

The trail includes:

- `run.start` with the run input
- `step.start` with the resolved step input
- `step.succeed`, `step.fail`, `step.retry`, `step.skip`, and `step.continue` with input and output
- `run.pause`, `run.paused`, `run.resume`, `run.succeed`, and `run.fail`
- connection, script, and workflow create, update, delete, and test events

Security-related values are trimmed before they are stored in the audit log, written to the application log, or returned by the run and audit APIs. That includes passwords, JNDI `credentials`, tokens, client secrets, private keys, API keys, cookies, and `Authorization` headers. A trimmed field is returned as an empty string with a matching `*Set: true` flag. Business fields such as `orderId` stay visible.

The engine still keeps the full checkpoint internally so pause and resume can continue the same run.

The sample MySQL, SQL Server, Snowflake, and Active Directory connections are templates. Set real hosts and passwords before running those workflows. The fulfillment, retry, and resume samples use the built-in mock REST endpoints and a local bash script.

## API

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/health` | Liveness |
| GET/POST | `/api/connections` | List or create connections |
| GET/PUT/DELETE | `/api/connections/{id}` | Read, update, or delete a connection |
| POST | `/api/connections/{id}/test` | Test a saved connection |
| GET/POST | `/api/scripts` | List or create scripts |
| GET/PUT/DELETE | `/api/scripts/{id}` | Read, update, or delete a script |
| GET/POST | `/api/workflows` | List or create workflows |
| GET/PUT/DELETE | `/api/workflows/{id}` | Read, update, or delete a workflow |
| POST | `/api/workflows/{id}/runs` | Start, pause, or resume a run from the body |
| GET | `/api/runs` | Recent runs |
| GET | `/api/runs/{id}` | Run state, checkpoints, and step output |
| POST | `/api/runs` | Pause or resume a run from the body |
| POST | `/api/runs/{id}` | Pause or resume that run from the body |
| GET | `/api/audit` | Recent audit events |
| GET | `/api/audit/runs/{runId}` | Audit events for one run |
