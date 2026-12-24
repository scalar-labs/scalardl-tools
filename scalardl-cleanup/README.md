# ScalarDL Cleanup Tool

## What is ScalarDL Cleanup Tool?

ScalarDL Cleanup Tool is a command-line utility that settles the transactions that a ScalarDL deployment left unfinished and removes the residual transaction state that the deployment accumulated. You use it for the following purposes:

- **Removing the residual transaction state.** The tool removes the state that a deployment accumulated while it was running a version of ScalarDL that does not support purge, which is a version earlier than ScalarDL 3.14.0. Most of this document describes this purpose.
- **Preparing a deployment for a migration to a namespace.** Before you migrate an existing deployment to a namespace of another deployment, the tool leaves no unfinished transactions and no unreleased locks in the deployment. For the procedure, see [Migrate an Existing Deployment to a Namespace of Another Deployment](docs/migrate-to-namespaces.md).

The residual transaction state consists of the following:

- **Coordinator state records:** The transaction state records that ScalarDB manages in the Coordinator table on the Ledger side.
- **Request proofs:** The records that Auditor stores for each client request to detect Byzantine faults.

Because ScalarDL does not purge this state by default, it accumulates over time and consumes storage. ScalarDL 3.14.0 and later can purge it, but none of the purge options remove the state that an earlier version wrote, because that state lacks the information that purge requires. Use this tool to remove that state after you upgrade an existing deployment to 3.14.0 or later. For details about the residual transaction state, the purge options, and the recommended order for enabling purge and running this tool, see [Purge the Residual Transaction State](https://scalardl.scalar-labs.com/docs/latest/purge-residual-transaction-state/).

The tool is packaged as the container image `ghcr.io/scalar-labs/scalardl-cleanup` and runs as one-shot Kubernetes Jobs in the cluster that already runs Ledger and Auditor. To remove the residual transaction state, you can run it while Ledger and Auditor are serving traffic. Even so, running it during a window with no traffic or little traffic is recommended, because the commands then finish sooner. To prepare for a migration, you run it after you stop the clients.

## How it works

The tool provides three commands, split across the two administrative domains (ADs):

| Command | AD | Description |
|-----------------------|---------|--------------------------------------------------------------------------------------------------------------------------|
| `finalize-ledger`     | Ledger  | Drives every unfinished record in every transactional table to a terminal state, then prints a **completion token**. Accesses the [configured storages](#2-settings-the-commands-accept). |
| `finalize-auditor`    | Auditor | Releases every unreleased asset lock, deletes the request proofs that are safe to remove (unless you skip that step), then prints a **completion token**. Accesses the [configured storages](#2-settings-the-commands-accept) and Auditor. |
| `cleanup-coordinator` | Ledger  | Deletes the Coordinator state records that are safe to remove. Requires **both** completion tokens. Accesses the [configured storages](#2-settings-the-commands-accept). |

You run the commands in three steps:

1. **In the Ledger AD**, the Ledger operator runs `finalize-ledger` and keeps the Ledger token that it prints.
2. **In the Auditor AD**, the Auditor operator runs `finalize-auditor`, then hands the Auditor token that it prints to the Ledger operator out of band.
3. **In the Ledger AD**, once both tokens are in hand, the Ledger operator runs `cleanup-coordinator` with both of them.

```mermaid
flowchart TB
  subgraph ledger["Ledger AD"]
    L1["Execute finalize-ledger"]
    L3["Execute cleanup-coordinator with the tokens"]
  end
  subgraph auditor["Auditor AD"]
    A2["Execute finalize-auditor"]
  end
  L1 -->|"Ledger token"| L3
  A2 -->|"Auditor token"| L3
```

The tool also provides two read-only commands that check the result of the finalize commands. They are not part of the three steps above. For when and how to run them, see [Verifying the finalization](#verifying-the-finalization).

| Command | AD | Description |
|-------------------------------|---------|--------------------------------------------------------------------------------------------------------------|
| `verify-ledger-finalization`  | Ledger  | Checks that no record in any transactional table is still unfinished. Accesses the [configured storages](#2-settings-the-commands-accept). |
| `verify-auditor-finalization` | Auditor | Checks that no asset lock is still held for writing. Accesses the [configured storages](#2-settings-the-commands-accept), but not Auditor. |

Which commands you run depends on the purpose:

| Purpose | `finalize-ledger` | `finalize-auditor` | Verify commands | `cleanup-coordinator` |
|---------|-------------------|--------------------|-----------------|-----------------------|
| Removing the residual transaction state | Run | Run | Not needed | Run |
| Preparing for a migration to a namespace | Run | Run with `--skip-request-proof-cleanup` | Required | Not needed |

The rest of this document describes the commands in the order for removing the residual transaction state. [Migrate an Existing Deployment to a Namespace of Another Deployment](docs/migrate-to-namespaces.md) refers to the sections that it needs.

## Versions

This document describes the latest version of the tool. For ScalarDL 3.14, use the document and the manifests in the [`3.14` branch](https://github.com/scalar-labs/scalardl-tools/tree/3.14/scalardl-cleanup).

The tool includes the ScalarDL Java Client SDK, so the [compatibility rules for the client SDK](https://scalardl.scalar-labs.com/docs/latest/compatibility) apply to the tool as well. Using the tool of the same minor version as ScalarDL is recommended.

The minimum version of ScalarDL and the tool depends on what you use the tool for:

| Purpose | Minimum version of ScalarDL and the tool |
|---------|------------------------------------------|
| Removing the residual transaction state | 3.14.0 |
| Removing the residual transaction state with a `multi-storage` configuration | 3.15.0 |
| Preparing for a migration to a namespace | 3.15.0 |

## Limitations

- The tool supports **Azure Cosmos DB for NoSQL**. In the Ledger AD, `finalize-ledger` and `cleanup-coordinator` also accept a `multi-storage` configuration whose storages are Cosmos DB for NoSQL or JDBC databases. See [Sharing the Coordinator table with a multi-storage ScalarDB instance](#sharing-the-coordinator-table-with-a-multi-storage-scalardb-instance). `finalize-auditor` accepts Cosmos DB for NoSQL only. `verify-ledger-finalization` accepts the same configurations as `finalize-ledger`, and `verify-auditor-finalization` accepts Cosmos DB for NoSQL only.
- If another ScalarDB instance shares the Coordinator table in the Ledger AD's Cosmos DB account, the Ledger AD's configuration must reach all of that instance's transactional tables.
- [`tx_state_management.enabled`](https://scalardl.scalar-labs.com/docs/latest/configurations/#tx_state_managementenabled) must have never been enabled.
- [`coordinator.group_commit.enabled`](https://scalardb.scalar-labs.com/docs/latest/configurations/#coordinatorgroup_commitenabled) must have never been enabled.

Sharing the Coordinator table with other ScalarDB instances is itself supported. A typical case is an application that, through its own ScalarDB instance, reads and writes the namespaces that Ledger Functions write to; that instance shares the Coordinator table with the Ledger. `finalize-ledger` finalizes every transactional table that the Ledger AD's configuration reaches, no matter which instance owns it. A sharing instance may keep some of its tables outside the account, for example, a ScalarDB Cluster configured with `multi-storage` that keeps tables in PostgreSQL. In that case, configure the Ledger AD with `multi-storage` too, so that the tool reaches those tables. See [Sharing the Coordinator table with a multi-storage ScalarDB instance](#sharing-the-coordinator-table-with-a-multi-storage-scalardb-instance). The tool cannot detect tables that the configuration does not reach, so those tables keep their non-terminal records. Deleting the Coordinator state records then makes those non-terminal records unrecoverable.

## Prerequisites

- A Kubernetes worker node has room for the **2 vCPU and 4 GiB of memory** that each Job requests (`requests` equal `limits`).
- `kubectl` and `envsubst` (from `gettext`) are installed on your machine.

## Manifest files

The manifests are in `manifests/`, split into one directory per administrative domain—each operator applies only their own domain's directory:

**`ledger-ad/`** (Ledger AD)

| File | Kind | Description |
|----------------------------|-----------------------|---------------------------------------------------------------------|
| `pvc.yaml`                 | PersistentVolumeClaim | Checkpoint volume, shared by both Ledger commands                  |
| `configmap.yaml`           | ConfigMap             | Config for the `finalize-ledger` and `cleanup-coordinator` commands |
| `configmap-multistorage.yaml` | ConfigMap          | Config with multi-storage of Cosmos DB and PostgreSQL, applied in place of `configmap.yaml`. See [Sharing the Coordinator table with a multi-storage ScalarDB instance](#sharing-the-coordinator-table-with-a-multi-storage-scalardb-instance) |
| `finalize-ledger.yaml`     | Job                   | Runs `finalize-ledger`                                              |
| `cleanup-coordinator.yaml` | Job                   | Runs `cleanup-coordinator`                                          |
| `verify-ledger-finalization.yaml` | Job            | Runs `verify-ledger-finalization`. Uses the same ConfigMap and Secret as `finalize-ledger`, and no checkpoint volume |

**`auditor-ad/`** (Auditor AD)

| File | Kind | Description |
|-------------------------|-----------------------|-------------------------------------------|
| `pvc.yaml`              | PersistentVolumeClaim | Checkpoint volume |
| `configmap.yaml`        | ConfigMap             | Config for the `finalize-auditor` command |
| `finalize-auditor.yaml` | Job                   | Runs `finalize-auditor`                   |
| `verify-auditor-finalization.yaml` | Job        | Runs `verify-auditor-finalization`. Uses the same ConfigMap and Secret as `finalize-auditor`, and no checkpoint volume |

## What you can configure

Configuration falls into two groups: **deploy-time variables** you set in your shell, and the **settings each command reads** from its `.properties` file (supplied via the ConfigMap or the Secret).

### 1. Deploy-time variables

| Variable | Used in | Description |
|----------------------------------|------------------------------------------|----------------------------------------------------------------------|
| `CLEANUP_VERSION`                | The Job manifests                        | Image tag, `ghcr.io/scalar-labs/scalardl-cleanup:<CLEANUP_VERSION>` |
| `LEDGER_TOKEN` / `AUDITOR_TOKEN` | `ledger-ad/cleanup-coordinator.yaml` | The two completion tokens                                            |

### 2. Settings the commands accept

Each command reads these properties from the `.properties` file that its AD's ConfigMap supplies. `scalar.db.storage` is preset to `cosmos`. In the Ledger AD, you can replace the storage settings with a `multi-storage` configuration instead, as described in [Sharing the Coordinator table with a multi-storage ScalarDB instance](#sharing-the-coordinator-table-with-a-multi-storage-scalardb-instance). Each property name links to its entry in the ScalarDB or ScalarDL configuration reference, except the `scalar.dl.tools.*` properties, which belong to this tool.

**Ledger AD** – `ledger-ad/configmap.yaml`, read by `finalize-ledger` and `cleanup-coordinator`:

| Property | Description |
|---|---|
| [`scalar.db.contact_points`](https://scalardb.scalar-labs.com/docs/latest/configurations/#storage-related-configurations) | Required. The Cosmos DB account URI. With `multi-storage`, set it per storage instead. |
| [`scalar.db.password`](https://scalardb.scalar-labs.com/docs/latest/configurations/#storage-related-configurations) | Required. The Cosmos DB key, supplied from the AD's Secret as `${env:SCALAR_DB_PASSWORD}`. With `multi-storage`, set it per storage instead. |
| [`scalar.db.consensus_commit.coordinator.namespace`](https://scalardb.scalar-labs.com/docs/latest/configurations/#coordinatornamespace) | Optional. Set it only if Ledger overrides the default `coordinator` namespace. |
| `scalar.dl.tools.scan.cosmos.max_threads` | Optional. The scan parallelism. Defaults to `32`. |
| `scalar.dl.tools.scan.cosmos.page_size` | Optional. The records fetched per query page. Defaults to `100`. |
| `scalar.dl.tools.scan.jdbc.page_size` | Optional. The records fetched per query page from a JDBC database. Used only with `multi-storage`. Defaults to `100`. |

#### Sharing the Coordinator table with a multi-storage ScalarDB instance

If a ScalarDB instance that shares the Coordinator table keeps some of its tables in a JDBC database, use a ScalarDB [multi-storage configuration](https://scalardb.scalar-labs.com/docs/latest/multi-storage-transactions/) that reaches both the Ledger's Cosmos DB account and the JDBC database. For Cosmos DB and PostgreSQL, `ledger-ad/configmap-multistorage.yaml` provides such a configuration. Apply it in place of `ledger-ad/configmap.yaml`. For another JDBC database, adapt the JDBC storage's settings in it.

You fill in this configuration yourself from the Ledger's configuration and the configuration of the instance that shares the Coordinator table. The configuration of that instance, such as ScalarDB Cluster, does not necessarily work as is. For example, its storage names, its namespace mapping, and its other properties can differ from what the tool needs. Fill in the configuration as follows:

1. **Cosmos DB storage.** Set `<cosmos-account-uri>` to the Ledger's Cosmos DB account URI. The Cosmos DB storage must be the default storage, so that the Coordinator table and ScalarDL's namespaces stay in it.
2. **JDBC storage.** Set `<postgresql-jdbc-url>` and `<postgresql-username>` from the configuration of the instance that shares the Coordinator table. If that instance overrides other settings of the JDBC storage, such as `scalar.db.jdbc.table_metadata.schema`, add them under the `scalar.db.multi_storage.storages.postgresql.` prefix with the same values.
3. **Namespace mapping.** In `scalar.db.multi_storage.namespace_mapping`, map **every** namespace in which the instance has tables in PostgreSQL to the `postgresql` storage, such as `ns1:postgresql,ns2:postgresql`. Do not map a namespace that has no tables. The tool finds the tables outside the default storage only through this mapping, so a namespace missing from it would be skipped. To prevent that, `finalize-ledger` checks the mapping against the storages when it starts a new run and fails if the mapping is wrong, as described below. The namespaces that the instance keeps in the Ledger's Cosmos DB account need no entry, because they belong to the default storage.
4. **Other properties.** Add the other properties, such as `scalar.db.consensus_commit.coordinator.namespace` and `scalar.dl.tools.*`, at the top level, with the same values as in the Ledger's configuration. They apply to every storage.

The tool rejects the configuration in the following cases:

- A storage is neither Cosmos DB for NoSQL nor a JDBC database.
- The deprecated `scalar.db.multi_storage.table_mapping` is set. Use `scalar.db.multi_storage.namespace_mapping` instead.
- The default storage is not Cosmos DB for NoSQL.
- The Coordinator namespace is mapped to a storage other than the default storage.
- A storage other than the default storage has no namespace mapped to it.

In addition, `finalize-ledger` fails in the following cases when it starts a new run:

- A namespace in the mapping is not found in the storage that it is mapped to, for example, because of a misspelled namespace or a leftover `<namespace>` placeholder. A namespace that has no tables is not found either, so remove it from the mapping. For a JDBC storage, this also happens if its settings, such as `scalar.db.jdbc.table_metadata.schema`, differ from the ones of the instance that owns the namespace.
- A storage other than the default storage has transactional tables in a namespace that is not mapped to it.
- A storage, including the default storage, has transactional tables in a namespace that is mapped to another storage.

These checks cover only the storages in the configuration. If the instance that shares the Coordinator table keeps tables in several databases, add **every** such database to `scalar.db.multi_storage.storages` and map its namespaces. The tool cannot detect a database missing from the configuration. When `finalize-ledger` starts a new run, it logs the target tables that it found. Check that the list has all the tables you expect before you run `cleanup-coordinator`.

If you fix the configuration after `finalize-ledger` has started, you must start it over from scratch. See [Re-running after a failure](#re-running-after-a-failure).

Add the password of the JDBC database to the Secret that step 1 creates, as `SCALAR_DB_JDBC_PASSWORD`. Both Ledger AD Jobs load every key of the Secret as an environment variable.

**Auditor AD** – `auditor-ad/configmap.yaml`, read by `finalize-auditor`:

| Property | Description |
|---|---|
| [`scalar.db.contact_points`](https://scalardb.scalar-labs.com/docs/latest/configurations/#storage-related-configurations) | Required. The Cosmos DB account URI. |
| [`scalar.db.password`](https://scalardb.scalar-labs.com/docs/latest/configurations/#storage-related-configurations) | Required. The Cosmos DB key, supplied from the AD's Secret as `${env:SCALAR_DB_PASSWORD}`. |
| [`scalar.dl.client.auditor.host`](https://scalardl.scalar-labs.com/docs/latest/configurations/#auditorhost) | Required. |
| [`scalar.dl.auditor.namespace`](https://scalardl.scalar-labs.com/docs/latest/configurations/#namespace-1) | Optional. Defaults to `auditor`. |
| [`scalar.dl.client.auditor.port`](https://scalardl.scalar-labs.com/docs/latest/configurations/#auditorport) | Optional. Defaults to `40051`. |
| [`scalar.dl.client.auditor.privileged_port`](https://scalardl.scalar-labs.com/docs/latest/configurations/#auditorprivileged_port) | Optional. Defaults to `40052`. |
| [`scalar.dl.client.auditor.tls.enabled`](https://scalardl.scalar-labs.com/docs/latest/configurations/#auditortlsenabled) | Optional. |
| [`scalar.dl.client.auditor.tls.ca_root_cert_path`](https://scalardl.scalar-labs.com/docs/latest/configurations/#auditortlsca_root_cert_path) | Optional. |
| [`scalar.dl.client.auditor.tls.ca_root_cert_pem`](https://scalardl.scalar-labs.com/docs/latest/configurations/#auditortlsca_root_cert_pem) | Optional. An inline PEM, used in place of `ca_root_cert_path`. |
| [`scalar.dl.client.auditor.tls.override_authority`](https://scalardl.scalar-labs.com/docs/latest/configurations/#auditortlsoverride_authority) | Optional. |
| [`scalar.dl.client.auditor.authorization.credential`](https://scalardl.scalar-labs.com/docs/latest/configurations/#auditorauthorizationcredential) | Optional. |
| `scalar.dl.tools.scan.cosmos.max_threads` | Optional. The scan parallelism. Defaults to `32`. |
| `scalar.dl.tools.scan.cosmos.page_size` | Optional. The records fetched per query page. Defaults to `100`. |

## Running the cleanup

Run the steps in order, from the `manifests/` directory (the file paths below are relative to it). **Steps 1 and 2 are independent** (either operator can go first, or in parallel); **step 3 needs both tokens.** Each step exports the variables it needs at the top; `CLEANUP_VERSION` is the image tag (`ghcr.io/scalar-labs/scalardl-cleanup:<CLEANUP_VERSION>`).

### Step 1 — Ledger AD: `finalize-ledger`

Set the variables this step uses:

```bash
export LEDGER_NS=<ledger-namespace> CLEANUP_VERSION=<image-tag>
```

**a. Credentials.** Create the Secret holding the Cosmos DB key:

```bash
kubectl -n "${LEDGER_NS:?}" create secret generic scalardl-cleanup-credentials \
  --from-literal=SCALAR_DB_PASSWORD='<cosmos-primary-key>'
```

With [multi-storage](#sharing-the-coordinator-table-with-a-multi-storage-scalardb-instance), also add the password of the JDBC database, for example `--from-literal=SCALAR_DB_JDBC_PASSWORD='<jdbc-password>'`.

**b. Checkpoint volume.**

```bash
kubectl -n "${LEDGER_NS:?}" apply -f ledger-ad/pvc.yaml
```

**c. Config.** Set `scalar.db.contact_points` in `ledger-ad/configmap.yaml`, then apply it:

```bash
kubectl -n "${LEDGER_NS:?}" apply -f ledger-ad/configmap.yaml
```

With [multi-storage](#sharing-the-coordinator-table-with-a-multi-storage-scalardb-instance), fill in `ledger-ad/configmap-multistorage.yaml` instead, then apply it:

```bash
kubectl -n "${LEDGER_NS:?}" apply -f ledger-ad/configmap-multistorage.yaml
```

**d. Run.** Apply the Job:

```bash
: "${CLEANUP_VERSION:?}" && envsubst < ledger-ad/finalize-ledger.yaml | kubectl -n "${LEDGER_NS:?}" apply -f -
```

Wait for the Job to complete, then read the completion token from the log of its succeeded Pod. The command prints its result as one JSON line:

```json
{"status_code":"OK","output":{"completion_token":"<base64url-encoded token>"}}
```

Keep the token in `completion_token`—it is the **Ledger token**.

If the command fails, it prints an error message in place of that result, and the Job retries it up to three times (`backoffLimit: 3` in the manifest), starting a new Pod each time. If none of those attempts succeeds, the Job fails. Deploying the Job again without deleting the checkpoint volume resumes the processing from the same checkpoint data. To start the processing over from the beginning instead, see [Re-running after a failure](#re-running-after-a-failure).

### Step 2 – Auditor AD: `finalize-auditor`

Set the variables this step uses:

```bash
export AUDITOR_NS=<auditor-namespace> CLEANUP_VERSION=<image-tag>
```

**a. Credentials.** Create the Secret holding the Cosmos DB key:

```bash
kubectl -n "${AUDITOR_NS:?}" create secret generic scalardl-cleanup-credentials \
  --from-literal=SCALAR_DB_PASSWORD='<cosmos-primary-key>'
```

**b. Checkpoint volume.**

```bash
kubectl -n "${AUDITOR_NS:?}" apply -f auditor-ad/pvc.yaml
```

**c. Config.** Set `scalar.db.contact_points` and `scalar.dl.client.auditor.host` in `auditor-ad/configmap.yaml` (for TLS, also uncomment the TLS properties listed in the optional note below), then apply it:

```bash
kubectl -n "${AUDITOR_NS:?}" apply -f auditor-ad/configmap.yaml
```

**Optional – TLS to Auditor.** If TLS is enabled on Auditor, do this *before* step (d).

In `auditor-ad/configmap.yaml` (step c), uncomment:

- `scalar.dl.client.auditor.tls.enabled=true`
- `scalar.dl.client.auditor.tls.ca_root_cert_path=/cert/scalardl-cleanup/tls.crt`
- `scalar.dl.client.auditor.tls.override_authority=<auditor-cert-cn-or-san>` – Set the value only if it differs from the host you connect to.

Then create the cert Secret holding the CA root cert that signed the Auditor server cert.

```bash
kubectl -n "${AUDITOR_NS:?}" create secret generic scalardl-cleanup-cert --from-file=tls.crt=<ca.pem>
```

**Optional – Auditor authorization credential.** If Auditor requires an authorization credential, do this *before* step (d).

In `auditor-ad/configmap.yaml` (step c), uncomment:

- `scalar.dl.client.auditor.authorization.credential=${env:SCALAR_DL_CLIENT_AUDITOR_AUTHORIZATION_CREDENTIAL}`

Then add the credential to the Secret created in step (a):

```bash
kubectl -n "${AUDITOR_NS:?}" patch secret scalardl-cleanup-credentials --type merge \
  -p '{"stringData":{"SCALAR_DL_CLIENT_AUDITOR_AUTHORIZATION_CREDENTIAL":"<credential>"}}'
```

**d. Run.** Apply the Job:

```bash
: "${CLEANUP_VERSION:?}" && envsubst < auditor-ad/finalize-auditor.yaml | kubectl -n "${AUDITOR_NS:?}" apply -f -
```

Wait for the Job to complete, then read the completion token from the log of its succeeded Pod. The command prints its result as one JSON line, in the same shape as the one that `finalize-ledger` prints in step 1.

Hand the token in `completion_token`—the **Auditor token**—to the Ledger operator.

**Optional – Skipping the request proof deletion.** To release the asset locks and print the completion token without deleting any request proofs, uncomment `--skip-request-proof-cleanup` in the `args` of `auditor-ad/finalize-auditor.yaml` before you apply the Job. The command then leaves every request proof in place.

If you later deploy the Job again without that option and without deleting the checkpoint volume, the command prints the same completion token and deletes the request proofs. It deletes only the ones registered before the first run started, the same ones that the first run would have deleted without the option.

If the command fails, it prints an error message in place of that result, and the Job retries it up to three times (`backoffLimit: 3` in the manifest), starting a new Pod each time. If none of those attempts succeeds, the Job fails. Deploying the Job again without deleting the checkpoint volume resumes the processing from the same checkpoint data. To start the processing over from the beginning instead, see [Re-running after a failure](#re-running-after-a-failure).

### Step 3 – Ledger AD: `cleanup-coordinator`

Run this once you have **both** tokens; it reuses the checkpoint volume, ConfigMap, and Secret from step 1. Set the variables, including both tokens:

```bash
export LEDGER_NS=<ledger-namespace> CLEANUP_VERSION=<image-tag>
export LEDGER_TOKEN=<ledger-token> AUDITOR_TOKEN=<auditor-token>
```

Apply the Job, then wait for it to complete:

```bash
: "${CLEANUP_VERSION:?}" "${LEDGER_TOKEN:?}" "${AUDITOR_TOKEN:?}" && envsubst < ledger-ad/cleanup-coordinator.yaml | kubectl -n "${LEDGER_NS:?}" apply -f -
```

Confirm that the command reported `OK` in the log of its succeeded Pod. This command emits no completion token, so `output` is `null`:

```json
{"status_code":"OK","output":null}
```

If the command fails, it prints an error message in place of that result, and the Job retries it up to three times (`backoffLimit: 3` in the manifest), starting a new Pod each time. If none of those attempts succeeds, the Job fails. Deploying the Job again without deleting the checkpoint volume resumes the deletion from the same checkpoint data. To start the processing over from the beginning instead, see [Re-running after a failure](#re-running-after-a-failure).

## Verifying the finalization

`verify-ledger-finalization` and `verify-auditor-finalization` check that the finalize commands left nothing behind. When you prepare for a [migration to a namespace](docs/migrate-to-namespaces.md), running them is required. When you remove the residual transaction state, you do not need them: the finalize commands having completed is enough to proceed. You can still run them as an additional check, but only if you can stop the clients.

| Command | What it scans | What it reports |
|-------------------------------|------------------------------------------------------------------|--------------------------------------------------------|
| `verify-ledger-finalization`  | The same transactional tables as `finalize-ledger`               | A record whose transaction state is prepared or deleted |
| `verify-auditor-finalization` | The asset lock table of every namespace, as `finalize-auditor` does | An asset lock held for writing. It does not report an asset lock held for reading |

Both commands only read the database. They change no record, emit no completion token, and need none.

**Stop the clients before you run them.** If the clients are running, the commands are likely to fail. Unlike the finalize commands, the verify commands have no time boundary: they report every such record or lock, no matter how recent it is. While Ledger and Auditor are serving traffic, a transaction in progress leaves exactly those records and locks for a moment, so the commands can report it.

The commands keep no checkpoint. Every run finds the targets again and scans all of them from the beginning, including a run that follows a failed or interrupted one. Each command reads the same configuration as the finalize command of its AD, so the Job uses the ConfigMap and the Secret that you created for that finalize command.

**Run.** Delete the Job of a previous run, if any, then apply the Job of the AD. The deletion is required: the Job has a fixed name, so applying it again while a finished Job remains starts nothing, and the log still shows the result of the previous run.

```bash
kubectl -n "${LEDGER_NS:?}" delete job/scalardl-verify-ledger-finalization --ignore-not-found
: "${CLEANUP_VERSION:?}" && envsubst < ledger-ad/verify-ledger-finalization.yaml | kubectl -n "${LEDGER_NS:?}" apply -f -
```

```bash
kubectl -n "${AUDITOR_NS:?}" delete job/scalardl-verify-auditor-finalization --ignore-not-found
: "${CLEANUP_VERSION:?}" && envsubst < auditor-ad/verify-auditor-finalization.yaml | kubectl -n "${AUDITOR_NS:?}" apply -f -
```

Wait for the Job to finish, then read the result from the log of its Pod. Before you rely on the result, check that the Job started when you applied it, for example with `kubectl get job/<job-name> -o jsonpath='{.status.startTime}'`. The exit code of the command and the `status_code` of the JSON line that it prints tell the three outcomes apart:

| Outcome | Exit code | `status_code` | Job |
|---------------------------------------------------------------|---|------------------------------------|--------------------------------------|
| Everything was scanned and nothing was found                  | 0 | `OK`                               | Completes                            |
| A record or a lock that still needs finalization was found    | 2 | `VERIFICATION_FAILED`              | Fails at once, without a retry       |
| The command could not reach a verdict, for example because of a wrong setting or a database error | 1 | `USER_ERROR` or `INTERNAL_ERROR` | Retries up to three times, then fails |

```json
{"status_code":"OK","output":null}
```

```json
{"status_code":"VERIFICATION_FAILED","error_message":"<what was found>"}
```

When a command finds a record or a lock, it logs where that record or lock is at the `WARN` level and stops without scanning the rest, so the log shows only the first ones that it found.

The Job fails without a retry on exit code 2 through `podFailurePolicy` in the manifest.

To run a command again, repeat the commands above.

### If a verify command finds something

Applying the finalize Job again is not enough. The finalize command resumes from its checkpoint, finds every target already completed, and finishes without doing anything. It also keeps the time boundary of its first run, so anything written after that boundary stays out of its scope.

Instead, with the clients still stopped, [start the finalize command over from scratch](#starting-over-from-scratch), then run the verify command again. Starting over discards the completion token of the previous run, and the new run prints a different one.

## Re-running after a failure

Each Job of the three cleanup commands records progress on its checkpoint volume, which is a separate object and is kept when the Job is deleted. Deleting and re-applying a failed Job therefore **resumes where it stopped**. Re-export the same variables the original step used, then delete and re-apply the failed command's Job:

**`finalize-ledger` (Ledger AD)**

```bash
kubectl -n "${LEDGER_NS:?}" delete job/scalardl-finalize-ledger
: "${CLEANUP_VERSION:?}" && envsubst < ledger-ad/finalize-ledger.yaml | kubectl -n "${LEDGER_NS:?}" apply -f -
```

**`finalize-auditor` (Auditor AD)**

```bash
kubectl -n "${AUDITOR_NS:?}" delete job/scalardl-finalize-auditor
: "${CLEANUP_VERSION:?}" && envsubst < auditor-ad/finalize-auditor.yaml | kubectl -n "${AUDITOR_NS:?}" apply -f -
```

**`cleanup-coordinator` (Ledger AD)**

```bash
kubectl -n "${LEDGER_NS:?}" delete job/scalardl-cleanup-coordinator
: "${CLEANUP_VERSION:?}" "${LEDGER_TOKEN:?}" "${AUDITOR_TOKEN:?}" && envsubst < ledger-ad/cleanup-coordinator.yaml | kubectl -n "${LEDGER_NS:?}" apply -f -
```

On a resumed `cleanup-coordinator`, the token values are ignored—the deletion boundary saved in the checkpoint is authoritative.

`finalize-ledger` fixes its target tables when it starts a new run, and it keeps the storage configuration that the run started with in the checkpoint. Therefore, if you change the storage configuration after `finalize-ledger` has started, for example to fix the namespace mapping or to switch from `ledger-ad/configmap.yaml` to `ledger-ad/configmap-multistorage.yaml`, a resumed `finalize-ledger` fails, even if the previous run has completed. The error message lists the changed settings. Revert the change to resume the run, or [start over from scratch](#starting-over-from-scratch) to run it with the new configuration.

Note the following about the storage configuration:

- It consists of the storage types, their contact points, where their table metadata is, the namespace mapping, the default storage, and the Coordinator namespace. Other settings, such as the passwords, can change between runs.
- It does not include the usernames. However, if a JDBC URL does not specify the database, for example `jdbc:postgresql://db:5432/`, the database can depend on the username, so do not change the username in the middle of a run.
- The checkpoint keeps it as plain text. If a contact point includes credentials, for example a JDBC URL with a password parameter, they remain in the checkpoint.
- A checkpoint created by an older version of the tool does not have it, so `finalize-ledger` fails. In that case, start over from scratch.

### Starting over from scratch

To discard the saved progress and start fresh, delete the Job **and** its checkpoint volume, re-create the volume, then re-apply the Job (the matching block above). The Ledger checkpoint volume is shared by both Ledger commands, so resetting it affects `finalize-ledger` and `cleanup-coordinator` together.

**Ledger AD**

```bash
kubectl -n "${LEDGER_NS:?}" delete job/scalardl-finalize-ledger   # and/or job/scalardl-cleanup-coordinator
kubectl -n "${LEDGER_NS:?}" delete pvc/scalardl-cleanup-checkpoint
kubectl -n "${LEDGER_NS:?}" apply -f ledger-ad/pvc.yaml
```

**Auditor AD**

```bash
kubectl -n "${AUDITOR_NS:?}" delete job/scalardl-finalize-auditor
kubectl -n "${AUDITOR_NS:?}" delete pvc/scalardl-cleanup-checkpoint
kubectl -n "${AUDITOR_NS:?}" apply -f auditor-ad/pvc.yaml
```

## Cleaning up the deployed objects

After all three commands have succeeded, remove the objects you created. If you used the tool to prepare for a migration to a namespace, remove them after the finalize and verify commands have succeeded; in that case, the Job of `cleanup-coordinator` does not exist unless you ran it. Do not remove them while any command still has work left: deleting the checkpoint volume discards the progress that a resumed run would continue from.

**Ledger AD**

```bash
kubectl -n "${LEDGER_NS:?}" delete job/scalardl-finalize-ledger job/scalardl-cleanup-coordinator
kubectl -n "${LEDGER_NS:?}" delete job/scalardl-verify-ledger-finalization --ignore-not-found  # only if you ran it
kubectl -n "${LEDGER_NS:?}" delete configmap/scalardl-cleanup-ledger-config
kubectl -n "${LEDGER_NS:?}" delete secret/scalardl-cleanup-credentials
kubectl -n "${LEDGER_NS:?}" delete pvc/scalardl-cleanup-checkpoint
```

**Auditor AD**

```bash
kubectl -n "${AUDITOR_NS:?}" delete job/scalardl-finalize-auditor
kubectl -n "${AUDITOR_NS:?}" delete job/scalardl-verify-auditor-finalization --ignore-not-found  # only if you ran it
kubectl -n "${AUDITOR_NS:?}" delete configmap/scalardl-cleanup-auditor-config
kubectl -n "${AUDITOR_NS:?}" delete secret/scalardl-cleanup-credentials
kubectl -n "${AUDITOR_NS:?}" delete secret/scalardl-cleanup-cert --ignore-not-found  # only if you enabled TLS
kubectl -n "${AUDITOR_NS:?}" delete pvc/scalardl-cleanup-checkpoint
```
