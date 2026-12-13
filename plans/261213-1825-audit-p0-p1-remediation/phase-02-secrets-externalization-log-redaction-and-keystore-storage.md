# Phase 02: Secrets Externalization, Log Redaction & Keystore Storage

Status: ✅ Completed  
Dependencies: Phase 01

## Objective
Resolve `F-01` and `F-06`: remove all hardcoded third-party secrets from Kotlin source into `BuildConfig` populated via `local.properties`/CI secrets, stop wasted HERE OAuth calls when real OAuth secrets are absent, redact sensitive parameters/headers/bodies in `DebugLoggingInterceptor` and guard `DebugLogViewerCard` behind `BuildConfig.DEBUG`, and replace deprecated `androidx.security:security-crypto` (`EncryptedSharedPreferences`) and plaintext `PlainSharedPrefsStorage` BYOK storage with fail-closed Android Keystore `AES/GCM/NoPadding` + Jetpack DataStore encryption.

## Scope
1. **Externalize Hardcoded Third-Party Secrets (`F-01`)**:
   - Update `app/build.gradle.kts` to inject `EVCS_HMAC_SECRET`, `HERE_EXTRACTED_API_KEY`, `EVCS_SEARCH_TOKEN`, `HERE_OAUTH_KEY_ID`, and `HERE_OAUTH_KEY_SECRET` into `BuildConfig` from `local.properties` / `System.getenv()`, defaulting to `""` (never committed in source control).
   - Create `local.properties.example` documenting the expected keys.
   - Update `EvcsHmacSigner.kt`, `HereEvApiClient.kt`, `HereOAuthManager.kt`, and `EvcsApiClient.kt` to read defaults from `BuildConfig.*` while retaining constructor/method parameters for unit tests.
   - Update `HereOAuthManager.getAccessToken()` to fail fast (`Result.failure` with 0 network requests) when `accessKeyId.isBlank() || accessKeySecret.isBlank()`.
2. **Debug Log Redaction & Release Guard (`F-01`)**:
   - Update `DebugLoggingInterceptor.kt`: mark `var enabled` as `@Volatile`; redact query parameters (`apiKey`, `t`, `token`, `key`, `sig`), sensitive headers (`Cookie`, `Authorization`, `x-t`, `X-Goog-Api-Key`), and sensitive JSON keys (`csrf`, `otp`, `email`, `password`, `googleApiKey`, `uToken`); cap `extractRequestSnippet` at 2048 bytes and skip `body.isOneShot()` bodies.
   - Guard `DebugLogViewerCard()` behind `if (BuildConfig.DEBUG)` in `RoutingSettingsModal.kt` (and ensure `AppDebugLogger` cannot be toggled in release).
3. **Replace Deprecated `EncryptedSharedPreferences` & Encrypt BYOK Google API Key (`F-06`)**:
   - Remove `androidx.security:security-crypto:1.1.0-alpha06` from `app/build.gradle.kts`.
   - Implement `SecretCipher` + `AndroidKeystoreAesGcmCipher` (Android Keystore `AES/GCM/NoPadding`, key alias `evplus_keystore_aes_gcm_v1`, random 12-byte IV prepended to ciphertext, thread-safe `synchronized`).
   - Implement `KeystoreAesGcmStorage` (`SessionStorage`) backed by `androidx.datastore:datastore-preferences` (`evcs_secure_session_ds.preferences_pb`) with an in-memory `ConcurrentHashMap` cache hydrated asynchronously via `warmUp()` and persisted via an internal `CoroutineScope(SupervisorJob() + Dispatchers.IO)`.
   - Implement strict **fail-closed** recovery on `AEADBadTagException` / `GeneralSecurityException`: wipe corrupted DataStore file + Keystore alias, clear in-memory cache, and purge any legacy `evcs_session_prefs.xml` plaintext file — **never** falling back to plaintext `SharedPreferences`.
   - Provide one-time migration from legacy `evcs_secure_session` (if readable) and purge legacy plaintext `evcs_session_prefs.xml`.
   - Update `RoutingPreferencesManager` to accept `secureStorage: SessionStorage` for `KEY_GOOGLE_API_KEY` (wiring `KeystoreAesGcmStorage` in `create(context)` / `AppContainer`), migrating and deleting any legacy plaintext `google_api_key` from `evcs_routing_prefs`.
4. **Comprehensive Verification Test**:
   - Create `app/src/test/java/com/evcs/favorites/data/security/SecretsRedactionAndEncryptedStorageTest.kt`.

## Requirements
### Functional
- [x] Zero third-party secret string literals exist in `EvcsHmacSigner.kt`, `HereEvApiClient.kt`, `HereOAuthManager.kt`, or `EvcsApiClient.kt`.
- [x] `HereOAuthManager.getAccessToken()` executes **0 HTTP calls** when `accessKeyId` or `accessKeySecret` is blank.
- [x] `DebugLoggingInterceptor` redacts `apiKey=`, `t=`, `Cookie`, `Authorization`, `x-t`, `X-Goog-Api-Key`, `csrf`, `otp`, `email`, and `googleApiKey`, caps body reads at 2 KB, and skips `isOneShot()` bodies.
- [x] `DebugLogViewerCard` is only rendered when `BuildConfig.DEBUG` is `true`.
- [x] `SessionManager.create(context)` and `RoutingPreferencesManager.create(context)` store session cookies/tokens and `googleApiKey` encrypted via `KeystoreAesGcmStorage` (DataStore + Keystore AES-GCM), with zero plaintext downgrade on `AEADBadTagException`.
- [x] Legacy plaintext `evcs_session_prefs.xml` and plaintext `google_api_key` inside `evcs_routing_prefs` are deleted upon migration/initialization.

### Non-Functional
- [x] **No Deprecated Security Crypto:** `androidx.security:security-crypto` is removed from `app/build.gradle.kts` and `proguard-rules.pro` references are cleaned up.
- [x] **JVM Testability:** `KeystoreAesGcmStorage` accepts injectable `SecretCipher` and `DataStore<Preferences>` (or backing storage delegate) so full encryption/corruption tests execute on pure JVM without Android Keystore hardware.

## How to Implement
1. **Gradle & `BuildConfig` Secrets Injection (`app/build.gradle.kts`, `local.properties.example`)**:
   - Load `local.properties` safely and add `fun resolveBuildSecret(key: String): String = localProperties.getProperty(key)?.trim() ?: System.getenv(key)?.trim() ?: ""`.
   - In `defaultConfig`, define `buildConfigField` strings for `EVCS_HMAC_SECRET`, `HERE_EXTRACTED_API_KEY`, `EVCS_SEARCH_TOKEN`, `HERE_OAUTH_KEY_ID`, and `HERE_OAUTH_KEY_SECRET` (escape quotes cleanly).
   - Add `local.properties.example` at repo root listing these 5 keys with empty/example placeholders.
2. **Update Secret Consumers**:
   - `EvcsHmacSigner.kt`: replace hardcoded `SECRET_KEY` literal with `val DEFAULT_SECRET_KEY: String get() = BuildConfig.EVCS_HMAC_SECRET`; fail or warn cleanly if `secret.isBlank()` in `sign()` without crashing JVM tests that pass explicit test secrets.
   - `HereEvApiClient.kt`: `defaultApiKey: String? = BuildConfig.HERE_EXTRACTED_API_KEY.takeIf { it.isNotBlank() }`.
   - `HereOAuthManager.kt`: `accessKeyId: String = BuildConfig.HERE_OAUTH_KEY_ID`, `accessKeySecret: String = BuildConfig.HERE_OAUTH_KEY_SECRET`; in `getAccessToken()`, if `accessKeyId.isBlank() || accessKeySecret.isBlank()`, return `Result.failure(IllegalStateException("HERE OAuth credentials not configured"))` immediately before acquiring network resources.
   - `EvcsApiClient.kt`: `DEFAULT_SEARCH_TOKEN` -> `BuildConfig.EVCS_SEARCH_TOKEN`.
3. **Harden `DebugLoggingInterceptor.kt` & `RoutingSettingsModal.kt`**:
   - Mark `@Volatile var enabled: Boolean = BuildConfig.DEBUG`.
   - Add `redactUrl(HttpUrl)` replacing query parameter values for `apiKey`, `t`, `token`, `key`, `sig`, `access_token` with `[REDACTED]`.
   - Add `redactBodySnippet(String)` applying compiled regexes to mask `"csrf"`, `"otp"`, `"email"`, `"password"`, `"googleApiKey"`, `"uToken"` values.
   - In `extractRequestSnippet(RequestBody)`: if `body.isOneShot()` return `"[one-shot body omitted]"`; read via bounded `okio.Buffer` or `CountingSink` capped at 2048 bytes before `readUtf8()`.
   - In `RoutingSettingsModal.kt:300`: wrap `DebugLogViewerCard()` in `if (BuildConfig.DEBUG) { ... }`.
4. **Implement `SecretCipher` & `KeystoreAesGcmStorage` (`app/src/main/java/com/evcs/favorites/data/auth/KeystoreAesGcmStorage.kt` & `SessionManager.kt`)**:
   - Remove `implementation("androidx.security:security-crypto:1.1.0-alpha06")` from `app/build.gradle.kts` (retain `androidx.datastore:datastore-preferences:1.0.0`, which is now actively used).
   - Define `interface SecretCipher { fun encrypt(plaintext: ByteArray): ByteArray; fun decrypt(ciphertextWithIv: ByteArray): ByteArray }`.
   - Implement `AndroidKeystoreAesGcmCipher(keyAlias = "evplus_keystore_aes_gcm_v1")` generating an `AES/GCM/NoPadding` 256-bit `SecretKey` in `AndroidKeyStore` (`PURPOSE_ENCRYPT or PURPOSE_DECRYPT`, `BLOCK_MODE_GCM`, `ENCRYPTION_PADDING_NONE`, `randomizedEncryptionRequired = true`), prepending the 12-byte `cipher.iv` to ciphertext.
   - Implement `KeystoreAesGcmStorage(dataStore, cipher, ioScope, onCorruptionReset)` implementing `SessionStorage`:
     - Maintains `ConcurrentHashMap<String, String>` hydrated once in `warmUp()` (using a `CompletableDeferred<Unit>` or `Mutex` so `getString`/`putString` stay fast and consistent).
     - Each `putString(k, v)` updates the in-memory map immediately and launches persistence onto `ioScope` encrypting `v.encodeToByteArray()` -> Base64 string in `DataStore<Preferences>`.
     - On `AEADBadTagException` / `GeneralSecurityException` during `warmUp()` decryption: invoke `onCorruptionReset()` (wipes the DataStore file, deletes the Keystore alias, clears the in-memory map, and **never** creates or reads plaintext `SharedPreferences`).
     - Delete legacy `evcs_session_prefs` (`deleteSharedPreferences("evcs_session_prefs")` on API 24+) during initialization.
   - Replace `EncryptedSharedPrefsStorage` in `SessionManager.create(context)` (and `MainActivity.kt` warm-up) with `KeystoreAesGcmStorage.getInstance(context)`.
5. **Encrypt `googleApiKey` in `RoutingPreferencesManager.kt`**:
   - Add `private val secureStorage: SessionStorage = storage` parameter to `RoutingPreferencesManager` (preserving existing constructor callers in unit tests, and passing `KeystoreAesGcmStorage.getInstance(context)` in `RoutingPreferencesManager.create(context)`).
   - On `loadSettings()`, if `secureStorage.getString(KEY_GOOGLE_API_KEY)` is null/blank and legacy plaintext `storage.getString(KEY_GOOGLE_API_KEY)` is non-blank, migrate it into `secureStorage` and call `storage.remove(KEY_GOOGLE_API_KEY)`.
   - On `saveSettings()`, always persist `KEY_GOOGLE_API_KEY` into `secureStorage` and ensure `storage.remove(KEY_GOOGLE_API_KEY)` removes any plaintext copy.

## Files to Create/Modify
- `app/build.gradle.kts` — Inject 5 `BuildConfig` secret fields from `local.properties`/env; remove `security-crypto:1.1.0-alpha06`.
- `local.properties.example` — Document required local secret properties (no real secrets).
- `.github/workflows/android.yml` — Pass secret env vars (`EVCS_HMAC_SECRET`, `HERE_EXTRACTED_API_KEY`, `EVCS_SEARCH_TOKEN`, etc.) from GitHub Secrets during CI release build.
- `app/proguard-rules.pro` — Remove stale `androidx.security.crypto.**` rule.
- `app/src/main/java/com/evcs/favorites/data/crypto/EvcsHmacSigner.kt` — Read default secret from `BuildConfig.EVCS_HMAC_SECRET`.
- `app/src/main/java/com/evcs/favorites/data/network/here/HereEvApiClient.kt` — Read default API key from `BuildConfig.HERE_EXTRACTED_API_KEY`.
- `app/src/main/java/com/evcs/favorites/data/network/here/HereOAuthManager.kt` — Read OAuth credentials from `BuildConfig`; short-circuit when blank.
- `app/src/main/java/com/evcs/favorites/data/api/EvcsApiClient.kt` — Read default search token from `BuildConfig.EVCS_SEARCH_TOKEN`.
- `app/src/main/java/com/evcs/favorites/data/logging/DebugLoggingInterceptor.kt` — `@Volatile`, URL/header/body redaction, 2 KB cap, `isOneShot()` guard.
- `app/src/main/java/com/evcs/favorites/ui/components/RoutingSettingsModal.kt` — Guard `DebugLogViewerCard()` with `BuildConfig.DEBUG`.
- `app/src/main/java/com/evcs/favorites/data/auth/KeystoreAesGcmStorage.kt` — New `SecretCipher`, `AndroidKeystoreAesGcmCipher`, and `KeystoreAesGcmStorage`.
- `app/src/main/java/com/evcs/favorites/data/auth/SessionManager.kt` — Point `SessionManager.create()` and `EncryptedSharedPrefsStorage` alias/adapter to `KeystoreAesGcmStorage` without plaintext fallback.
- `app/src/main/java/com/evcs/favorites/data/repository/EvcsRepository.kt` & `MainActivity.kt` — Update warm-up / legacy storage migration references cleanly.
- `app/src/main/java/com/evcs/favorites/data/routing/RoutingPreferencesManager.kt` — Persist `googleApiKey` exclusively in `secureStorage` and purge plaintext copies.
- `app/src/test/java/com/evcs/favorites/data/security/SecretsRedactionAndEncryptedStorageTest.kt` — Single comprehensive test file.

## Dependencies
- Phase 01 (ensures CI and test suite baseline are operational).

## Constraints
- **NEVER** commit real API keys, HMAC secrets, or OAuth secrets into `local.properties.example`, `app/build.gradle.kts`, or test files (tests must use clearly synthetic dummy values like `"test-hmac-secret"`).
- **NEVER** fall back to plaintext `SharedPreferences` on Keystore or `AEADBadTagException` failures.
- Preserve existing `SessionStorage` interface method signatures (`getString`, `putString`, `remove`, `clear`, `warmUp`) so callers require minimal changes.

## Acceptance Criteria
- [x] `grep` across `app/src/main/` finds none of the previously hardcoded third-party secret literals.
- [x] `HereOAuthManager` with blank credentials returns `Result.failure` with `networkRequestCount == 0`.
- [x] `DebugLoggingInterceptor` redacts `apiKey`, `t`, `Cookie`, `Authorization`, `x-t`, `csrf`, `otp`, and `email` in logged entries.
- [x] `KeystoreAesGcmStorage` encrypts values on disk, recovers from `AEADBadTagException` by clearing state (fail-closed, zero plaintext fallback), and `RoutingPreferencesManager` stores `googleApiKey` only in `secureStorage`.
- [x] `SecretsRedactionAndEncryptedStorageTest` passes 100%.

## Single Comprehensive File-Based Test
**File:** `app/src/test/java/com/evcs/favorites/data/security/SecretsRedactionAndEncryptedStorageTest.kt`  
**Verification Scenarios:**
1. Source-hygiene check verifying `EvcsHmacSigner.kt`, `HereEvApiClient.kt`, `HereOAuthManager.kt`, and `EvcsApiClient.kt` do not contain hardcoded production credential literals.
2. `HereOAuthManager` with blank `accessKeyId`/`accessKeySecret` + `MockWebServer` confirms 0 HTTP requests dispatched and clean `Result.failure`.
3. `DebugLoggingInterceptor` against `MockWebServer` asserts `?apiKey=`, `?t=`, `Cookie`, `Authorization`, `x-t`, `csrf`, `otp`, and `email` are replaced with `[REDACTED]` in `AppDebugLogger` entries, and `isOneShot()` request bodies are skipped without consuming the stream.
4. `KeystoreAesGcmStorage` with an in-memory DataStore/Preferences fake and deterministic `SecretCipher` verifies encrypted round-trip persistence across instances, and verifies simulated `AEADBadTagException` triggers fail-closed wipe (empty session, reset callback invoked, zero plaintext writes).
5. `RoutingPreferencesManager` verifies `googleApiKey` is written to `secureStorage`, migrated out of legacy `PlainSharedPrefsStorage` (`storage`), and deleted from plaintext storage.
6. **Command:** `./gradlew :app:testDebugUnitTest --tests "com.evcs.favorites.data.security.SecretsRedactionAndEncryptedStorageTest"`
