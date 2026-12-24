# Migrate an Existing Deployment to a Namespace of Another Deployment

This guide describes the procedure for migrating an existing ScalarDL deployment (Ledger and Auditor) to a namespace of another ScalarDL deployment. Before proceeding, please read [Migrate an Existing Deployment to a Namespace of Another Deployment](https://scalardl.scalar-labs.com/docs/latest/migrate-deployment-to-namespace/) in the ScalarDL documentation first for an overview about migrations, the prerequisites, and the limitations.

A migration is supported only for specific configurations of ScalarDL deployments. If you are considering a migration, [contact support](https://www.scalar-labs.com/support).

## Overview

In this guide, the **source** is the deployment that you migrate, and the **destination** is the deployment that hosts the tenant namespace. The data that the source has accumulated in the `default` namespace is migrated to a tenant namespace of the destination, such as `tenant_a`.

You must migrate the data by copying the tables at the database level while the clients of the source are stopped. Before you copy the tables, you must use ScalarDL Cleanup Tool to leave no unfinished transactions and no unreleased locks in the source. This is because the copied data is usable as is only in that state.

```mermaid
flowchart TB
  subgraph before["Before the maintenance window"]
    P1["Check the prerequisites"]
    P2["Prepare the destination"]
    P3["Prepare for the container copy jobs"]
    P4["Create the tenant namespace"]
    P5["Prepare the tool"]
    P1 --> P2 --> P3 --> P4 --> P5
  end
  subgraph window["During the maintenance window"]
    S1["Step 1: Stop the clients and finalize the source"]
    S2["Step 2: Verify the finalization"]
    S3["Step 3: Copy the ScalarDL tables"]
    S4["Step 4: Check the record counts"]
    S5["Step 5: Copy the other ScalarDB tables"]
    S6["Step 6: Switch the clients"]
    S1 --> S2 --> S3 --> S4 --> S5 --> S6
  end
  before --> window
  window --> after["After the migration: remove what you created for the migration"]
```

This guide covers the following:

- A source and a destination whose ScalarDL tables are in Azure Cosmos DB for NoSQL.
- Copying the ScalarDL tables with the container copy jobs of Azure Cosmos DB in offline mode.

This guide does not cover the following:

- Container copy jobs in online mode.
- Migrating while the clients of the source keep running.

Ledger and Auditor belong to different administrative domains (ADs), and each has its own database account. The operator of each AD performs the steps for that AD. Unless a step says otherwise, perform it in both the Ledger AD and the Auditor AD.

## Names used in this guide

| Name | Meaning | Example |
|------|---------|---------|
| Tenant namespace | The namespace of the destination that receives the data of the source. | `tenant_a` |
| Source account | The Cosmos DB account of the source. Ledger and Auditor each have one. | |
| Destination account | The Cosmos DB account in which the destination keeps the tenant namespace. Ledger and Auditor each have one. | |
| Source database | The Cosmos DB database that holds the tables of the `default` namespace of the source. Its name is the value of `scalar.dl.ledger.namespace` or `scalar.dl.auditor.namespace` of the source. | By default, `scalar` for Ledger and `auditor` for Auditor |
| Destination database | The Cosmos DB database that holds the tables of the tenant namespace. Its name is the value of `scalar.dl.ledger.namespace` or `scalar.dl.auditor.namespace` of the destination, an underscore, and the name of the tenant namespace. | With the default values, `scalar_tenant_a` for Ledger and `auditor_tenant_a` for Auditor |

A table from ScalarDL corresponds to a container in Cosmos DB.

## Tables to copy

Copy the following tables from the source database to the tables of the same names in the destination database.

| AD | Tables to copy |
|---------|-----------------------------------------------------------------------------------------------|
| Ledger  | `asset`, `asset_metadata`, `certificate`, `secret`, `function`, `contract`, `contract_class` |
| Auditor | `asset`, `asset_lock`, `certificate`, `secret`, `contract`, `contract_class` |

Note the following:

- Copy every table in the list, including an empty one.
- Always copy `asset_lock` of Auditor. Auditor also uses this table to keep the latest state of each asset, so Auditor cannot find the migrated assets without it.
- Do not copy `function` of Auditor, even if the destination database has it. Auditor does not use it.
- Do not copy the other tables. The destination manages `namespace` and `lease` by itself. The Coordinator table and `request_proof` hold the [residual transaction state](https://scalardl.scalar-labs.com/docs/latest/purge-residual-transaction-state/), which the destination never refers to once the source has no unfinished transactions and no unreleased locks.

The tables that ScalarDL did not create, such as the ScalarDB tables that Functions or applications read and write, are copied in a different way. See [Step 5](#step-5-copy-the-other-scalardb-tables).

## Before the maintenance window

Complete the following before you stop the clients of the source. Some of them take time to take effect.

### 1. Check the prerequisites

Check that the source and the destination meet the prerequisites in [Migrate an Existing Deployment to a Namespace of Another Deployment](https://scalardl.scalar-labs.com/docs/latest/migrate-deployment-to-namespace/). In particular, check the following:

- No application executes Contracts in the `default` namespace of the destination. Once you create the tenant namespace, the destination rejects such executions. See [Create the tenant namespace](#4-create-the-tenant-namespace).
- The source, the destination, and this tool are 3.15.0 or later. If the source runs an earlier version, upgrade it first. For the version of the tool to use, see [Versions](../README.md#versions).
- The source meets the [limitations](../README.md#limitations) of this tool. Some of them concern settings that must have never been enabled, so check the history of the settings as well as the current ones.
- If a ScalarDB instance that shares the Coordinator table with the source Ledger keeps tables outside the Cosmos DB account of Ledger, or if Functions read and write such tables, you need the multi-storage configuration for the Ledger AD of this tool. See [Sharing the Coordinator table with a multi-storage ScalarDB instance](../README.md#sharing-the-coordinator-table-with-a-multi-storage-scalardb-instance).

### 2. Prepare the destination

**a. Decide the name of the tenant namespace.** The name must start with an alphabetic character and can contain only alphanumeric characters and underscores. `default` is reserved.

If Functions of the source read and write ScalarDB tables, also decide the ScalarDB namespaces of the destination for those tables now. A Function in the tenant namespace can access only the ScalarDB namespace of the same name as the tenant namespace, such as `tenant_a`, or a ScalarDB namespace whose name starts with that name and an underscore, such as `tenant_a_app`. You copy the tables in [Step 5](#step-5-copy-the-other-scalardb-tables).

If a Function does not work in the destination as is, modify it as described in [Migrate an Existing Deployment to a Namespace of Another Deployment](https://scalardl.scalar-labs.com/docs/latest/migrate-deployment-to-namespace/#notes-on-functions), and register it in the source before you copy the tables. Register a Function that also works in the source now, and a Function that works only in the destination in [Step 1](#step-1-stop-the-clients-and-finalize-the-source).

**b. Assign the tenant namespace to a database account, if you separate accounts.** The destination can keep the tenant namespace in the same Cosmos DB account as its other namespaces or in a separate account. To use a separate account, configure both Ledger and Auditor of the destination with the ScalarDB [multi-storage configuration](https://scalardb.scalar-labs.com/docs/latest/multi-storage-transactions/) and map the destination database to the storage of that account. The following is an example for Ledger:

```properties
scalar.db.storage=multi-storage
scalar.db.multi_storage.storages=main,tenant_a
scalar.db.multi_storage.storages.main.storage=cosmos
scalar.db.multi_storage.storages.main.contact_points=<MAIN_ACCOUNT_URI>
scalar.db.multi_storage.storages.main.password=<MAIN_ACCOUNT_KEY>
scalar.db.multi_storage.storages.tenant_a.storage=cosmos
scalar.db.multi_storage.storages.tenant_a.contact_points=<TENANT_A_ACCOUNT_URI>
scalar.db.multi_storage.storages.tenant_a.password=<TENANT_A_ACCOUNT_KEY>
scalar.db.multi_storage.namespace_mapping=scalar_tenant_a:tenant_a
scalar.db.multi_storage.default_storage=main
```

For Auditor, map `auditor_tenant_a` instead of `scalar_tenant_a`.

If you keep the ScalarDB namespaces for the tables that Functions read and write in a storage other than the default storage, add them to the mapping of Ledger at the same time, such as `scalar_tenant_a:tenant_a,tenant_a_app:tenant_a`. Functions access those tables through the ScalarDB configuration of Ledger.

Ledger and Auditor read the mapping only when they start, so restart them after you change it. If you plan to migrate several sources, you can add the mappings of all the tenant namespaces at once to restart only once.

> [!WARNING]
> Apply the mapping **before** you create the tenant namespace. An operation on a database that is missing from the mapping does not fail. It goes to the default storage instead. If you create the tenant namespace with a missing or wrong mapping, ScalarDL creates the tables in the wrong account, and the container copy jobs in [Step 3](#step-3-copy-the-scalardl-tables) fail because the destination account does not have the tables.

**c. Disable Contract execution in the `default` namespace.** Setting `scalar.dl.ledger.default_namespace_contract_execution.enabled` and `scalar.dl.auditor.default_namespace_contract_execution.enabled` to `false` in the destination is recommended. Before you do so, make sure that no application executes Contracts in the `default` namespace of the destination.

**d. Update the schema of an existing destination.** If the schema of the destination was created with ScalarDL Schema Loader earlier than 3.15.0, run [ScalarDL Schema Loader](https://scalardl.scalar-labs.com/docs/latest/schema-loader/) 3.15.0 or later with the `--alter` option for both Ledger and Auditor. Creating a namespace with `--for-import` fails until then.

### 3. Prepare for the container copy jobs

You copy the tables with the [container copy jobs](https://learn.microsoft.com/en-us/azure/cosmos-db/container-copy) of Azure Cosmos DB. For the commands and the details, see [Create and manage container copy jobs](https://learn.microsoft.com/en-us/azure/cosmos-db/how-to-container-copy) on Microsoft Learn. This section describes only what is specific to this migration.

**a. Check that the accounts can run container copy jobs.** Check the requirements on the Microsoft Learn page for both the source account and the destination account. In particular, check the following:

- Partition merge is not enabled on the accounts.
- The write regions of the accounts support container copy jobs.
- You have the permissions to assign a managed identity to an account, to assign a data plane role, and to manage container copy jobs.

**b. Decide where to create the jobs.** To copy containers across accounts, you let the managed identity of one account access the other account. You can create the jobs in either account:

| | Jobs in the source account (default) | Jobs in the destination account |
|---|---|---|
| Account that gets the managed identity as its default identity | Source | Destination |
| Account that gets the role assignment | Destination | Source |
| Role to assign | A role that can read and write data, such as Cosmos DB Built-in Data Contributor | A role that can read data, such as Cosmos DB Built-in Data Reader |
| Account in which you create and monitor the jobs | Source | Destination |

Creating the jobs in the source account is the configuration that the Microsoft Learn page describes, so use it unless you have a reason not to. Creating the jobs in the destination account changes less in the source account: the source account gets only a read-only role assignment, and its default identity stays as it is. Consider it if you do not want to change the default identity of an account that is in production.

**c. Set up the managed identity and the role assignment.** Follow the Microsoft Learn page for the configuration that you chose. Note the following:

- The default identity of the account in which you create the jobs must be a system-assigned or user-assigned managed identity. Cosmos DB rejects a cross-account job if the default identity is still the first-party identity.
- The changes can take several minutes to take effect, so complete them before the maintenance window. A job created before then fails.
- An account that uses customer-managed keys accesses its key in Azure Key Vault with its default identity. If the account whose default identity you change (the source account when you create the jobs there, or the destination account otherwise) uses customer-managed keys, grant the new identity access to the key before you switch. Otherwise, the account loses access to the key, and its data becomes inaccessible.

### 4. Create the tenant namespace

Create the tenant namespace in the destination with the `--for-import` option. Use the client properties for an administrator, which connect to the privileged ports of the destination.

```console
scalardl create-namespace --properties client.properties --namespace tenant_a --for-import
```

> [!WARNING]
> While a namespace created with `--for-import` exists, the destination rejects Contract execution in the `default` namespace, regardless of the settings in [Prepare the destination](#2-prepare-the-destination). The rejection starts within one minute after you create the namespace and lasts until you drop the namespace. Create the namespace only after you confirm that no application executes Contracts in the `default` namespace of the destination.

Run the command with client properties in which `scalar.dl.client.auditor.enabled` is `true`. The command then creates the namespace in both Ledger and Auditor. Otherwise, it creates the namespace only in Ledger and still succeeds. ScalarDL creates the same tables as those of the other namespaces, so the copied data is usable without any repair.

After you create the namespace, do the following:

- Check that the destination database and its containers exist in the destination account. If they do not, the mapping in [Prepare the destination](#2-prepare-the-destination) is wrong. Drop the namespace, fix the mapping, restart Ledger and Auditor, and create the namespace again.
- If the command fails because the `imported` column is missing even though you updated the schema in [Prepare the destination](#2-prepare-the-destination), Ledger or Auditor still caches the table metadata from before the update. Wait until the cache expires, which takes 60 seconds by default, or restart the server, and then run the command again.
- Raise the throughput of the destination database as needed. The destination creates the database with the options in `scalar.dl.ledger.namespace.creation_options.*` and `scalar.dl.auditor.namespace.creation_options.*`, or with the default throughput of ScalarDB if they are not set. That throughput can be too low to copy production data. The Microsoft Learn page describes how the throughput affects the copy.

You can also create the tenant namespace during the maintenance window.

### 5. Prepare the tool

In each AD, complete substeps **a** to **c** (the Secret, the checkpoint volume, and the ConfigMap) of [Step 1 of the README](../README.md#step-1--ledger-ad-finalize-ledger) and [Step 2 of the README](../README.md#step-2--auditor-ad-finalize-auditor). Also check that the Kubernetes cluster meets the [prerequisites](../README.md#prerequisites) of the tool. During the maintenance window, you then only apply the Jobs.

## Step 1: Stop the clients and finalize the source

1. Stop all the clients of the source. Keep Ledger and Auditor of the source running, because `finalize-auditor` communicates with Auditor.
2. If you modified a Function to specify the ScalarDB namespaces of the destination, register it in the source now with the same ID as the existing one. Registering a Function with the same ID overwrites the existing one. The Function is then migrated with the other data.
3. Wait for at least 15 seconds. `finalize-auditor` leaves a write lock of Auditor that was updated within the last 15 seconds untouched, because it can belong to a request in progress. Wait longer if the clocks of the machines can differ.
4. If you have run any finalize command in the source before, including a trial run, discard its checkpoint in **both** ADs as described in [Starting over from scratch](../README.md#starting-over-from-scratch). A finalize command that resumes from an old checkpoint completes without processing what the clients wrote after the old run started.
5. In the Ledger AD, apply the Job of `finalize-ledger` as described in substep **d** of [Step 1 of the README](../README.md#step-1--ledger-ad-finalize-ledger).
6. In the Auditor AD, apply the Job of `finalize-auditor` as described in substep **d** of [Step 2 of the README](../README.md#step-2--auditor-ad-finalize-auditor), with the following difference: before you apply the Job, uncomment `--skip-request-proof-cleanup` in the `args` of `auditor-ad/finalize-auditor.yaml`. The migration does not need the request proofs to be deleted, and skipping the deletion shortens the maintenance window.
7. Confirm that both commands reported `OK`.

The migration does not use the completion tokens that the commands print, and you do not need to run `cleanup-coordinator`. The Coordinator state records and the request proofs stay in the source, and they are not migrated.

> [!IMPORTANT]
> From this point until the copy completes, nothing must write to the source. What is written to the source during the copy can be lost.

## Step 2: Verify the finalization

Run `verify-ledger-finalization` in the Ledger AD and `verify-auditor-finalization` in the Auditor AD as described in [Verifying the finalization](../README.md#verifying-the-finalization).

**Proceed only if both commands report `OK`.** The migration relies on the source having no unfinished records and no asset locks held for writing, and these commands confirm that directly.

If a command reports `VERIFICATION_FAILED`, discard the checkpoints in both ADs, run both finalize commands again from [Step 1](#step-1-stop-the-clients-and-finalize-the-source), and then run both verify commands again. See [If a verify command finds something](../README.md#if-a-verify-command-finds-something).

## Step 3: Copy the ScalarDL tables

Create one container copy job for each table in [Tables to copy](#tables-to-copy): seven jobs in the Ledger AD and six jobs in the Auditor AD. For the commands, see [Create and manage container copy jobs](https://learn.microsoft.com/en-us/azure/cosmos-db/how-to-container-copy) on Microsoft Learn.

Specify each job as follows:

| Item | Value |
|------|-------|
| Source | The container of the table in the source database of the source account, such as `asset` in `scalar`. |
| Destination | The container of the same name in the destination database of the destination account, such as `asset` in `scalar_tenant_a`. |
| Mode | Offline, which is the default. |
| Account that hosts the job | Specify it explicitly, according to the configuration that you chose in [Prepare for the container copy jobs](#3-prepare-for-the-container-copy-jobs). With the Azure CLI, this is the `--host-copy-on-src` option. Its default depends on the version of the CLI extension. |

Jobs in the same account run one at a time, so you can create all the jobs of an AD at once. The jobs of the Ledger AD and the Auditor AD are in different accounts and run in parallel.

Wait until every job is completed. If a job fails, check its error:

| Error | Likely cause | What to do |
|-------|--------------|------------|
| The default identity is not set correctly (400), or the identity does not have the required permissions (403) | The managed identity or the role assignment has not taken effect yet. | Wait for several minutes, and then create the job again with a different name. |
| The resource does not exist (404) | The destination account does not have the container. The tenant namespace has not been created, the name of the destination database is wrong, or the mapping in [Prepare the destination](#2-prepare-the-destination) is wrong. | Fix the cause, and then start over as described below. |

If a job has copied a part of a table and then failed, or if you are not sure what a container of the destination holds, do not copy to the container again. Drop the tenant namespace, create it again as described in [Create the tenant namespace](#4-create-the-tenant-namespace), and then create all the jobs again.

```console
scalardl drop-namespace --properties client.properties --namespace tenant_a
```

## Step 4: Check the record counts

After all the jobs are completed, check that each table has the same number of records in the source and in the destination. This check finds a table that you did not copy, a copy that stopped halfway, and a mix-up of accounts or databases.

Do this check while nothing accesses the source or the tenant namespace, and before you register any Function in the tenant namespace in [Step 5](#step-5-copy-the-other-scalardb-tables).

The following procedure uses Data Explorer of the Azure portal as an example. You can use any other means that counts the records of a container.

1. In the Azure portal, open Data Explorer of the source account.
2. For each table in [Tables to copy](#tables-to-copy), open a query on the container in the source database and run the following query. It returns the number of records without reading them.

   ```sql
   SELECT VALUE COUNT(1) FROM c
   ```

3. Do the same in the destination database of the destination account.
4. Confirm that the two numbers are the same for every table.

Note the following:

- If a container is missing in the destination, do not treat it as zero records. The tenant namespace was not created correctly.
- If the numbers differ, first check that you are looking at the right accounts and databases. If they still differ, drop the tenant namespace and start over from [Create the tenant namespace](#4-create-the-tenant-namespace).
- The check compares only the numbers of records, not their contents. Detecting tampering with the contents is the role of ScalarDL itself after the migration.

## Step 5: Copy the other ScalarDB tables

Skip this step if no Function or application of the source reads or writes ScalarDB tables other than the ones that ScalarDL created.

Container copy jobs are only for the tables that ScalarDL created. Copy the other ScalarDB tables with [ScalarDB Data Loader](https://scalardb.scalar-labs.com/docs/latest/data-loader/) to a database of the same kind as the one in the source:

1. Create the tables in the destination with ScalarDB Schema Loader in the ScalarDB namespaces that you decided in [Prepare the destination](#2-prepare-the-destination). Create each table as the same kind as in the source, that is, a transaction table or a storage table. Data Loader imports data into existing tables and does not create them.
2. Export each table with the ScalarDB configuration of the source, and import each into the table of the destination with the ScalarDB configuration of the destination. The import requires the `--mode` option. Specify `--mode TRANSACTION` for transaction tables, which include the tables that Functions read and write. Specify `--mode STORAGE` only for tables that the source uses as storage tables without transactions.
3. Confirm that every import completed without failed records.

For the tables that Functions read and write, use a ScalarDB configuration of the destination that has the same storages and the same mapping as Ledger of the destination. Otherwise, the tables can end up in a storage other than the one that the Functions access.

Run the export after you verify the finalization in [Step 2: Verify the finalization](#step-2-verify-the-finalization) so that the tables have no unfinished records.

If you have not registered the modified Functions in the source before the copy, register them in the tenant namespace now. To do so, registering and overwriting Functions through the non-privileged port must be enabled in Ledger of the destination. See [Migrate an Existing Deployment to a Namespace of Another Deployment](https://scalardl.scalar-labs.com/docs/latest/migrate-deployment-to-namespace/#notes-on-functions). Do this after you check the record counts in [Step 4](#step-4-check-the-record-counts).

If an application reads and writes the same tables through its own ScalarDB instance, change the configuration of that instance as well, such as the Coordinator table that it shares and the names of the namespaces.

## Step 6: Switch the clients

Change the client properties of the applications to connect to the destination and to use the tenant namespace:

```properties
scalar.dl.client.server.host=<DESTINATION_LEDGER_HOST>
scalar.dl.client.auditor.host=<DESTINATION_AUDITOR_HOST>
scalar.dl.client.context.namespace=tenant_a
```

The credentials and the Contracts are migrated with the data, so the clients keep using the same keys and certificates, and you do not register the Contracts again.

Before you resume the applications, confirm as needed that a client can use the tenant namespace, for example, by executing a Contract that reads a migrated asset.

## After the migration

Remove what you created for the migration:

- **Container copy jobs.** Remove the role assignment that you created in [Prepare for the container copy jobs](#3-prepare-for-the-container-copy-jobs). Restore the default identity of the account if you need to. If the account uses customer-managed keys, make sure that the identity that you restore can access the key before you switch.
- **This tool.** Delete the Jobs, the ConfigMaps, the Secrets, and the checkpoint volumes in both ADs as described in [Cleaning up the deployed objects](../README.md#cleaning-up-the-deployed-objects). Unless you ran `cleanup-coordinator`, its Job does not exist.

Keep the source for reference, or decommission it.

## Where to start over

If a problem occurs during the migration, start over from the following points:

| What happened | Where to start over |
|---------------|---------------------|
| A verify command reported `VERIFICATION_FAILED`. | Discard the checkpoints in both ADs, and then start over from [Step 1](#step-1-stop-the-clients-and-finalize-the-source). |
| A finalize command failed. | Apply the Job again to resume it. See [Re-running after a failure](../README.md#re-running-after-a-failure). |
| A container copy job failed before it copied anything, because the identity or the role had not taken effect. | Create the job again with a different name. |
| A container copy job failed halfway, or the record counts differ. | Drop the tenant namespace, and then start over from [Create the tenant namespace](#4-create-the-tenant-namespace). |
| The containers were created in the wrong account. | Drop the tenant namespace, fix the mapping, restart Ledger and Auditor of the destination, and then start over from [Create the tenant namespace](#4-create-the-tenant-namespace). |

You do not need to finalize the source again when you start over from creating the tenant namespace, as long as nothing has written to the source since [Step 2](#step-2-verify-the-finalization).
