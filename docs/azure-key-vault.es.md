# Secretos desde Azure Key Vault

> Versión en inglés: [azure-key-vault.md](azure-key-vault.md)

En AKS los secretos no deberían viajar como variables de entorno. Cuando `KEY_VAULT_URL` está definida, el worker lee sus cuatro secretos desde Azure Key Vault al iniciar. Sin ella (ejecuciones locales, pruebas, `mock-queue`) nada cambia y se usan las variables de entorno.

## 1. Cómo funciona

`KeyVaultConfigSourceFactory` (`infrastructure/config/keyvault/`) es una fuente de configuración de SmallRye registrada en `META-INF/services/io.smallrye.config.ConfigSourceFactory`. Al iniciar:

1. Lee `app.key-vault.url`. Si está vacía, no hace nada.
2. Se autentica con `WorkloadIdentityCredential` (workload identity de AKS): no se guarda ninguna credencial en ningún lugar. No se usa `DefaultAzureCredential`, porque en un pod mal configurado pasa a managed identity y a herramientas de desarrollo, lo que es más lento y da un error confuso.
3. Lee una sola vez cada nombre de `app.key-vault.secret-names` y lo expone como `app.key-vault.secrets.<name>`, con ordinal 275 (por encima de `application.yml`, por debajo de las variables de entorno).

Luego `application.yml` apunta cada propiedad secreta primero a su variable de entorno y después al valor de Key Vault: `${ENV_VAR:${app.key-vault.secrets.<name>}}`. Una variable de entorno sigue ganando, lo cual ayuda durante un incidente.

| Secreto en Key Vault | Variable de entorno | Propiedad |
| --- | --- | --- |
| `encryption-key` | `ENCRYPTION_KEY` | `app.encryption.key` |
| `auth-client-secret` | `AUTH_CLIENT_SECRET` | client secret del servidor de autenticación |
| `queue01-connection-string` | `QUEUE01_CONNECTION_STRING` | cadena de conexión de `queue01` |
| `queue02-connection-string` | `QUEUE02_CONNECTION_STRING` | cadena de conexión de `queue02` |

Los nombres de secretos de Key Vault solo admiten letras, dígitos y guiones, por eso los nombres usan guiones.

Es una fuente de configuración y no un bean de CDI porque las interfaces `@ConfigMapping` que necesitan los secretos se validan antes de que exista cualquier bean.

## 2. Configuración

```yaml
app:
  key-vault:
    url: ${KEY_VAULT_URL:}
    secret-names: ${KEY_VAULT_SECRET_NAMES:encryption-key,auth-client-secret,queue01-connection-string,queue02-connection-string}
```

| Variable | Obligatoria | Propósito |
| --- | --- | --- |
| `KEY_VAULT_URL` | no | URL del vault, por ejemplo `https://<vault>.vault.azure.net/`. Vacía desactiva Key Vault |
| `KEY_VAULT_SECRET_NAMES` | no | Nombres de secretos a leer, separados por comas. Por defecto: los cuatro anteriores |

## 3. Lista de verificación en AKS

1. Habilita workload identity en el clúster y crea una identidad administrada asignada por el usuario con una credencial federada para la service account del pod.
2. Asigna a la identidad administrada el rol `Key Vault Secrets User` sobre el vault (permiso `get` sobre secretos; no necesita `list`).
3. Etiqueta la service account del pod con `azure.workload.identity/use` y anótala con el client id de la identidad (`azure.workload.identity/client-id`). El webhook entonces inyecta `AZURE_CLIENT_ID`, `AZURE_TENANT_ID` y `AZURE_FEDERATED_TOKEN_FILE`.
4. Define `KEY_VAULT_URL` (y opcionalmente `KEY_VAULT_SECRET_NAMES`) en el deployment. Quita las cuatro variables de entorno de secretos.

## 4. Cargar los secretos

```shell
az keyvault secret set --vault-name <vault> --name encryption-key --value <base64-key>
az keyvault secret set --vault-name <vault> --name auth-client-secret --value <secret>
az keyvault secret set --vault-name <vault> --name queue01-connection-string --value <connection-string>
az keyvault secret set --vault-name <vault> --name queue02-connection-string --value <connection-string>
```

Genera la clave de cifrado con `openssl rand -base64 32`.

## 5. Comportamiento ante fallos

- Si faltan las variables de workload identity, el inicio se detiene de inmediato con `Cannot create the Azure Key Vault client for <url>; check the workload identity variables of the pod`.
- Un secreto que no se puede leer detiene el inicio con `Cannot read secret '<name>' from Azure Key Vault`.
- Un secreto vacío lo detiene con `Secret '<name>' in Azure Key Vault is empty`.
- Sin la variable de entorno ni Key Vault, el inicio falla con `SRCFG00011 Could not expand value app.key-vault.secrets.encryption-key in property app.encryption.key`.

Fallar pronto es intencional: ejecutar sin la clave de cifrado o sin el client secret solo fallaría después, mensaje por mensaje. Los timeouts son cortos (3 s para conectar, 10 s por respuesta, 2 reintentos), así que un vault o Entra ID inalcanzable falla en segundos, dentro del startup probe.

## 6. Rotación

Los secretos se leen una sola vez al iniciar. Un secreto rotado llega a la aplicación en el siguiente reinicio del pod (por ejemplo `kubectl rollout restart`).

## 7. Agregar un secreto

1. Créalo en Key Vault con un nombre separado por guiones.
2. Agrega el nombre a `app.key-vault.secret-names` (o a `KEY_VAULT_SECRET_NAMES`).
3. Refiérelo en `application.yml` como `${ENV_VAR:${app.key-vault.secrets.<name>}}`.

## 8. Detalle importante: el build

Quarkus también llama a las fábricas de fuentes de configuración durante el build (generación de código y augmentation, `ExecutionMode.UNSET`). La fábrica no hace nada en ese modo, así que un build nunca contacta a Key Vault, incluso si `KEY_VAULT_URL` está definida en la máquina de build.
