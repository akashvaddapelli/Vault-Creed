# RELEASE_CHECKLIST.md – Android Helper Release & Verification Standard

This document outlines the final validation, quality assurance, security compliance, deployment procedures, and maintenance guidelines for **Android Helper**.

---

## 1. Security Checklist

- [x] **Zero-Disk Trace**: Decryption occurs exclusively in-memory; decrypted buffers are wiped after use.
- [x] **Hardware-backed Encryption**: Cryptographic keys are generated and stored in Android Keystore with fallback handling for standard TEE specs (`AES/GCM/NoPadding`).
- [x] **Password Derivation**: Backup encryption and Vault PIN hashing leverage **PBKDF2-HMAC-SHA256 with 100,000 iterations** (with backward compatibility fallback for legacy 10,000 iteration archives).
- [x] **Layered Authentication**: TOTP verification (Microsoft Authenticator spec) governs launch access; Vault PIN re-verification strictly gates Level 2 protected modules.
- [x] **FLAG_SECURE**: Applied dynamically to secure screens and dialogs (`SecureImageViewer`, `SecureVideoPlayer`, `SecureDocumentViewer`, `PasswordDetailModal`) to block screenshotting and recents preview generation.
- [x] **Encrypted Metadata & Search History**: Search history is persisted using Keystore AES-256-GCM encryption with auto-expiration (30 days) and hard caps (50 entries).
- [x] **Audit Trail Integrity**: Audit logs are compressed and archived into encrypted zip payloads (`audit_archives/`) before purging.
- [x] **No Hardcoded Secrets**: All API keys, secrets, and credentials strictly read from environment or user inputs.

---

## 2. Performance Checklist

- [x] **Lazy Layout Optimization**: All lists, grids, and galleries (`LazyColumn`, `LazyVerticalGrid`) use stable item keys.
- [x] **Metadata Indexing**: SQLite queries strictly load non-sensitive metadata for UI lists, avoiding premature file decryption.
- [x] **Memory Zeroization**: ByteArray buffers used in decryption pipelines are explicitly wiped (`fill(0)`).
- [x] **Media Streaming**: Video player uses `SecureVaultDataSource` with customized buffer allocation without writing decrypted files to disk.
- [x] **Asynchronous I/O**: Operations executed off the main thread via `Dispatchers.IO` and coroutine scopes.

---

## 3. QA Checklist

- [x] **Edge-to-Edge Support**: Safe area insets handled using Material 3 `Scaffold` and `WindowInsets`.
- [x] **Theme Support**: Seamless theme rendering in both Light and Dark modes.
- [x] **Diagnostic Launch Cover**: 30-second lockout policy triggers after repeated failed TOTP validation attempts.
- [x] **Storage Quotas**: Storage Health Dashboard displays capacity, checksum integrity, and quarantine metrics accurately.
- [x] **Vault Category Isolation**: Verification of Image, Video, Document, Password, Notes, and Email Vaults.

---

## 4. Accessibility Checklist

- [x] **Touch Target Size**: Minimum 48dp x 48dp on all interactive elements.
- [x] **Content Descriptions**: Present on all non-decorative icons and action buttons.
- [x] **Dynamic Typography**: Scales cleanly with system font scale adjustments without truncation.
- [x] **Screen Reader Compatibility**: TalkBack descriptions for screen titles, dialogs, and cards.

---

## 5. Release Checklist

- [x] **Build Target**: Min SDK 24, Target SDK 34, Compile SDK 34.
- [x] **Dependencies**: Verified cleanly resolved via `compile_applet` and Android Lint.
- [x] **Debug Logging**: Cleaned and stripped from release targets.
- [x] **Resource & Code Shrinking**: Enabled via AGP configuration.

---

## 6. Testing Checklist

- [x] **Local JVM Unit Tests**: Robolectric test setup for CUJ verification (`testDebugUnitTest`).
- [x] **Roborazzi Screenshot Tests**: Visual layout verification for key Jetpack Compose screens.
- [x] **Security Flow Tests**: PIN hashing, TOTP validation, and encryption/decryption round-trip tests.

---

## 7. Deployment Checklist

1. Execute full Gradle compilation check (`compile_applet`).
2. Run standard Android Lint (`lint_applet`) to ensure zero fatal build errors.
3. Generate signed APK/AAB via standard Gradle release tasks.
4. Verify checksum integrity of release artifacts.

---

## 8. Known Limitations

- **Instrumented UI Tests**: Execution environment lacks an active ADB/emulator connection; JVM local tests (Robolectric) are utilized for unit and integration testing.
- **Biometric Authentication**: Biometrics are intentionally prohibited by `AGENTS.md` and `ARCHITECTURE_LOCK.md` to prevent coerced unlock vectors.

---

## 9. Maintenance & Future Roadmap Guidelines

- Maintain strict compliance with `AGENTS.md`, `ARCHITECTURE_LOCK.md`, `VAULT_MODULE_GUIDELINES.md`, and `SYSTEM_ARCHITECTURE.md`.
- Never create parallel storage, database, or encryption services. Extend existing components.
- Retain backward compatibility for PBKDF2 iterations and database schema migrations.
