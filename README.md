# ScalarDL Tools

This repository holds the tools that support operating a [ScalarDL](https://scalardl.scalar-labs.com/docs/latest/) deployment.

## ScalarDL Cleanup Tool

ScalarDL Cleanup Tool removes the residual transaction state—Coordinator state records and request proofs—that a deployment accumulated while it was running. It also prepares an existing deployment for a migration to a namespace of another deployment.

For details about the tool, see [`scalardl-cleanup/README.md`](scalardl-cleanup/README.md). For details about migrating, see [Migrate an Existing Deployment to a Namespace of Another Deployment](scalardl-cleanup/docs/migrate-to-namespaces.md).

