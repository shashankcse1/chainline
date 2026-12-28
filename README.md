# Chainline

Chainline is a Java microservice that runs configuration-defined integration chains. A workflow can mix REST calls, MySQL, SQL Server, Snowflake, and bash or PowerShell scripts. Each step can read the run input or any earlier step output. No application code is required to add a new chain: connections, scripts, and workflows are JSON or YAML.

## What it does

- REST connections with GET, POST, PUT, PATCH, DELETE, HEAD, and OPTIONS
- REST auth: none, basic, bearer, API key in a header or query string, custom headers, and OAuth2 client credentials
- Database connections for MySQL, SQL Server, and Snowflake
- Database steps for table select/insert/update/delete and stored procedure calls
- Optional parameterized SQL `query` and `execute` operations
- Saved bash or PowerShell scripts, with step arguments passed as JSON on stdin
- Sequential chaining of any combination of those step types
- Template mapping such as `{{input.orderId}}` and `{{steps.fetchOrder.body.customerId}}`
- Checkpoints after every successful step
- Resume of a failed run that reruns only the failed step and anything after it
- Retries with backoff, timeouts, and a per-connection circuit breaker
- An audit log for configuration changes, runs, retries, and resumes

## Run locally

Java 21 and Maven are required.

```bash
mvn spring-boot:run
```

The service listens on port `43147`. Sample connections, scripts, and workflows load from `config/` on first start. Runtime state is stored in `./data/chainline`.

## Configure without code

Edit the files in `config/`, or call the API.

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

Create a MySQL, SQL Server, or Snowflake connection with `"kind": "mysql"`, `"sqlserver"`, or `"snowflake"`.

Run the sample fulfillment chain:

```bash
curl -s http://127.0.0.1:43147/api/workflows/fulfill-order/runs \
  -H 'Content-Type: application/json' \
  -d '{ "input": { "orderId": "1001" } }'
```

If a run fails, inspect it and resume. Resume skips steps that already succeeded.

```bash
curl -s http://127.0.0.1:43147/api/runs/<runId>
curl -s -X POST http://127.0.0.1:43147/api/runs/<runId>/resume
```

## Database step shapes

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

Table write actions are `insert`, `update`, and `delete`. `update` and `delete` require `where`.

Stored procedure:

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
| POST | `/api/workflows/{id}/runs` | Start a run |
| GET | `/api/runs` | Recent runs |
| GET | `/api/runs/{id}` | Run state, checkpoints, and step output |
| POST | `/api/runs/{id}/resume` | Resume a failed run from the failed step |
| GET | `/api/audit` | Recent audit events |
| GET | `/api/audit/runs/{runId}` | Audit events for one run |

Secrets in connection configs are omitted from read responses. Send a blank secret on update to keep the stored value.

The sample MySQL, SQL Server, and Snowflake connections are templates. Set real hosts and passwords before running those workflows. The fulfillment, retry, and resume samples use the built-in mock REST endpoints and a local bash script.
