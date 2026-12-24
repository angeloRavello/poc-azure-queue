# Secrets from Azure Key Vault

> Spanish version: [azure-key-vault.es.md](azure-key-vault.es.md)

On AKS the secrets should not travel as environment variables. When `KEY_VAULT_URL` is set, the worker reads its four secrets from Azure Key Vault at startup. Without it (local runs, tests, `mock-queue`) nothing changes and the environment variables are used.

## 1. How it works

`KeyVaultConfigSourceFactory` (`infrastructure/config/keyvault/`) is a SmallRye config source registered in `META-INF/services/io.smallrye.config.ConfigSourceFactory`. At startup it:

1. Reads `app.key-vault.url`. If it is empty, it does nothing.
2. Authenticates with `WorkloadIdentityCredential` (AKS workload identity): no credential is stored anywhere. `DefaultAzureCredential` is not used, because on a misconfigured pod it falls through to managed identity and developer tools, which is slower and gives a confusing error.
3. Reads each name in `app.key-vault.secret-names` once and exposes it as `app.key-vault.secrets.<name>`, with ordinal 275 (above `application.yml`, below environment variables).

`application.yml` then points each secret property at its environment variable first and at the Key Vault value second: `${ENV_VAR:${app.key-vault.secrets.<name>}}`. An environment variable still wins, which helps during an incident.

| Key Vault secret | Environment variable | Property |
| --- | --- | --- |
| `encryption-key` | `ENCRYPTION_KEY` | `app.encryption.key` |
| `auth-client-secret` | `AUTH_CLIENT_SECRET` | auth server client secret |
| `queue01-connection-string` | `QUEUE01_CONNECTION_STRING` | `queue01` connection string |
| `queue02-connection-string` | `QUEUE02_CONNECTION_STRING` | `queue02` connection string |

Key Vault secret names allow only letters, digits and dashes, which is why the names use dashes.

It is a config source and not a CDI bean because the `@ConfigMapping` interfaces that need the secrets are validated before any bean exists.

## 2. Configuration

```yaml
app:
  key-vault:
    url: ${KEY_VAULT_URL:}
    secret-names: ${KEY_VAULT_SECRET_NAMES:encryption-key,auth-client-secret,queue01-connection-string,queue02-connection-string}
```

| Variable | Required | Purpose |
| --- | --- | --- |
| `KEY_VAULT_URL` | no | Vault URL, for example `https://<vault>.vault.azure.net/`. Empty disables Key Vault |
| `KEY_VAULT_SECRET_NAMES` | no | Comma-separated secret names to read. Default: the four above |

## 3. AKS setup checklist

1. Enable workload identity on the cluster and create a user-assigned managed identity with a federated credential for the pod's service account.
2. Give the managed identity the `Key Vault Secrets User` role on the vault (permission to `get` secrets; it does not need `list`).
3. Label the pod's service account `azure.workload.identity/use` and annotate it with the identity's client id (`azure.workload.identity/client-id`). The webhook then injects `AZURE_CLIENT_ID`, `AZURE_TENANT_ID` and `AZURE_FEDERATED_TOKEN_FILE`.
4. Set `KEY_VAULT_URL` (and optionally `KEY_VAULT_SECRET_NAMES`) on the deployment. Remove the four secret environment variables.

## 4. Loading the secrets

```shell
az keyvault secret set --vault-name <vault> --name encryption-key --value <base64-key>
az keyvault secret set --vault-name <vault> --name auth-client-secret --value <secret>
az keyvault secret set --vault-name <vault> --name queue01-connection-string --value <connection-string>
az keyvault secret set --vault-name <vault> --name queue02-connection-string --value <connection-string>
```

Generate the encryption key with `openssl rand -base64 32`.

## 5. Failure behavior

- Missing workload identity variables stop the startup at once with `Cannot create the Azure Key Vault client for <url>; check the workload identity variables of the pod`.
- A secret that cannot be read stops the startup with `Cannot read secret '<name>' from Azure Key Vault`.
- An empty secret stops it with `Secret '<name>' in Azure Key Vault is empty`.
- With neither the environment variable nor Key Vault, startup fails with `SRCFG00011 Could not expand value app.key-vault.secrets.encryption-key in property app.encryption.key`.

Failing early is intentional: running without the encryption key or the client secret would only fail later, message by message. Timeouts are short (3 s to connect, 10 s per response, 2 retries), so an unreachable vault or Entra ID fails within seconds, inside the startup probe.

## 6. Rotation

Secrets are read once at startup. A rotated secret reaches the app on the next pod restart (for example `kubectl rollout restart`).

## 7. Adding a secret

1. Create it in Key Vault with a dash-separated name.
2. Add the name to `app.key-vault.secret-names` (or to `KEY_VAULT_SECRET_NAMES`).
3. Reference it in `application.yml` as `${ENV_VAR:${app.key-vault.secrets.<name>}}`.

## 8. Gotcha: the build

Quarkus also calls config source factories while building (code generation and augmentation, `ExecutionMode.UNSET`). The factory does nothing in that mode, so a build never contacts Key Vault, even if `KEY_VAULT_URL` is set on the build machine.
