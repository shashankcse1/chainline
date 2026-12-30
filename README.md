# Chainline

Chainline is a Java microservice that runs configuration-defined integration chains. A workflow can mix REST calls, MySQL, SQL Server, Snowflake, Active Directory JNDI calls, bash or PowerShell scripts, files, SFTP, and object storage. Each step can read the run input or any earlier step output. No application code is required to add a new chain: connections, scripts, and workflows are JSON or YAML.

## Contents

- [What it does](#what-it-does)
- [Run locally](#run-locally)
- [Operator console](#operator-console)
- [Run on Kubernetes](#run-on-kubernetes)
- [Agent guide](#agent-guide)
- [Configuration model](#configuration-model)
- [Chaining and templates](#chaining-and-templates)
- [Connections and authentication](#connections-and-authentication)
- [Secrets from the environment](#secrets-from-the-environment)
- [Step types](#step-types)
- [Empty results](#empty-results)
- [Array responses and forEach](#array-responses-and-foreach)
- [Control flow](#control-flow)
- [If / else](#if--else)
- [Switch](#switch)
- [Try / catch / finally](#try--catch--finally)
- [Delay, while, wait, and timeout](#delay-while-wait-and-timeout)
- [Serial and parallel](#serial-and-parallel)
- [Data handling](#data-handling)
- [Input validation](#input-validation)
- [Inbound triggers](#inbound-triggers)
- [Caller response](#caller-response)
- [Conditions, retries, and circuit breaking](#conditions-retries-and-circuit-breaking)
- [Pause and resume](#pause-and-resume)
- [Audit and secret trimming](#audit-and-secret-trimming)
- [Security](#security)
- [Sample workflows](#sample-workflows)
- [API](#api)

## What it does

- REST connections with GET, POST, PUT, PATCH, DELETE, HEAD, and OPTIONS
- REST payloads: JSON, form posts, multipart file upload, and file download
- REST auth: none, basic, bearer, API key in a header or query string, custom headers, OAuth2 client credentials, OAuth2 refresh token, JWT bearer, mutual TLS, Azure AD, and managed identity
- GraphQL and SOAP/XML calls on a REST connection. A GraphQL HTTP 200 with an `errors` array fails the step unless `acceptGraphqlErrors` is true. A SOAP HTTP 200 with a `Fault` fails the step unless `acceptSoapFault` is true
- Database connections for MySQL, SQL Server, Snowflake, Oracle, and H2, with a JDBC connection pool per saved connection
- Active Directory connections over JNDI/LDAP, including search, lookup, authenticate, add, modify, delete, and compare
- File, SFTP, and object-storage connections
- Database steps for table select/insert/update/delete/upsert, bulk update, stored procedures, and a transaction around several SQL steps
- Bulk table inserts from an array of row objects
- Optional parameterized SQL `query` and `execute` operations
- Saved bash or PowerShell scripts, with step arguments passed as JSON on stdin
- Sequential chaining of any combination of those step types
- Control flow: `if`/`else`, `switch`, `try`/`catch`/`finally`, `delay`, `while`, and `wait` for an external callback
- Serial groups, parallel joins on worker threads, parallel `forEach`, and workflow-level `mode`
- Sub-workflows, nested `forEach`, and compensation
- Template mapping such as `{{input.orderId}}`, `{{steps.fetchOrder.body.customerId}}`, and `{{steps.search.body.0.id}}`
- Config-only `map` steps, `assert` rules, array helpers, chunking, REST or database pagination, and poll-until
- Input validation before a run starts, a whole-run timeout, and loop guards on `while` and nested workflows
- Array responses and nested `forEach` over arrays
- Optional `failOnEmpty` so HTTP 200 with an empty array can be tracked as a failed step
- Webhook triggers, with optional shared-secret or HMAC authentication
- Cancel a running or paused run
- A wait-step timeout
- Optional caller response: HTTP 200 with `success`, `failure`, a static value, or an `if`/`else` or `switch` body
- Connection secrets resolved from environment variables such as `${ORDERS_MYSQL_PASSWORD}`
- Checkpoints after every successful step
- Pause, resume, and cancel from the request body
- Resume of a paused or failed run that continues from the checkpoint and skips steps that already succeeded
- Retrigger of a successful run, which starts a new run with the stored input
- Retries with backoff, timeouts, and a per-connection circuit breaker
- An audit log for configuration changes, runs, step input and output, retries, pauses, resumes, retriggers, and compensation, with secrets trimmed

## Run locally

Java 21 and Maven are required.

```bash
mvn spring-boot:run
```

The service listens on port `43147`. Sample connections, scripts, and workflows load from `config/` when those ids are not already stored. Runtime state is stored in `./data/chainline`.

```bash
mvn test
curl -s http://127.0.0.1:43147/health
```

A healthy process returns `status` `ok`, `database` `up`, and `audit` `h2` or `mysql`.

Management calls under `/api`, except `/api/hooks`, require an API key. Set `CHAINLINE_API_KEY`, or read the generated key from `./data/api-key`. Send it as `Authorization: Bearer <key>` or `X-Chainline-Key: <key>`. `/health` stays open. `/mock` accepts loopback callers only.

Config files can be JSON or YAML: `connections.json`, `scripts.json`, `workflows.json`, or the same names with `.yml` / `.yaml`. After the first load, change a saved id through the API. Restarting the service does not overwrite an id that is already stored.

## Operator console

The Angular console manages connections, scripts, and workflows, then starts, pauses, resumes, retriggers, and inspects runs. A workflow page shows the step orchestration, the auto-retry settings, and recent runs with the failed step. A run page highlights the failed step, the attempt count, and each retry. Each step also shows the resolved endpoint and the payload that was passed, with secrets redacted. A successful run page has Retrigger, which starts a new run of the same workflow with the same input. The Failures page is a daily dashboard: failure counts by day, plus each failure reason with the failed step, workflow, and recent run ids. Connection Test and Dry run write their result under the connections table, so scroll down if the table is long.

```bash
cd ui
npm install
npm start
```

The console listens on port `43148` and proxies `/api`, `/health`, and `/mock` to the service on `43147`. Save the API key in the console before loading catalog data. A production build is copied into the service image, so the same pages are served from the service port after `./k8s/deploy.sh`.

## Run on Kubernetes

Chainline runs as one replica. The H2 state file lives on a volume mounted at `/app/data`. The image includes the Angular console, the sample catalog, bash, and Python 3.

```bash
./k8s/deploy.sh
kubectl -n chainline port-forward svc/chainline 43147:43147
```

`k8s/deploy.sh` builds `chainline:0.1.0`, creates the `chainline` secret when it is missing, and applies the manifests in `k8s/`. Read the API key with:

```bash
kubectl -n chainline get secret chainline -o jsonpath='{.data.api-key}' | base64 -d
```

Set `CHAINLINE_API_KEY` in the secret before the first start if you want to choose the key yourself. Keep the replica count at 1. A second pod cannot open the same H2 file. The packaged deployment stores audit events in that H2 file. Set `CHAINLINE_AUDIT_JDBC_URL`, `CHAINLINE_AUDIT_USERNAME`, and `CHAINLINE_AUDIT_PASSWORD` on the container when audit should go to MySQL.

## Agent guide

Use this loop when a program, rather than a person, is driving Chainline.

1. Read `GET /api/schema` for connection kinds, step types, auth types, and the error shape.
2. Create connections, then scripts, then the workflow. Save checks step ids, types, and required fields. It does not require the referenced connection to exist yet.
3. `POST /api/workflows/validate` with the definition, or `POST /api/workflows/{id}/validate` for a saved workflow. The response is `{ "valid": true|false, "errors": [ { "stepId", "field", "message" } ] }`. This check also confirms that connections, scripts, and nested workflows exist.
4. `POST /api/workflows/{id}/dry-run` with `{ "input": { ... } }`. The plan resolves templates it can, leaves unresolved `{{...}}` tokens in place, and does not call connectors or store a run.
5. Start with `POST /api/workflows/{id}/runs` and `{ "action": "start", "input": { ... }, "idempotencyKey": "..." }`. Repeating the same key returns the existing run.
6. Poll `GET /api/runs/{id}` until `status` is `succeeded`, `failed`, `paused`, or `cancelled`.
7. Read `GET /api/audit/runs/{id}` for the redacted trail.

Send the API key as `Authorization: Bearer <key>` or `X-Chainline-Key`. Errors look like `{ "error", "code", "retryable", "details" }`. A saved secret is returned empty, with a matching `<field>Set` flag. Send a blank secret on update to keep the stored value.

```bash
curl -s http://127.0.0.1:43147/api/schema \
  -H "Authorization: Bearer $(cat ./data/api-key)"

curl -s http://127.0.0.1:43147/api/workflows/fulfill-order/dry-run \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -d '{ "input": { "orderId": "1001" } }'
```

Useful service settings in `application.yml`:

| Setting | Default | Purpose |
| --- | --- | --- |
| `chainline.max-steps` | `50` | Maximum declared steps, including nested branch, loop, and parallel steps |
| `chainline.default-max-attempts` | `3` | Default retry count |
| `chainline.default-backoff-ms` | `400` | Default retry backoff |
| `chainline.max-delay-ms` | `86400000` | Longest single delay, 24 hours by default |
| `chainline.thread-pool-size` | `32` | Maximum connector calls that can run at the same time |
| `chainline.api-auth-enabled` | `true` | Requires an API key on management and run endpoints |
| `chainline.api-key` | empty | API key. If empty, Chainline writes one to `./data/api-key`. `CHAINLINE_API_KEY` overrides it |
| `chainline.audit.url` | empty | MySQL JDBC URL for audit events. `CHAINLINE_AUDIT_JDBC_URL` overrides it. Empty keeps audit in H2 |

## Configuration model

There are three separate configs:

1. **Connection** — where and how to connect, including authentication.
2. **Workflow** — the chain: which calls run, in which order, and how data moves between them.
3. **Run input** — the payload for one execution, for example `{ "orderId": "1001" }`.

Edit the files in `config/`, or call the API. Secrets in connection configs are omitted from read responses. Send a blank secret on update to keep the stored value.

A workflow definition looks like this:

```json
{
  "id": "fulfill-order",
  "name": "Fulfill order",
  "definition": {
    "resilience": { "maxAttempts": 3, "backoffMs": 200, "backoffMultiplier": 2 },
    "steps": [ ]
  }
}
```

Optional definition fields: `mode`, `maxConcurrency`, `resilience`, `trigger`, `compensate`, `response`, `input`, and `timeoutMs`. `mode` is `serial` by default. `"mode": "parallel"` runs the top-level steps together. `input` validates the run payload before the first step. `timeoutMs` fails the whole run if it is still going after that many milliseconds.

Every step needs an `id`. Connector steps also need `type` and `connectionId`. An `if`/`else` step can use `"type": "if"` or just `if` / `then` / `else`. A `switch` step can use `"type": "switch"` or just `switch` / `cases` / `default`. Other control-flow and data steps use `type` values such as `serial`, `parallel`, `workflow`, `map`, `set`, `paginate`, `poll`, `try`, `delay`, `while`, `wait`, `filter`, `flatten`, `groupBy`, `aggregate`, `chunk`, and `transaction`. A `forEach` step needs `forEach` and nested `steps`. A `forEach` step can also set `"mode": "parallel"`.

## Chaining and templates

Chaining is the ordered `steps` list on a workflow. A step can be one connector call, a loop, a branch, a parallel join, a sub-workflow, or a data step. The run starts with the JSON you POST as `input`. After a step succeeds, its result is stored under `steps.<stepId>`, and later steps read those values with `{{...}}` templates.

Start a run like this. `action` belongs in the body:

```bash
curl -s http://127.0.0.1:43147/api/workflows/fulfill-order/runs \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -d '{ "action": "start", "input": { "orderId": "1001" } }'
```

That `input` object is available to every step as `{{input.orderId}}`.

You can mix any order: REST → Active Directory → MySQL → script → Snowflake → REST. A later step can reference an earlier step id, including a child id from an `if`, `switch`, `parallel`, or sub-workflow step.

### Template rules

| Template | Result |
| --- | --- |
| `{{input.orderId}}` | Run input field |
| `{{steps.fetchOrder.body.customerId}}` | Field from an earlier REST body |
| `{{steps.findCustomer.rows.0.email}}` | First database row |
| `{{steps.search.body.0.id}}` | First element of an array body |
| `{{steps.findUser.first.attributes.mail}}` | First Active Directory match |
| `{{steps.buildShipment.output.orderId}}` | Parsed script stdout |
| `{{steps.lookups.fetchOrder.body.id}}` | Child result from a parallel join |
| `{{steps.shape.orderId}}` | Field from a `map` step |
| `{{steps.allRows.items.0.id}}` | First collected pagination item |
| `{{item.id}}`, `{{index}}`, `{{person.id}}` | Current `forEach` item, index, or `as` alias |
| `{{page.cursor}}`, `{{page.index}}`, `{{page.offset}}` | Current pagination page |
| `{{vars.orderId}}` | Local variable declared on the workflow or written by a `set` step |
| `{{run.status}}`, `{{run.error}}`, `{{run.id}}` | Run status, error, and id on a caller `response` |
| `"{{steps.search.body}}"` | The whole array or object, when the template is the entire value |

When `{{...}}` is the entire string, Chainline keeps the original JSON type: object, array, number, or boolean. When the template sits inside other text, such as `/orders/{{input.orderId}}`, the value is inserted as text.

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

### Output shapes

A REST step stores:

```json
{
  "status": 200,
  "headers": { "content-type": "application/json" },
  "body": { "id": "1001", "customerId": "c-9", "total": 128.4 }
}
```

If the HTTP body is an array, `body` is that array.

A database select stores `rows` and `rowCount`. An insert, update, or delete stores `updateCount`. A bulk insert also stores `rowCount`. A stored procedure stores `out` parameters and any result-set `rows`.

A script stores `exitCode`, `stdout`, `stderr`, and parsed JSON under `output`.

An Active Directory search stores `entries`, `count`, and `first`.

A `forEach` step stores `count`, `completed`, and `results`.

An `if` step stores `branch` (`then` or `else`) and `steps`. A `switch` step also stores `on`. A `serial` step stores `mode` and `steps`. A `parallel` step stores `mode` plus one field per child step id. A `map` step stores the resolved `value`. A `paginate` step stores `pages`, `count`, and `items`. A `poll` step stores the last call output plus `attempts`. A `workflow` step stores `workflowId`, mapped `input`, and child `steps`. A `forEach` step also stores `mode`.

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

## Connections and authentication

Authentication lives on the **connection**, not on each step. Every step that uses that `connectionId` gets the same auth.

| Kind | Auth |
| --- | --- |
| `rest` | `auth.type`: `none`, `basic`, `bearer`, `apiKey`, `custom`, `oauth2ClientCredentials`, `oauth2RefreshToken`, `jwtBearer`, `azureAd`, `azureManagedIdentity`. Optional `tls` for mutual TLS. |
| `mysql`, `sqlserver`, `snowflake`, `oracle`, `h2` | `username` and `password`. Snowflake can also use `account`, `warehouse`, `role`, and `privateKey`. Oracle uses `host` plus `service` or `sid`. H2 can use `jdbcUrl` or `database`. |
| `ad` | JNDI bind with `bindDn` or `username`, plus `password` |
| `script` | Local runtime only: `bash` or `powershell` |
| `file` | Local directory `root`. Paths stay inside that root. |
| `sftp` | `host`, `port`, `username`, and `password` or `privateKey`. Host-key checking is on by default and needs `knownHosts`. Optional `root` keeps paths inside that directory |
| `storage`, `blob`, `s3` | REST `baseUrl` plus the same REST auth options |

Create a REST connection:

```bash
curl -s http://127.0.0.1:43147/api/connections \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -d '{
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

**OAuth2 refresh token**

```json
"auth": {
  "type": "oauth2RefreshToken",
  "tokenUrl": "https://auth.examplecorp.com/oauth/token",
  "clientId": "chainline",
  "clientSecret": "secret",
  "refreshToken": "${ORDERS_REFRESH_TOKEN}",
  "scope": "orders.read"
}
```

Chainline POSTs `grant_type=refresh_token` and uses the returned `access_token`.

**JWT bearer**

```json
"auth": {
  "type": "jwtBearer",
  "tokenUrl": "https://auth.examplecorp.com/oauth/token",
  "issuer": "chainline",
  "subject": "chainline",
  "audience": "https://auth.examplecorp.com/oauth/token",
  "algorithm": "HS256",
  "signingKey": "${ORDERS_JWT_SIGNING_KEY}",
  "scope": "orders.read"
}
```

Chainline signs a JWT and POSTs `grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer`. `HS256` uses `signingKey` or `clientSecret`. `RS256` uses `privateKey`.

**Azure AD client credentials**

```json
"auth": {
  "type": "azureAd",
  "tenantId": "00000000-0000-0000-0000-000000000000",
  "clientId": "chainline",
  "clientSecret": "secret",
  "scope": "https://graph.microsoft.com/.default"
}
```

`tokenUrl` is optional. When it is omitted, Chainline uses `https://login.microsoftonline.com/{tenantId}/oauth2/v2.0/token`.

**Azure managed identity**

```json
"auth": {
  "type": "azureManagedIdentity",
  "resource": "https://management.azure.com/",
  "clientId": "optional-user-assigned-id"
}
```

On Azure this calls the instance metadata endpoint. For a local test, set `tokenUrl` to a mock that returns `access_token`.

**Mutual TLS**

```json
"tls": {
  "keystore": "/etc/chainline/client.p12",
  "keystorePassword": "${CLIENT_KEYSTORE_PASSWORD}",
  "keystoreType": "PKCS12",
  "truststore": "/etc/chainline/trust.p12",
  "truststorePassword": "${CLIENT_TRUSTSTORE_PASSWORD}"
}
```

REST connection fields: `baseUrl`, `auth`, `defaultHeaders`, `defaultQuery`, `timeoutMs`, `healthPath`, and optional `tls`.

Database connections keep a JDBC pool. `poolSize` defaults to `5`, and `minimumIdle` defaults to `1`. Updating or deleting the connection closes that pool.

### Database connections

```json
{
  "id": "orders-mysql",
  "kind": "mysql",
  "config": {
    "host": "127.0.0.1",
    "port": 3306,
    "database": "orders",
    "username": "orders_app",
    "password": "${ORDERS_MYSQL_PASSWORD}",
    "ssl": false,
    "timeoutMs": 10000
  }
}
```

SQL Server uses `"kind": "sqlserver"` or `"mssql"`, default port `1433`, and `ssl` defaulting to true. Snowflake uses `"kind": "snowflake"` with `account`, `warehouse`, `database`, `schema`, `role`, `username`, and `password` or `privateKey`. Any database connection can also set a full `jdbcUrl`.

Test a saved connection with `POST /api/connections/{id}/test`.

### Active Directory connections

Active Directory uses JNDI bind credentials on the connection. `"kind": "ad"`, `"jndi"`, or `"ldap"` all create an AD connection. The saved kind is `ad`.

```json
{
  "id": "corp-ad",
  "name": "Corporate Active Directory",
  "kind": "ad",
  "config": {
    "providerUrl": "ldaps://ad.examplecorp.com:636",
    "baseDn": "DC=examplecorp,DC=com",
    "bindDn": "CN=chainline,OU=Service Accounts,DC=examplecorp,DC=com",
    "password": "${CORP_AD_PASSWORD}",
    "authentication": "simple",
    "referral": "follow",
    "timeoutMs": 10000,
    "connectTimeoutMs": 10000,
    "sizeLimit": 100
  }
}
```

| Field | Purpose |
| --- | --- |
| `providerUrl` | Full `ldap://` or `ldaps://` URL. If omitted, the connector builds it from `host`, `port`, and `ssl`. |
| `host`, `port`, `ssl` | Used when `providerUrl` is omitted. `ssl: true` uses port `636` and `ldaps://`. |
| `baseDn` | Default search base. A step can override it with its own `baseDn`. |
| `bindDn` or `username` | Bind identity for the service account. |
| `password` | Bind password. Read responses trim this value. |
| `authentication` | `simple` (default) or `none` for an anonymous bind. |
| `referral` | JNDI referral handling. Default `follow`. |
| `timeoutMs` | Read timeout. Default is the service timeout. |
| `connectTimeoutMs` | Connect timeout. Defaults to `timeoutMs`. |
| `sizeLimit` | Default search size limit. Default `100`. |

Test a saved AD connection with `POST /api/connections/corp-ad/test`. The test binds and, when `baseDn` is set, reads that entry.

## Secrets from the environment

Connection passwords, tokens, and other config strings can reference process environment variables:

```json
"password": "${ORDERS_MYSQL_PASSWORD}"
```

```json
"auth": { "type": "bearer", "token": "${ORDERS_API_TOKEN}" }
```

`${NAME}` is replaced from the environment when the connection is used or tested. The stored config keeps the placeholder. Read APIs and audit logs still trim secret fields. A missing variable resolves to an empty string.

The sample `orders-mysql` connection uses `${ORDERS_MYSQL_PASSWORD}`. Export that variable before running `mysql-table-lookup`.

## Step types

| Type | Needs | Purpose |
| --- | --- | --- |
| `rest` | `connectionId` | HTTP call |
| `graphql` | `connectionId`, `graphql` | GraphQL POST |
| `soap` | `connectionId`, `body` | SOAP/XML POST |
| `mysql`, `sqlserver`, `snowflake`, `h2`, `database` | `connectionId` | Table, procedure, or SQL |
| `ad`, `jndi`, `ldap` | `connectionId` | Active Directory JNDI call |
| `script` | `connectionId`, `scriptId` | bash or PowerShell |
| `file`, `sftp`, `storage` | `connectionId`, `operation`, `path` | Read, write, list, or delete |
| `if` | `if` or `when`, plus `then` / `else` | Choose one branch |
| `switch` | `switch` or `on`, `cases`, optional `default` | Choose one case |
| `try` | `try`, optional `catch` and `finally` | Catch a failed child without failing the run |
| `set` | `variables` | Write local variables onto the run |
| `delay` | `delayMs`, seconds, minutes, hours, `delay`, or `until` | Wait, then continue |
| `while` | `while` or `until`, nested `steps` | Repeat until the condition is false |
| `wait` | none | Pause until an external callback |
| `serial` | nested `steps` | Run children one after another as one group |
| `parallel` | nested `steps` | Run independent children on worker threads, then join |
| `workflow` | `workflowId` | Run another workflow as one step |
| `map` | `value` | Reshape JSON from templates |
| `filter`, `flatten`, `groupBy`, `aggregate`, `chunk` | `items` | Array helpers |
| `transaction` | `connectionId`, nested SQL `steps` | Commit or roll back several SQL steps together |
| `paginate` | `connectionId`, `items` | Follow pages until done |
| `poll` | `connectionId`, `until` | Repeat a call until a condition matches |
| `forEach` | `forEach` and nested `steps` | Run inner steps once per array item, serial by default |

Common step fields: `id`, `type`, `connectionId`, `when`, `timeoutMs`, `failOnEmpty`, `assert`, `compensate`, `continueOnError`, and `resilience`.

### REST

REST step fields: `method`, `path`, `query`, `headers`, `body`, `form`, `multipart`, `download`, `contentType`, `timeoutMs`, `acceptErrorStatus`, `failOnEmpty`.

`body` can be an object, an array, or a template that resolves to either. By default, a status outside 200-299 fails the step. Set `"acceptErrorStatus": true` to keep that response as a successful step.

**Form post**

```json
{
  "id": "submitOrder",
  "type": "rest",
  "connectionId": "local-mock",
  "method": "POST",
  "path": "/mock/form",
  "form": { "orderId": "{{input.orderId}}" }
}
```

**Multipart upload**

```json
{
  "id": "uploadInvoice",
  "type": "rest",
  "connectionId": "orders-api",
  "method": "POST",
  "path": "/invoices",
  "multipart": {
    "fields": { "orderId": "{{input.orderId}}" },
    "files": [
      { "name": "file", "filename": "invoice.txt", "contentType": "text/plain", "content": "{{steps.readInvoice.content}}" }
    ]
  }
}
```

**File download**

```json
{
  "id": "downloadInvoice",
  "type": "rest",
  "connectionId": "orders-api",
  "method": "GET",
  "path": "/invoices/{{input.orderId}}",
  "download": true
}
```

A download stores `status`, `headers`, `size`, `contentType`, and `base64`.

XML responses, including SOAP, are parsed into JSON under `body`. The original text stays in `raw`.

### Database

Database table step: `operation: "table"` with `action` `select`, `insert`, `update`, `upsert`, or `delete`, plus `name`, optional `schema`, `columns`, `where`, `values`, `keys`, and `limit`. `update` and `delete` require `where`, unless `update` receives a `values` array and `keys` for a bulk update. `upsert` requires `keys`.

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

`where` can be an object of equality checks, or an array of clauses with `column`, `op`, and `value`. Supported operators: `=`, `!=`, `>`, `<`, `>=`, `<=`, `like`, and `in`. An `in` value is an array.

Insert one row with a `values` object, or many rows with a `values` array. See [Bulk database writes](#bulk-database-writes).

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

Snowflake uses the same table and procedure shapes with `"type": "snowflake"`. Parameterized SQL uses `operation: "query"` or `"execute"` with `sql` and `params`. H2 uses `"type": "h2"` and is useful for local checks.

**Upsert**

```json
{
  "id": "saveOrder",
  "type": "mysql",
  "connectionId": "orders-mysql",
  "operation": "table",
  "table": {
    "action": "upsert",
    "name": "orders",
    "keys": ["id"],
    "values": { "id": "{{input.orderId}}", "status": "open" }
  }
}
```

MySQL and H2 use `INSERT ... ON DUPLICATE KEY UPDATE`. SQL Server and Snowflake use `MERGE`.

**Bulk update**

```json
{
  "id": "markPaid",
  "type": "mysql",
  "connectionId": "orders-mysql",
  "operation": "table",
  "table": {
    "action": "update",
    "name": "orders",
    "keys": ["id"],
    "values": [
      { "id": "1001", "status": "paid" },
      { "id": "1002", "status": "paid" }
    ]
  }
}
```

### Active Directory JNDI steps

An AD step uses `"type": "ad"`, `"jndi"`, or `"ldap"` and a `connectionId` that points at an `ad` connection. `operation` is `search`, `lookup`, `authenticate`, `add`, `modify`, `delete`, or `compare`. Aliases: `read` for lookup, `bind` for authenticate, `create` for add, and `update` for modify.

The Java connector is `com.chainline.connector.JndiConnector`. It opens a JNDI `DirContext` with `com.sun.jndi.ldap.LdapCtxFactory`, runs the operation, and returns JSON for later steps. `com.chainline.connector.LdapFilters` builds and escapes search filters.

#### Search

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
  "attributes": ["sAMAccountName", "mail", "displayName", "memberOf"],
  "sizeLimit": 5
}
```

| Field | Purpose |
| --- | --- |
| `baseDn` | Search base. Defaults to the connection `baseDn`. |
| `scope` | `subtree` (default), `one` / `onelevel`, or `object` / `base`. |
| `filter` | Structured object. Default `(objectClass=*)`. Raw filter strings are rejected so values stay escaped. |
| `attributes` | Attributes to return. Omit to return every attribute. |
| `sizeLimit` | Maximum entries. Defaults to the connection `sizeLimit`. |
| `timeoutMs` | Search time limit. |

A search stores this shape:

```json
{
  "filter": "(&(objectClass=user)(sAMAccountName=riley.chen))",
  "baseDn": "OU=Users,DC=examplecorp,DC=com",
  "count": 1,
  "entries": [
    {
      "dn": "CN=Riley Chen,OU=Users,DC=examplecorp,DC=com",
      "attributes": {
        "sAMAccountName": "riley.chen",
        "mail": "riley.chen@examplecorp.com",
        "displayName": "Riley Chen"
      }
    }
  ],
  "first": {
    "dn": "CN=Riley Chen,OU=Users,DC=examplecorp,DC=com",
    "attributes": {
      "sAMAccountName": "riley.chen",
      "mail": "riley.chen@examplecorp.com"
    }
  }
}
```

The next step can read `{{steps.findUser.first.attributes.mail}}` or `{{steps.findUser.entries.0.dn}}`. A single-valued attribute is stored as a string. A multi-valued attribute is stored as an array. Use `forEach` with `"forEach": "{{steps.findUser.entries}}"` to process every match.

An `if` step can update when that search finds a user and create when it does not:

```json
{
  "id": "upsertUser",
  "if": { "path": "steps.findUser.first.dn", "truthy": true },
  "then": [
    {
      "id": "updateUser",
      "type": "ad",
      "connectionId": "corp-ad",
      "operation": "modify",
      "dn": "{{steps.findUser.first.dn}}",
      "modifications": [
        { "operation": "replace", "attribute": "mail", "value": "{{input.mail}}" }
      ]
    }
  ],
  "else": [
    {
      "id": "createUser",
      "type": "ad",
      "connectionId": "corp-ad",
      "operation": "add",
      "dn": "CN={{input.displayName}},OU=Users,DC=examplecorp,DC=com",
      "attributes": {
        "objectClass": ["top", "person", "organizationalPerson", "user"],
        "cn": "{{input.displayName}}",
        "sAMAccountName": "{{input.username}}",
        "mail": "{{input.mail}}"
      }
    }
  ]
}
```

#### Filters

Structured filters escape `*`, `(`, `)`, `\`, and NUL in values.

| Filter | LDAP result |
| --- | --- |
| `{ "attribute": "sAMAccountName", "equals": "riley.chen" }` | `(sAMAccountName=riley.chen)` |
| `{ "attribute": "mail", "present": true }` | `(mail=*)` |
| `{ "attribute": "cn", "contains": "Riley" }` | `(cn=*Riley*)` |
| `{ "attribute": "cn", "startsWith": "Riley" }` | `(cn=Riley*)` |
| `{ "attribute": "cn", "endsWith": "Chen" }` | `(cn=*Chen)` |
| `{ "and": [ ... ] }` | `(&( ... ))` |
| `{ "or": [ ... ] }` | `(\|( ... ))` |
| `{ "not": { ... } }` | `(!( ... ))` |

Use the structured form for every search. The connector escapes `*`, `(`, `)`, `\`, and NUL in the values, including values that come from run input.

#### Lookup

```json
{
  "id": "readUser",
  "type": "ad",
  "connectionId": "corp-ad",
  "operation": "lookup",
  "dn": "{{steps.findUser.first.dn}}",
  "attributes": ["mail", "memberOf"]
}
```

Lookup stores `{ "dn": "...", "attributes": { ... } }`.

#### Authenticate

```json
{
  "id": "checkPassword",
  "type": "ad",
  "connectionId": "corp-ad",
  "operation": "authenticate",
  "principal": "{{input.userDn}}",
  "credentials": "{{input.password}}"
}
```

`principal` can also be `dn` or `username`. `credentials` can also be `password`. A successful bind stores `{ "authenticated": true, "principal": "..." }`. A failed bind fails the step unless `"acceptInvalidCredentials": true`, in which case the step succeeds with `"authenticated": false`. Audit logs and run APIs trim `credentials`.

#### Add, modify, delete, and compare

```json
{
  "id": "createUser",
  "type": "ad",
  "connectionId": "corp-ad",
  "operation": "add",
  "dn": "CN=Riley Chen,OU=Users,DC=examplecorp,DC=com",
  "attributes": {
    "objectClass": ["top", "person", "organizationalPerson", "user"],
    "cn": "Riley Chen",
    "sn": "Chen",
    "sAMAccountName": "riley.chen",
    "userPrincipalName": "riley.chen@examplecorp.com"
  }
}
```

Modify attributes with `operation` `add`, `replace`, or `remove`:

```json
{
  "id": "updateMail",
  "type": "ad",
  "connectionId": "corp-ad",
  "operation": "modify",
  "dn": "CN=Riley Chen,OU=Users,DC=examplecorp,DC=com",
  "modifications": [
    { "operation": "replace", "attribute": "mail", "value": "riley.chen@examplecorp.com" }
  ]
}
```

Delete and compare use `dn`. Compare also needs `attribute` and `value`. Add stores `created: true`. Modify stores `modified: true`. Delete stores `deleted: true`. Compare stores `matched: true` or `false`.

### GraphQL and SOAP

A GraphQL step uses a REST connection. Chainline POSTs `{ "query", "variables" }` unless the step already has `body`. If the response body has a non-empty `errors` array, the step fails with `GraphQL errors`. Set `"acceptGraphqlErrors": true` to keep that response as a successful step.

```json
{
  "id": "lookupOrder",
  "type": "graphql",
  "connectionId": "local-mock",
  "path": "/mock/graphql",
  "graphql": "query($id: ID!) { order(id: $id) { status } }",
  "variables": { "id": "{{input.orderId}}" }
}
```

A SOAP step POSTs XML and parses the XML response. If the HTTP 200 body contains a SOAP `Fault`, the step fails with `SOAP Fault`. Set `"acceptSoapFault": true` to keep that response as a successful step.

```json
{
  "id": "submitSoap",
  "type": "soap",
  "connectionId": "local-mock",
  "path": "/mock/soap",
  "soapAction": "SubmitOrder",
  "body": "<Envelope><Body><OrderId>{{input.orderId}}</OrderId></Body></Envelope>"
}
```

### File, SFTP, and object storage

`operation` is `read`, `write`, `list`, or `delete`. `write` accepts `content` as text or JSON, or `base64` for bytes.

```json
{
  "id": "saveOrderFile",
  "type": "file",
  "connectionId": "local-files",
  "operation": "write",
  "path": "orders/{{input.orderId}}.json",
  "content": { "orderId": "{{input.orderId}}" }
}
```

SFTP uses the same step shape with `"type": "sftp"`. The connection checks the server host key by default. Set `knownHosts` to a known-hosts file. Set `strictHostKeyChecking` to `false` only when that check must be turned off. If `root` is set, the step `path` must stay inside that directory. Object storage uses `"type": "storage"` and sends GET, PUT, or DELETE to the connection `baseUrl`.

### Script steps

A script step uses `scriptId` and `args`. Create a script with `runtime` `bash` or `powershell`, `source`, and optional `timeoutMs`. The script receives JSON on stdin:

```json
{
  "input": { "orderId": "1001" },
  "args": { "order": { "...": "from call 1" }, "customer": { "...": "from call 2" } },
  "steps": { "fetchOrder": { "...": "full call 1 result" } }
}
```

Print JSON on stdout when a later step should read `{{steps.buildShipment.output.orderId}}`. A non-zero exit code fails the step.

## Empty results

Some APIs return HTTP 200 with an empty array. By default that is a successful step. Set `failOnEmpty` on the step when an empty result should fail the run, retry, and stay at that checkpoint.

```json
{
  "id": "search",
  "type": "rest",
  "connectionId": "local-mock",
  "method": "GET",
  "path": "/mock/search",
  "query": { "q": "{{input.q}}" },
  "failOnEmpty": true
}
```

`failOnEmpty: true` looks for an array on the step output: the body itself, then `body.value`, `body.items`, `body.data`, `rows`, `entries`, or `output`. Point at a nested array when needed:

```json
"failOnEmpty": { "path": "body.items", "minCount": 1 }
```

You can also pass a path string, such as `"failOnEmpty": "rows"` for a database select or `"failOnEmpty": "entries"` for an Active Directory search. An empty array fails the step with `Empty result at body` (or the configured path). The HTTP 200 payload is still stored on the failed step. Resume reruns only that failed step.

The sample workflow `empty-search` fails when `/mock/search` returns `[]`:

```bash
curl -s http://127.0.0.1:43147/api/workflows/empty-search/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "q": "missing" } }'
```

## Array responses and forEach

A REST body, database `rows`, or Active Directory `entries` can be an array. Later steps can:

- keep the whole array: `"body": "{{steps.search.body}}"`
- read one element: `{{steps.search.body.0.id}}` or `{{steps.findCustomer.rows.0.email}}`
- run the next calls once per item with `forEach`

```json
{
  "id": "notifyEach",
  "forEach": "{{steps.search.body}}",
  "as": "person",
  "steps": [
    {
      "id": "notify",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "POST",
      "path": "/mock/shipments",
      "body": {
        "orderId": "{{person.id}}",
        "customerEmail": "{{person.name}}"
      }
    }
  ]
}
```

Inside the loop, `{{item}}` and `{{index}}` are also available. `as` sets the item name, here `person`. Inner steps can also read earlier top-level outputs such as `{{steps.search.body.0.id}}`.

The `forEach` step stores:

```json
{
  "count": 2,
  "completed": 2,
  "results": [
    {
      "index": 0,
      "item": { "id": "riley.chen", "name": "Riley Chen" },
      "steps": {
        "notify": { "body": { "shipmentId": "shp-riley.chen" } }
      }
    }
  ]
}
```

A later step can read `{{steps.notifyEach.results.0.steps.notify.body.shipmentId}}`. Inner step runs are also stored on the run as `notifyEach[0].notify`.

A `forEach` step can contain another `forEach`. The inner loop uses its own `as` alias. The sample `nested-notify` walks `input.groups`, then each group's `people`.

If a `forEach` run fails or pauses, resume continues from the unfinished item and skips inner steps that already succeeded. Set `failOnEmpty: true` on the `forEach` step to fail when the array is empty. `when` can skip the whole loop.

The sample workflow `array-notify` searches `/mock/search?q=all`, then posts one shipment per result:

```bash
curl -s http://127.0.0.1:43147/api/workflows/array-notify/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "q": "all" } }'
```

```bash
curl -s http://127.0.0.1:43147/api/workflows/nested-notify/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "groups": [ { "people": [ { "id": "p-1", "name": "Riley" }, { "id": "p-2", "name": "Morgan" } ] } ] } }'
```

## Control flow

Chainline supports `if`/`else` and `switch` as workflow steps. A step can branch with `type: "if"` or with `if` / `then` / `else`. A step can route with `type: "switch"` or with `switch` / `cases` / `default`.

`when` on a normal connector step still skips that one step. Nested steps can themselves be connector calls, loops, maps, or other control-flow steps.

### If / else

Use `if`/`else` when one path should update and the other should create, or when any later calls depend on a condition.

```json
{
  "id": "upsert",
  "if": { "path": "steps.search.body.0.id", "truthy": true },
  "then": [
    {
      "id": "updatePerson",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "POST",
      "path": "/mock/shipments",
      "body": { "orderId": "update" }
    }
  ],
  "else": [
    {
      "id": "createPerson",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "POST",
      "path": "/mock/shipments",
      "body": { "orderId": "create" }
    }
  ]
}
```

`if` and `when` use the same rules as a skip condition: `equals`, `notEquals`, `truthy`, and `exists`. `"type": "if"` is optional when `then` or `else` is present. You can also write `"type": "if"` with `"when"`. The unused branch is left out of the run.

| Field | Purpose |
| --- | --- |
| `if` or `when` | Condition. True runs `then`. False runs `else`. |
| `then` | Steps to run when the condition matches |
| `else` | Steps to run when the condition does not match |

The step output stores `branch` as `then` or `else`, plus the branch step results:

```json
{
  "branch": "then",
  "steps": {
    "updatePerson": { "body": { "shipmentId": "shp-update" } }
  }
}
```

Later steps can read `{{steps.updatePerson.body.shipmentId}}` or `{{steps.upsert.steps.updatePerson.body.shipmentId}}`. Inner runs are stored as `upsert.then.updatePerson`.

### Switch

Use `switch` when one value should choose among several paths.

```json
{
  "id": "route",
  "switch": "{{input.status}}",
  "cases": [
    {
      "equals": "open",
      "steps": [
        {
          "id": "openPath",
          "type": "rest",
          "connectionId": "local-mock",
          "method": "GET",
          "path": "/mock/status",
          "query": { "value": "open" }
        }
      ]
    },
    {
      "in": ["closed", "done"],
      "steps": [
        {
          "id": "closedPath",
          "type": "rest",
          "connectionId": "local-mock",
          "method": "GET",
          "path": "/mock/status",
          "query": { "value": "closed" }
        }
      ]
    }
  ],
  "default": [
    {
      "id": "defaultPath",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "GET",
      "path": "/mock/status",
      "query": { "value": "other" }
    }
  ]
}
```

| Field | Purpose |
| --- | --- |
| `switch` or `on` | Value to match. A template such as `{{input.status}}`, or a path such as `input.status` |
| `cases` | Ordered list of matches. Each case uses `equals`, `in`, or `when`, plus `steps` |
| `default` | Steps to run when no case matches |

`"type": "switch"` is optional when `cases` is present. Cases are checked in order. If no case matches, `default` runs.

The step output stores `on`, `branch`, and the chosen case steps. Later steps can read `{{steps.openPath.body.status}}` or `{{steps.route.steps.openPath.body.status}}`.

The samples `if-else`, `switch-route`, and `branch-and-switch` show these branches:

```bash
curl -s http://127.0.0.1:43147/api/workflows/if-else/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "q": "riley.chen" } }'
```

`q=riley.chen` takes `then` and creates shipment `shp-riley.chen`. `q=missing` takes `else` and creates shipment `shp-missing`. The run view stores `"branch": "then"` or `"branch": "else"` on `steps.upsert`.

```bash
curl -s http://127.0.0.1:43147/api/workflows/switch-route/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "status": "open" } }'
```

`switch-route` also maps the caller response: `open` returns `"success"`, `closed` or `done` returns `"closed"`, and any other status returns `"failure"`. All three still use HTTP 200.

The sample `branch-and-switch` searches, updates or creates, then routes on `input.status`:

```bash
curl -s http://127.0.0.1:43147/api/workflows/branch-and-switch/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "q": "riley.chen", "status": "open" } }'
```

### Try / catch / finally

Use `try` when a failed step should take an error path and the rest of the run should continue.

```json
{
  "id": "guarded",
  "type": "try",
  "try": [
    {
      "id": "postErp",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "GET",
      "path": "/mock/erp"
    }
  ],
  "catch": [
    {
      "id": "recover",
      "type": "map",
      "value": { "status": "recovered", "error": "{{error}}" }
    }
  ],
  "finally": [
    { "id": "after", "type": "map", "value": { "done": true } }
  ]
}
```

If `try` fails and `catch` succeeds, the try step succeeds and later steps still run. `{{error}}` is available inside `catch`. If `catch` is missing or also fails, the run fails. `finally` always runs after `try` and `catch`, unless the run is paused.

The try output includes `caught`, plus the child outputs under `try`, `catch`, and `finally`.

### Delay, while, wait, and timeout

**Local variables** live on the run as `vars`. Declare them on the workflow, or write them with a `set` step. Later steps read `{{vars.name}}`. Values can be templates.

```json
{
  "variables": { "region": "east", "pause": "2s" },
  "steps": [
    {
      "id": "remember",
      "type": "set",
      "variables": { "orderId": "{{input.orderId}}", "region": "{{vars.region}}" }
    }
  ]
}
```

A `set` step stores the updated `vars` object as its output. Variables are checkpointed with the run, so pause and resume keep them.

**Delay** waits, then continues. `delayMs` is still accepted. You can also use seconds, minutes, hours, days, a duration string, or a date:

```json
{ "id": "pauseBriefly", "type": "delay", "delayMs": 30000 }
{ "id": "pauseSeconds", "type": "delay", "delaySeconds": 30 }
{ "id": "pauseMinutes", "type": "delay", "delayMinutes": 5 }
{ "id": "pauseHours", "type": "delay", "delayHours": 1 }
{ "id": "pauseText", "type": "delay", "delay": "2h" }
{ "id": "pauseUntil", "type": "delay", "until": "2026-12-30T09:00:00Z" }
{ "id": "pauseDate", "type": "delay", "date": "2026-12-30" }
{ "id": "pauseVar", "type": "delay", "delay": "{{vars.pause}}" }
```

Duration text accepts `ms`, `s`, `m`, `h`, and `d`, including words such as `seconds` and `minutes`. A date-only value waits until 00:00 UTC on that date. A date already in the past waits zero milliseconds. One delay cannot exceed `chainline.max-delay-ms`, which defaults to 24 hours. The step output stores the actual `delayedMs`.

**While** repeats nested steps while a condition stays true. This is a general loop, separate from poll-until.

```json
{
  "id": "untilDone",
  "type": "while",
  "while": { "path": "steps.tick.body.status", "notEquals": "complete" },
  "maxIterations": 10,
  "steps": [
    {
      "id": "tick",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "GET",
      "path": "/mock/jobs/{{input.jobId}}"
    }
  ]
}
```

`maxIterations` defaults to `25` and cannot exceed `100`. If the condition is still true after that many loops, the step fails with `while exceeded maxIterations`. Nested workflows also stop at depth 8 and refuse a workflow that calls itself.

**Wait** pauses the run until an external system posts a callback. Optional `timeoutMs` fails the run with `Wait timed out` if no callback arrives in time:

```json
{ "id": "hold", "type": "wait", "timeoutMs": 30000 }
```

```bash
curl -s http://127.0.0.1:43147/api/runs/<runId> \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "callback", "payload": { "ticket": "cb-9" } }'
```

The callback resumes the run. Later steps read `{{steps.hold.callback.ticket}}`.

**Whole-run timeout** belongs on the workflow definition:

```json
{
  "timeoutMs": 15000,
  "steps": [ ]
}
```

If the run is still going after `timeoutMs`, it fails with `Workflow timed out`.

### Sub-workflows

```json
{
  "id": "notify",
  "type": "workflow",
  "workflowId": "notify-person",
  "input": {
    "personId": "{{person.id}}",
    "name": "{{person.name}}"
  }
}
```

The child workflow runs inside the same run. Inside the child, `{{input.personId}}` is the mapped input. If `input` is omitted, the child receives the parent run input.

The parent step stores:

```json
{
  "workflowId": "notify-person",
  "input": { "personId": "p-1", "name": "Riley" },
  "steps": {
    "notify": { "body": { "shipmentId": "shp-p-1" } }
  }
}
```

Later parent steps can read `{{steps.notify.steps.notify.body.shipmentId}}`. A workflow cannot call itself, and nested sub-workflows stop after 8 levels.

### Nested forEach

A `forEach` step can contain another `forEach`. Inner templates still use `item`, `index`, or the `as` alias from that loop. See [Array responses and forEach](#array-responses-and-foreach).

### Compensation

Add `compensate` on a step that has a side effect. If a later step fails, Chainline runs those undo steps in reverse order, then marks the original step `compensated`. Resume reruns compensated steps and the failed step.

```json
{
  "id": "createShipment",
  "type": "rest",
  "connectionId": "local-mock",
  "method": "POST",
  "path": "/mock/shipments",
  "body": { "orderId": "{{input.orderId}}" },
  "compensate": {
    "id": "cancelShipment",
    "type": "rest",
    "connectionId": "local-mock",
    "method": "POST",
    "path": "/mock/shipments/cancel",
    "body": { "shipmentId": "{{steps.createShipment.body.shipmentId}}" }
  }
}
```

A workflow can also list `compensate` steps on the definition. Those run after the step-level undo path:

```json
"compensate": [
  {
    "id": "notifyFailure",
    "type": "rest",
    "connectionId": "local-mock",
    "method": "POST",
    "path": "/mock/shipments",
    "body": { "orderId": "{{input.orderId}}" }
  }
]
```

Compensation runs only after a failed run. Pause does not undo earlier steps. The undo call is stored as `createShipment.compensate`.

The sample `compensate-shipment` creates a shipment, fails on `/mock/erp`, then cancels the shipment:

```bash
curl -s http://127.0.0.1:43147/api/workflows/compensate-shipment/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "orderId": "1001" } }'
```

## Serial and parallel

A workflow `steps` list is serial by default: each step waits for the previous step. Use an explicit `serial` group when a branch of a parallel join itself needs more than one call. Use `parallel` when independent calls can run on separate worker threads.

Chainline runs those parallel children on Java virtual threads. `maxConcurrency` or `threads` limits how many children of that step run at once. `chainline.thread-pool-size` limits how many connector calls the service runs at the same time.

### Serial group

```json
{
  "id": "prepare",
  "type": "serial",
  "steps": [
    {
      "id": "fetchOrder",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "GET",
      "path": "/mock/orders/{{input.orderId}}"
    },
    {
      "id": "fetchCustomer",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "GET",
      "path": "/mock/customers/{{steps.fetchOrder.body.customerId}}"
    }
  ]
}
```

`sequence` and `sequential` are aliases for `serial`. The group stores:

```json
{
  "mode": "serial",
  "steps": {
    "fetchOrder": { "body": { "customerId": "c-9" } },
    "fetchCustomer": { "body": { "email": "riley.chen@examplecorp.com" } }
  }
}
```

Later steps can read `{{steps.prepare.steps.fetchCustomer.body.email}}` or `{{steps.fetchCustomer.body.email}}`. Inner runs are stored as `prepare.fetchOrder`.

### Parallel calls

```json
{
  "id": "lookups",
  "type": "parallel",
  "maxConcurrency": 2,
  "steps": [
    {
      "id": "fetchOrder",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "GET",
      "path": "/mock/orders/{{input.orderId}}"
    },
    {
      "id": "fetchCustomer",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "GET",
      "path": "/mock/customers/c-9"
    }
  ]
}
```

Independent child steps run together on worker threads. The next step waits for the join. Child steps should not depend on each other's output. After the join, a later step can read `{{steps.lookups.fetchOrder.body.id}}` or `{{steps.fetchCustomer.body.email}}`.

A parallel child can itself be a `serial` group, an `if`, a `switch`, or another nested step. Give every child a unique `id`.

If any child fails, the parallel step fails after the other children finish. Resume reruns children that did not succeed and skips children that already succeeded.

### Mixed serial and parallel

A common case is two serial chains that run at the same time:

```json
{
  "id": "branches",
  "type": "parallel",
  "maxConcurrency": 2,
  "steps": [
    {
      "id": "orderPath",
      "type": "serial",
      "steps": [
        {
          "id": "fetchOrder",
          "type": "rest",
          "connectionId": "local-mock",
          "method": "GET",
          "path": "/mock/orders/{{input.orderId}}"
        }
      ]
    },
    {
      "id": "customerPath",
      "type": "serial",
      "steps": [
        {
          "id": "fetchCustomer",
          "type": "rest",
          "connectionId": "local-mock",
          "method": "GET",
          "path": "/mock/customers/c-9"
        }
      ]
    }
  ]
}
```

The join waits for both serial chains. A later step can read `{{steps.branches.orderPath.steps.fetchOrder.body.id}}`.

### Parallel forEach

`forEach` is serial by default. Set `"mode": "parallel"` to process array items on worker threads:

```json
{
  "id": "notifyEach",
  "forEach": "{{input.people}}",
  "as": "person",
  "mode": "parallel",
  "maxConcurrency": 4,
  "steps": [
    {
      "id": "notify",
      "type": "rest",
      "connectionId": "local-mock",
      "method": "POST",
      "path": "/mock/shipments",
      "body": { "orderId": "{{person.id}}" }
    }
  ]
}
```

Each item gets its own `item`, `index`, and `as` alias. Results stay in input order under `results`. Resume skips items whose inner steps already succeeded.

### Workflow-level parallel mode

```json
{
  "id": "workflow-parallel",
  "definition": {
    "mode": "parallel",
    "maxConcurrency": 2,
    "steps": [
      {
        "id": "fetchOrder",
        "type": "rest",
        "connectionId": "local-mock",
        "method": "GET",
        "path": "/mock/orders/{{input.orderId}}"
      },
      {
        "id": "fetchCustomer",
        "type": "rest",
        "connectionId": "local-mock",
        "method": "GET",
        "path": "/mock/customers/c-9"
      }
    ]
  }
}
```

Use this only when the top-level steps do not read each other's output. The default remains `"mode": "serial"`.

The samples `serial-and-parallel`, `workflow-parallel`, and `parallel-lookups` show these cases:

```bash
curl -s http://127.0.0.1:43147/api/workflows/serial-and-parallel/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "orderId": "1001", "people": [ { "id": "p-1" }, { "id": "p-2" } ] } }'
```

```bash
curl -s http://127.0.0.1:43147/api/workflows/workflow-parallel/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "orderId": "1001" } }'
```

## Data handling

### Input validation

A workflow can reject a bad payload before any step runs:

```json
{
  "input": {
    "required": ["orderId"],
    "properties": {
      "orderId": { "type": "string" },
      "rows": { "type": "array" }
    }
  },
  "steps": [ ]
}
```

A missing required field, or a value of the wrong type, returns HTTP 400. Supported types are `string`, `number`, `integer`, `boolean`, `object`, and `array`.

### Array helpers

```json
{ "id": "picked", "type": "filter", "items": "{{input.rows}}", "where": { "path": "status", "equals": "open" } }
```

```json
{ "id": "flat", "type": "flatten", "items": "{{input.nested}}" }
```

```json
{ "id": "grouped", "type": "groupBy", "items": "{{steps.picked}}", "by": "region" }
```

```json
{ "id": "total", "type": "aggregate", "items": "{{input.rows}}", "op": "sum", "path": "amount" }
```

`aggregate.op` can be `count`, `sum`, `min`, `max`, or `avg`. `filter.where` uses the same condition fields as `when`: `path`, `equals`, `notEquals`, `truthy`, and `exists`. Inside a filter, `path` is relative to the current item.

### Chunking

Chunking splits a large array so later steps can send batches instead of one call per row:

```json
{ "id": "batches", "type": "chunk", "items": "{{input.rows}}", "size": 50 }
```

The output is `{ "size": 50, "count": 10, "chunks": [ ... ] }`. A later `forEach` can post each chunk:

```json
{
  "id": "sendBatches",
  "forEach": "{{steps.batches.chunks}}",
  "steps": [
    {
      "id": "postBatch",
      "type": "rest",
      "connectionId": "orders-api",
      "method": "POST",
      "path": "/orders/batch",
      "body": "{{item}}"
    }
  ]
}
```

### Transaction

A `transaction` step runs several SQL steps on one connection and commits only if every child succeeds:

```json
{
  "id": "saveRows",
  "type": "transaction",
  "connectionId": "orders-mysql",
  "steps": [
    {
      "id": "upsertOrder",
      "type": "mysql",
      "operation": "table",
      "table": {
        "action": "upsert",
        "name": "orders",
        "keys": ["id"],
        "values": { "id": "{{input.orderId}}", "status": "open" }
      }
    },
    {
      "id": "markPaid",
      "type": "mysql",
      "operation": "table",
      "table": {
        "action": "update",
        "name": "orders",
        "keys": ["id"],
        "values": [ { "id": "{{input.orderId}}", "status": "paid" } ]
      }
    }
  ]
}
```

If any child fails, the transaction rolls back. The successful output includes `committed: true` and each child result under `steps`.

### Transform step

A `transform` step resolves `value`, then applies `rename`, `defaults`, `omit`, and `pick` in that order. `pick` uses the field names after rename. The step does not call a connector. Dry-run computes the transformed value when every template is resolved.

```json
{
  "id": "shapeOrder",
  "type": "transform",
  "value": "{{steps.fetchOrder.body}}",
  "rename": { "id": "orderId" },
  "defaults": { "status": "new" },
  "omit": ["internalNote"],
  "pick": ["orderId", "customerId", "status"]
}
```

### Map step

```json
{
  "id": "shape",
  "type": "map",
  "value": {
    "orderId": "{{steps.fetchOrder.body.id}}",
    "email": "{{steps.fetchCustomer.body.email}}"
  }
}
```

`value` is resolved from the run context and stored as the step output. `output` is accepted as an alias for `value`. A later step can read `{{steps.shape.orderId}}`. `failOnEmpty` and `assert` also apply to the mapped value.

The sample `parallel-lookups` joins two REST calls, then maps the joined fields:

```bash
curl -s http://127.0.0.1:43147/api/workflows/parallel-lookups/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "orderId": "1001" } }'
```

### Assertions

`failOnEmpty` covers empty arrays. `assert` covers other business failures:

```json
"assert": [
  { "path": "body.status", "equals": "ready" },
  { "path": "body.items", "equalsCount": 1 },
  { "path": "body.id", "exists": true }
]
```

A single rule object is also valid. Supported checks: `equals`, `notEquals`, `exists`, `truthy`, `minCount`, and `equalsCount`. `path` is relative to the step output. Omit `path` to check the whole output. A failed assertion fails the step and keeps the checkpoint.

### Pagination

```json
{
  "id": "allRows",
  "type": "paginate",
  "connectionId": "local-mock",
  "method": "GET",
  "path": "/mock/pages",
  "query": { "cursor": "{{page.cursor}}" },
  "items": "body.items",
  "next": "body.next",
  "maxPages": 5
}
```

| Field | Default | Purpose |
| --- | --- | --- |
| `style` | `cursor` | `cursor`, `page`, `offset`, or `link` |
| `items` | `body.items` | Array path on each page output |
| `next` | `body.next` | Cursor path. Empty or missing stops a cursor loop |
| `maxPages` | `20` | Safety limit. Exceeding it fails the step |
| `pageSize` | `50` | Page size for `page` and `offset` |
| `startPage` | `1` | First page number when `style` is `page` |

The engine repeats the call, appends `items`, and stops when the chosen style is done. `{{page.cursor}}`, `{{page.index}}`, `{{page.number}}`, `{{page.offset}}`, and `{{page.size}}` are available on each page. Database selects can page with `"limit"` and a `where` or query value from `{{page.offset}}`.

**Page number**

```json
{
  "id": "byPage",
  "type": "paginate",
  "style": "page",
  "connectionId": "local-mock",
  "method": "GET",
  "path": "/mock/page-number",
  "query": { "page": "{{page.number}}" },
  "items": "body.items",
  "pageSize": 2,
  "maxPages": 5
}
```

**Offset**

```json
{
  "id": "byOffset",
  "type": "paginate",
  "style": "offset",
  "connectionId": "local-mock",
  "method": "GET",
  "path": "/mock/page-offset",
  "query": { "offset": "{{page.offset}}", "limit": "{{page.size}}" },
  "items": "body.items",
  "pageSize": 2
}
```

`page` and `offset` stop when a page returns fewer items than `pageSize`.

**Link header**

```json
{
  "id": "byLink",
  "type": "paginate",
  "style": "link",
  "connectionId": "local-mock",
  "method": "GET",
  "path": "/mock/page-link",
  "items": "body.items",
  "maxPages": 5
}
```

`link` follows `Link: <url>; rel="next"` until that header is missing. The next URL can be absolute or relative to the connection.

The step output is:

```json
{
  "pages": 3,
  "count": 6,
  "items": [ { "id": "row-1" }, { "id": "row-2" } ]
}
```

`failOnEmpty` and `assert` run on that collected output. Page calls are stored as `allRows.page0`, `allRows.page1`, and so on.

### Poll until

```json
{
  "id": "waitJob",
  "type": "poll",
  "connectionId": "local-mock",
  "method": "GET",
  "path": "/mock/jobs/{{input.jobId}}",
  "until": { "path": "body.status", "equals": "complete" },
  "intervalMs": 500,
  "maxAttempts": 10
}
```

Retries still repeat a failed call. `poll` repeats a successful call until `until` matches. `until.path` can be relative to the call output, such as `body.status`, or a context path such as `steps.waitJob.body.status`. Defaults are `intervalMs` `500` and `maxAttempts` `10`. If the condition never matches, the step fails with `Poll condition was not met`.

The successful output is the last call result plus `attempts`. For a REST poll, read `{{steps.waitJob.body.status}}`.

The sample `page-and-poll` collects every mock page, then waits until `/mock/jobs/{id}` returns `complete`:

```bash
curl -s http://127.0.0.1:43147/api/workflows/page-and-poll/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "jobId": "job-1" } }'
```

### Bulk database writes

Table `insert` accepts one `values` object or an array of row objects:

```json
{
  "id": "insertItems",
  "type": "mysql",
  "connectionId": "orders-mysql",
  "operation": "table",
  "table": {
    "action": "insert",
    "name": "order_items",
    "values": [
      { "order_id": "1001", "sku": "SKU-22" },
      { "order_id": "1001", "sku": "SKU-23" }
    ]
  }
}
```

A bulk insert stores `updateCount` and `rowCount`. `"values": "{{steps.shape.rows}}"` also works when that template resolves to an array of objects.

## Inbound triggers

Runs still start from `POST /api/workflows/{id}/runs`. A webhook can start the same workflow:

```bash
curl -s http://127.0.0.1:43147/api/hooks/fulfill-order \
  -H 'Content-Type: application/json' \
  -d '{ "orderId": "1001" }'
```

A webhook call is rejected unless the workflow sets webhook authentication. `sharedSecret` compares a header with the configured secret. `hmac` checks `X-Hub-Signature-256` against HMAC-SHA256 of the raw body. A local sample can opt out with `"auth": { "type": "none" }`. The sample `fulfill-order` workflow uses that opt-out so the hook example below still runs.

```json
{
  "trigger": {
    "webhook": {
      "auth": {
        "type": "sharedSecret",
        "header": "X-Chainline-Secret",
        "secret": "${HOOK_SECRET}"
      }
    }
  }
}
```

```json
{
  "trigger": {
    "webhook": {
      "auth": { "type": "hmac", "secret": "${HOOK_SECRET}" }
    }
  }
}
```

A missing or wrong secret returns HTTP 401. Workflow reads trim the webhook secret.

If the body contains `input`, that object is the run input. Otherwise the whole body is the input. A webhook body can also include `async` and `idempotencyKey`:

```json
{
  "input": { "orderId": "1001" },
  "async": true,
  "idempotencyKey": "order-1001"
}
```

## Caller response

By default, start and resume return the full run view: run id, status, checkpoints, and step output. Add `response` on the workflow when the caller should get HTTP 200 and a short body instead.

The same mapping applies to `POST /api/workflows/{id}/runs`, `POST /api/hooks/{workflowId}`, and resume. Pause still returns the full run view. `GET /api/runs/{id}` still returns the full checkpoint, even when the start call returned a short body. `httpStatus` defaults to `200`.

### If / else response

```json
{
  "id": "static-response",
  "definition": {
    "response": {
      "httpStatus": 200,
      "if": { "path": "run.status", "equals": "succeeded" },
      "then": "success",
      "else": "failure"
    },
    "steps": [
      {
        "id": "search",
        "type": "rest",
        "connectionId": "local-mock",
        "method": "GET",
        "path": "/mock/search",
        "query": { "q": "{{input.q}}" },
        "failOnEmpty": true
      }
    ]
  }
}
```

```bash
curl -s -D - http://127.0.0.1:43147/api/workflows/static-response/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "input": { "q": "riley.chen" } }'
```

A successful run returns HTTP `200` and the JSON string `"success"`. A failed run still returns HTTP `200`, with `"failure"`.

### Switch response

```json
"response": {
  "httpStatus": 200,
  "switch": "{{input.status}}",
  "cases": [
    { "equals": "open", "body": "success" },
    { "in": ["closed", "done"], "body": "closed" }
  ],
  "default": "failure"
}
```

The sample `switch-route` uses this mapping.

### Success, failure, or one static value

```json
"response": {
  "httpStatus": 200,
  "success": "success",
  "failure": "failure"
}
```

```json
"response": {
  "httpStatus": 200,
  "body": "accepted"
}
```

`success`, `failure`, `then`, `else`, `body`, and switch case bodies can also be objects. Templates can read the run input, step output, and run status:

```json
"response": {
  "httpStatus": 200,
  "success": { "result": "success", "orderId": "{{input.orderId}}" },
  "failure": { "result": "failure", "error": "{{run.error}}" }
}
```

The sample workflow `static-response` returns `success` or `failure` through `if`/`else`.

## Conditions, retries, and circuit breaking

Skip a step when `when` is false:

```json
"when": { "path": "input.notify", "equals": "yes" }
```

```json
"when": { "path": "steps.search.body.0.id", "truthy": true }
```

`when` also accepts `notEquals` and `exists`. On an `if` step, `when` or `if` chooses the branch. See [If / else](#if--else) and [Switch](#switch).

Workflow-level or step-level `resilience` controls retries:

```json
"resilience": {
  "maxAttempts": 3,
  "backoffMs": 200,
  "backoffMultiplier": 1
}
```

`maxAttempts` is the number of tries. `tries` and `maxTries` are accepted as the same setting. The time gap between retries is `backoffMs`. `retryGapMs`, `gapMs`, `retryGapSeconds`, and `backoffSeconds` are also accepted. A step can set its own `resilience` to override the workflow. Defaults are 3 tries and a 400 ms gap. Saving a workflow writes those defaults when `resilience` is missing, so a failed connector step is retried automatically. Each connection also has a circuit breaker: after 5 failures it opens for 30 seconds. The operator console sets the number of tries and the gap, in milliseconds, seconds, or minutes, and shows which step failed.

Set `"continueOnError": true` to store the failed output and continue with the next step.

A start request can include `"idempotencyKey": "order-1001"`. A second start with the same key returns the existing run.

## Retrigger a successful run

A successful run stays finished. Resume continues a failed or paused run from its checkpoint. To run the same work again, retrigger the successful run or start the workflow again with the same input. That creates a new run and executes every step.

```bash
curl -s http://127.0.0.1:43147/api/workflows/fulfill-order/runs \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -d '{ "action": "start", "input": { "orderId": "1001" } }'
```

Omit `idempotencyKey`, or send a new one. Repeating the key from the successful run returns that original run. A webhook on the same workflow also starts a new run.

The console Retrigger button posts `action: retrigger` for that run. The same action is available on the API. It reads the stored input, including secrets that the run view redacts, and starts a new run. The response is the new run view. A workflow caller `response` applies to start and resume. Retrigger is allowed for a succeeded run. Other statuses return 409. Sending the successful run's own idempotency key also returns 409.

```bash
curl -s http://127.0.0.1:43147/api/runs/<runId> \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -d '{ "action": "retrigger" }'
```

## Pause and resume

Pause and resume are request-body actions. Put `action` in the JSON body.

A run status is `running`, `paused`, `failed`, `cancelled`, or `succeeded`. After every successful step the run stores a checkpoint: completed step outputs stay in `context.steps`, and `currentStepId` names the next step. Resume skips steps that already succeeded and continues from the paused or failed step. For serial `forEach`, resume continues from the unfinished item. For parallel `forEach`, resume skips items that already finished. For `parallel`, resume skips children that already succeeded. After compensation, resume reruns steps marked `compensated`.

Start a run from the body. Omit `async`, or set it to `false`, to wait for the run to finish. Set `"async": true` when you want the start call to return immediately so another request can pause the run.

```bash
curl -s http://127.0.0.1:43147/api/workflows/fulfill-order/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "start", "async": true, "input": { "orderId": "1001" } }'
```

The start response includes the new `id`. Use that value as `<runId>`.

Pause a running run. The current step is allowed to finish, then the run status becomes `paused`. While the pause is waiting for that step, the run shows `"pauseRequested": true`.

```bash
curl -s http://127.0.0.1:43147/api/runs/<runId> \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "pause" }'
```

Inspect the checkpoint:

```bash
curl -s http://127.0.0.1:43147/api/runs/<runId> \
  -H "Authorization: Bearer $(cat ./data/api-key)"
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
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "resume" }'
```

The same actions can be sent with `runId` in the body:

```bash
curl -s http://127.0.0.1:43147/api/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "pause", "runId": "<runId>" }'
```

```bash
curl -s http://127.0.0.1:43147/api/workflows/fulfill-order/runs \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "resume", "runId": "<runId>" }'
```

| Body | Where to POST | Result |
| --- | --- | --- |
| `{ "action": "start", "input": { ... } }` | `/api/workflows/{workflowId}/runs` | Starts a new run. Use this to run a successful workflow again with the same input |
| `{ "action": "start", "async": true, "input": { ... } }` | `/api/workflows/{workflowId}/runs` | Starts a run and returns immediately |
| `{ "orderId": "1001" }` | `/api/hooks/{workflowId}` | Starts a run from a webhook body |
| `{ "action": "pause" }` | `/api/runs/{runId}` | Pauses that run after the current step |
| `{ "action": "pause", "runId": "<runId>" }` | `/api/runs` or `/api/workflows/{workflowId}/runs` | Pauses the run named in the body |
| `{ "action": "resume" }` | `/api/runs/{runId}` | Resumes a paused or failed run |
| `{ "action": "resume", "runId": "<runId>" }` | `/api/runs` or `/api/workflows/{workflowId}/runs` | Resumes the run named in the body |
| `{ "action": "resume", "async": true }` | `/api/runs/{runId}` | Resumes and returns immediately |
| `{ "action": "retrigger" }` | `/api/runs/{runId}` | Starts a new run from a succeeded run's stored input |
| `{ "action": "retrigger", "runId": "<runId>" }` | `/api/runs` or `/api/workflows/{workflowId}/runs` | Retriggers the succeeded run named in the body |
| `{ "action": "callback", "payload": { ... } }` | `/api/runs/{runId}` | Stores the callback on a paused `wait` step and resumes |
| `{ "action": "cancel" }` | `/api/runs/{runId}` | Cancels a running or paused run after the current step |
| `{ "action": "start", "input": { ... } }` | `/api/workflows/{workflowId}/runs` | If the workflow has `response`, returns that mapped body |

Cancel a running or paused run from the body. The current step is allowed to finish, then the status becomes `cancelled`. A cancelled run cannot be resumed.

```bash
curl -s http://127.0.0.1:43147/api/runs/<runId> \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -H 'Content-Type: application/json' \
  -d '{ "action": "cancel" }'
```

The sample workflow `resume-gate` fails while the mock gate is closed. Close the gate, start the workflow, open the gate, then resume from the body. Resume reruns only `passGate`.

```bash
curl -s -X POST http://127.0.0.1:43147/mock/gate/close
curl -s -X POST http://127.0.0.1:43147/mock/gate/open
```

## Daily failure dashboard

`GET /api/dashboard/daily-failures` counts runs whose status is still `failed`. Each day lists the failure reason, failed step, workflow, and up to five run ids. `days` defaults to 14 and cannot exceed 90. `zone` defaults to `UTC`. The console Failures page sends the browser time zone.

```bash
curl -s "http://127.0.0.1:43147/api/dashboard/daily-failures?days=14&zone=America/New_York" \
  -H "Authorization: Bearer $(cat ./data/api-key)"
```

## Audit and secret trimming

Every run writes an audit trail and to the application log. Set `CHAINLINE_AUDIT_JDBC_URL`, `CHAINLINE_AUDIT_USERNAME`, and `CHAINLINE_AUDIT_PASSWORD` to store audit events in MySQL. When that URL is empty, audit events stay in the local H2 database so tests and a laptop run still work. Read it with:

```bash
curl -s http://127.0.0.1:43147/api/audit/runs/<runId> \
  -H "Authorization: Bearer $(cat ./data/api-key)"
```

The trail includes:

- `run.start` with the run input
- `step.start` with the resolved step input
- `step.succeed`, `step.fail`, `step.retry`, `step.skip`, and `step.continue` with input and output
- `step.compensate` and `step.compensate.fail` when a later failure undoes an earlier step
- `run.pause`, `run.paused`, `run.resume`, `run.succeed`, and `run.fail`
- connection, script, and workflow create, update, delete, and test events

Security-related values are trimmed before they are stored in the audit log, written to the application log, or returned by the run and audit APIs. That includes passwords, JNDI `credentials`, tokens, client secrets, private keys, API keys, cookies, and `Authorization` headers. A trimmed field is returned as an empty string with a matching `*Set: true` flag. Business fields such as `orderId` stay visible.

The engine still keeps the full checkpoint internally so pause and resume can continue the same run.

Audit events record the actor: `api` for a keyed management call, `webhook` for a hook, `system` for a wait timeout, and `local` when API authentication is turned off.

## Security

- Management and run APIs require the API key. A webhook call requires workflow webhook auth unless the workflow explicitly sets `auth.type` to `none`.
- `/mock` accepts loopback callers only.
- The H2 catalog database is a local file. Audit events go to MySQL when `CHAINLINE_AUDIT_JDBC_URL` is set.
- `PUT` updates an existing connection, script, or workflow. It returns 404 when the id is missing.
- Deleting a connection, script, or workflow fails with 409 while another workflow still references it.
- A failed connection test returns HTTP 502 with `success: false`.
- File steps stay inside the connection root, including when a path goes through a symbolic link.
- REST, storage, and OAuth calls reject link-local and cloud metadata addresses, URLs with embedded credentials, and redirects to those addresses.
- JDBC URLs must match the connection kind. Options that run scripts or load local files are rejected. Raw SQL cannot include a second statement or a comment.
- LDAP searches use structured filters so values from run input are escaped.
- Request bodies larger than `chainline.max-payload-bytes` are rejected.

## Sample workflows

| Workflow | What it shows | Needs |
| --- | --- | --- |
| `fulfill-order` | REST → REST → script → REST, with mapped inputs | Built-in mocks |
| `retry-unstable` | Automatic retries | Built-in mocks |
| `resume-gate` | Failure checkpoint and body resume | Built-in mocks |
| `empty-search` | HTTP 200 with `[]` treated as failure | Built-in mocks |
| `array-notify` | Array mapping and `forEach` | Built-in mocks |
| `if-else` | `if`/`else` update or create | Built-in mocks |
| `switch-route` | `switch` on `input.status`, with a switched caller response | Built-in mocks |
| `branch-and-switch` | `if`/`else` and `switch` | Built-in mocks |
| `parallel-lookups` | Parallel REST lookups, join, and `map` | Built-in mocks |
| `serial-and-parallel` | Serial group, multithreaded parallel join, and parallel `forEach` | Built-in mocks |
| `workflow-parallel` | Top-level steps run together with `mode: parallel` | Built-in mocks |
| `page-and-poll` | Pagination and poll-until | Built-in mocks |
| `recover-and-batch` | try/catch, array helpers, chunking, and a delay | Built-in mocks |
| `wait-for-callback` | Pause on `wait`, then resume from a callback | Built-in mocks |
| `page-styles` | Page-number, offset, and Link pagination | Built-in mocks |
| `file-roundtrip` | Write and read a local file | `local-files` |
| `save-order` | H2 upsert, bulk update, and a transaction | `local-h2` |
| `nested-notify` | Nested `forEach` and a sub-workflow | Built-in mocks |
| `compensate-shipment` | Undo a shipment after a later ERP failure | Built-in mocks |
| `notify-person` | Reusable child workflow | Built-in mocks |
| `static-response` | HTTP 200 with `if`/`else` returning `success` or `failure` | Built-in mocks |
| `ad-user-lookup` | AD search, then REST | Real `corp-ad` host and password |
| `mysql-table-lookup` | MySQL table select | `ORDERS_MYSQL_PASSWORD` or a saved password |
| `sqlserver-procedure` | SQL Server stored procedure | Real `erp-sqlserver` password |
| `snowflake-table-and-procedure` | Snowflake table read, then procedure | Real Snowflake settings |

Built-in mock endpoints:

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/mock/orders/{id}` | Sample order object |
| GET | `/mock/customers/{id}` | Sample customer object |
| GET | `/mock/search?q=` | Array search. `missing` returns `[]`. `all` returns two people. |
| GET | `/mock/collections?count=` | Object with an `items` array |
| GET | `/mock/pages?cursor=` | Three pages of items with a `next` cursor |
| GET | `/mock/page-number?page=` | Two items per page, then an empty page |
| GET | `/mock/page-offset?offset=&limit=` | Five items, paged by offset |
| GET | `/mock/page-link?page=` | One item per page, with a `Link` next header |
| POST | `/mock/form` | Echoes form fields |
| POST | `/mock/upload` | Accepts a multipart or raw upload |
| GET | `/mock/download` | Returns a small text file |
| POST | `/mock/graphql` | Echoes the GraphQL query |
| POST | `/mock/soap` | Returns a small XML envelope |
| POST | `/mock/soap-fault` | Returns a SOAP Fault in HTTP 200 |
| POST | `/mock/token` | Returns an access token for refresh-token or JWT bearer grants |
| GET | `/mock/secure` | Requires `Authorization: Bearer ...` |
| GET | `/mock/token` | Returns a mock access token |
| GET | `/mock/jobs/{id}` | Returns `pending`, then `complete` |
| GET | `/mock/status?value=` | Echoes a status value |
| GET | `/mock/erp` | Always fails, used by the compensation sample |
| POST | `/mock/shipments/cancel` | Cancels a shipment |
| POST | `/mock/shipments` | Creates a shipment from the request body |
| PUT | `/mock/inventory` | Accepts an inventory update |
| GET | `/mock/unstable` | Fails twice, then succeeds |
| GET | `/mock/slow` | Waits about 1.2 seconds |
| GET | `/mock/gate` | Fails while the gate is closed |
| POST | `/mock/gate/open` | Opens the gate |
| POST | `/mock/gate/close` | Closes the gate |

The sample MySQL, SQL Server, Snowflake, and Active Directory connections are templates. Set real hosts and passwords, or environment variables, before running those workflows.

```bash
curl -s http://127.0.0.1:43147/api/workflows/recover-and-batch/runs \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $(cat ./data/api-key)" \
  -d '{ "action": "start", "input": { "orderId": "1001", "rows": [ { "id": "1", "status": "open", "region": "east", "amount": 10 }, { "id": "2", "status": "closed", "region": "west", "amount": 5 } ], "nested": [ [1, 2], [3] ] } }'
```

Start `wait-for-callback` with `"async": true`, then POST `{ "action": "callback", "payload": { "ticket": "cb-9" } }` to `/api/runs/<runId>`.

## API

Every `/api` call except `/api/hooks/{workflowId}` needs `Authorization: Bearer <key>` or `X-Chainline-Key`. The key is `CHAINLINE_API_KEY`, or the value in `./data/api-key`.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/health` | Liveness. Reports `database` and whether audit is `h2` or `mysql` |
| GET/POST | `/api/connections` | List or create connections. Requires the API key |
| GET/PUT/DELETE | `/api/connections/{id}` | Read, update, or delete a connection |
| POST | `/api/connections/{id}/test` | Test a saved connection. A failed probe returns HTTP 502 |
| POST | `/api/connections/test` | Test an unsaved connection body |
| POST | `/api/connections/{id}/dry-run` | Show the resolved connection plan without calling it |
| POST | `/api/connections/dry-run` | Show the plan for an unsaved connection body |
| GET/POST | `/api/scripts` | List or create scripts |
| GET/PUT/DELETE | `/api/scripts/{id}` | Read, update, or delete a script |
| GET | `/api/schema` | Connection kinds, step types, auth types, and the agent loop |
| GET/POST | `/api/workflows` | List or create workflows |
| GET/PUT/DELETE | `/api/workflows/{id}` | Read, update, or delete a workflow |
| POST | `/api/workflows/validate` | Validate a definition without saving it |
| POST | `/api/workflows/{id}/validate` | Validate a saved workflow, including referenced ids |
| POST | `/api/workflows/{id}/dry-run` | Plan a run without calling connectors or storing a run |
| POST | `/api/workflows/{id}/runs` | Start, pause, resume, retrigger, or cancel a run from the body. `"dryRun": true` returns a plan. A workflow `response` can replace the body and set the HTTP status, except for pause, cancel, and retrigger |
| POST | `/api/hooks/{workflowId}` | Start a run from a webhook body. Uses the same `response` mapping. Requires webhook auth unless the workflow sets `auth.type` to `none`. Does not use the management API key |
| GET | `/api/dashboard/daily-failures` | Daily failed-run counts and failure reasons. Optional `days` (1 to 90, default 14) and `zone` (default `UTC`) |
| GET | `/api/runs` | Recent runs. Optional `workflowId`, `status`, `limit`, and `offset` |
| GET | `/api/runs/{id}` | Run state, checkpoints, resolved step input, and step output |
| POST | `/api/runs` | Pause, resume, callback, retrigger, or cancel a run from the body |
| POST | `/api/runs/{id}` | Pause, resume, callback, retrigger, or cancel that run from the body |
| GET | `/api/audit` | Recent audit events. Optional `limit` and `offset` |
| GET | `/api/audit/runs/{runId}` | Audit events for one run |
