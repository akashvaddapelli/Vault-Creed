# Architectural Guidelines & Roadmap for Android Helper

This document defines the core architectural decisions and security principles for the **Android Helper** application. All future development turns must strictly adhere to these rules.

---

## Core Architectural & Security Principles

### 1. No Emergency Wipe Feature
- **Decision:** Do NOT implement an automatic emergency wipe or data destruction feature.
- **Rationale:** Data safety is paramount. Automatic data deletion creates unacceptable risk of permanent loss due to software bugs, accidental invalid entries, or edge cases.
- **Alternative:** Rely on the 30-second lockout policy backed by encrypted storage to rate-limit invalid authentication attempts.

### 2. Single Cover Layer (Diagnostic Launch Screen)
- **Decision:** Do NOT implement a secondary fake crash or fake error screen.
- **Rationale:** The randomized Diagnostic Launch Screen already satisfies the cover/privacy requirement by presenting the app as an internal diagnostic tool requiring a "Diagnostic Validation Code."
- **Alternative:** Keep the cover UI clean, maintainable, and cohesive.

### 3. Strictly No Biometric Authentication
- **Decision:** Do NOT implement Fingerprint, Face Unlock, or BiometricPrompt authentication.
- **Allowed Auth Factors:**
  1. **Microsoft Authenticator TOTP** (for Diagnostic Validation Code on app launch)
  2. **Vault PIN** (PBKDF2-HMAC-SHA256 hashed, required to unlock the Vault and sensitive modules)

### 4. Mandatory Layered Authentication Flow
The execution flow must strictly follow this sequence:
```
Application Launch
   ↓
Check Onboarding Status (If incomplete → Onboarding Screen)
   ↓
Diagnostic Launch Screen
   ↓
Diagnostic Validation Code (Microsoft Authenticator TOTP)
   ↓
Dashboard (Navigation Layer Only)
   ↓
Vault PIN (PBKDF2-HMAC-SHA256)
   ↓
Vault / Encrypted Storage
```

### 5. Dashboard Isolation (Navigation Layer Only)
- The **Dashboard** is strictly a navigation and status overview screen.
- **Zero Sensitive Data:** Protected content, secret keys, or decrypted data must NEVER be displayed or cached directly on the Dashboard.
- **Mandatory Re-Authentication:** Every access to protected modules (Vault, Documents, Notes, Media, Passwords) must explicitly prompt for the **Vault PIN**.
- **No Caching Unlocked State:** The Dashboard must never cache an unlocked Vault state. Every Vault entry requires entering the PIN again unless a future user-configurable session timeout setting explicitly allows a short unlock window.

### 6. Auto-Lock & Background Timeout Behavior
- When the application is sent to the background for longer than the user-configured timeout, it must automatically lock and return to the **Diagnostic Launch Screen**, requiring a fresh TOTP code upon resume.

### 7. Modular Clean Architecture
- Maintain clear separation of concerns across `data`, `domain`, `security`, and `ui` packages.
- All sensitive persistent keys (TOTP secret, recovery codes, recovery email, PIN salt & hash) must remain protected using **Android Keystore AES-256-GCM** hardware-backed encryption.

---

## Session Security & Decryption Rules

1. **TOTP Authentication**: Unlocks the application session layer only (Diagnostic Launch Screen → Dashboard).
2. **Vault PIN Authentication**: Unlocks only the Vault / protected modules.
3. **Dashboard Isolation**: Access to the Dashboard NEVER implies or grants Vault access.
4. **Mandatory Vault PIN Re-verification**: Every entry to the Vault requires entering the Vault PIN.
5. **Background Timeout**: Backgrounding the app invalidates the application session and requires a fresh TOTP code upon return.
6. **No Stale PIN Caching**: The Vault PIN must never remain cached in memory beyond the configured session policy.
7. **Independent Auth States**: Application session state (TOTP verified) and Vault unlock state (Vault PIN verified) must remain strictly independent.
8. **Ephemeral Decryption**:
   - Never store decrypted files or payload data permanently.
   - Decrypt data on-demand only when needed for viewing or editing.
   - Immediately release in-memory decrypted byte arrays and resources after viewing.
   - Temporary decrypted files must never remain on disk.

---

## Data Classification Policy

The application manages data across three strict security tiers:

### Level 1 – Public UI
- **Examples**: Dashboard, Settings, Storage Statistics, App Theme, Non-sensitive Preferences.
- **Access Level**: Accessible only after successful TOTP authentication via the Diagnostic Launch Screen.

### Level 2 – Protected Vault
- **Examples**: Images, Videos, Documents, Passwords, Notes, Emails, Favorites, Recent Files.
- **Access Level**: Requires explicit Vault PIN re-verification every time access is requested.

### Level 3 – Cryptographic Secrets
- **Examples**: TOTP Secret, Recovery Codes, Vault PIN Hash & Salt, AES Master Encryption Keys.
- **Access Level**:
  - Never exposed to the UI or logged in debug output.
  - Protected using hardware-backed **Android Keystore AES-256-GCM** encryption.
  - Accessible strictly through dedicated security components (`SecurityPreferences`, `KeystoreHelper`, `PinHasher`).
  - No feature or UI module may directly access cryptographic secrets.

---

## Data Model Rules

1. **Globally Unique Identifiers**: Every protected item must have a globally unique identifier (UUID).
2. **Single Category Assignment**: Every protected item must belong to exactly one primary category.
3. **Common Metadata Schema**: All protected items share common metadata:
   - ID (UUID)
   - Title
   - Created At
   - Modified At
   - Favorite (Boolean flag)
   - Tags
   - Size (Bytes)
   - Encryption Version
4. **Metadata-Only Search Indexing**: Search indexes strictly metadata. Protected file contents are never indexed in plaintext.
5. **Unified Metadata Structure**: The application must never duplicate metadata structures across categories. Shared metadata must be defined once and reused across all vault item types.

---

## Architecture Freeze Directive

1. **Stable Foundation**: Completed architecture (Security Layer, Authentication, Diagnostic Flow, Vault Data Layer, Storage Contracts, Storage Engine, Room Schema, Storage Health, Statistics, Audit Logging, and Configuration) is strictly locked and stable.
2. **No Redesign**: Do NOT redesign, replace, or re-architect completed layers.
3. **No Model Renaming**: Do NOT rename established data models, entities, or enum contracts.
4. **No Parallel Implementations**: Do NOT create parallel storage, database, or encryption services.
5. **Strict Extension**: Extend existing architecture and services rather than rebuilding them.
6. **Defect-Only Refactoring**: Refactoring is permitted strictly when fixing verified bugs or critical security issues.
7. **Full Backward Compatibility**: All changes must preserve backward compatibility with existing Room DB schemas and Keystore parameters.
8. **Clean Architecture & SOLID**: Maintain Clean Architecture package isolation and SOLID contract implementations across all feature development.
9. **Vault Module Guidelines**: Every current and future Vault module must adhere strictly to **[VAULT_MODULE_GUIDELINES.md](VAULT_MODULE_GUIDELINES.md)**.
10. **Existing Implementation Freeze**: All completed modules (Image, Password, Document, Video Vaults) are officially frozen.
11. **Strict Reusability Mandate**: Future work must extend, never duplicate. All features must reuse the existing core storage engine (`StorageRepository`, `StorageService`), `EncryptionService`, `MetadataService`, `AuditLogService`, `TrashService`, `ExportService`, and shared collections/labels systems.




