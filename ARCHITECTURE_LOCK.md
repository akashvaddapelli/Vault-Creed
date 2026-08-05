# Architecture Lock & Stability Specification

This document certifies that the core foundation of **Android Helper** is frozen and finalized as of Prompt #9 / Step 9. All completed architectural, security, storage, and data layers are locked. Future development turns must strictly extend these established components rather than redesigning, replacing, or refactoring them.

---

## Frozen & Finalized Architectural Layers

The following system layers are officially locked and marked **FINAL**:

1. **Project Architecture**:
   - Clean Architecture pattern (`data`, `domain`, `security`, `ui` package isolation).
   - SOLID principle design, strict contract-driven service abstractions.

2. **Security Layer**:
   - Hardware-backed **Android Keystore AES-256-GCM** encryption for Level 3 cryptographic secrets.
   - PBKDF2-HMAC-SHA256 password hashing with salt (`PinHasher`).
   - Software/TEE Keystore fallback preserving cryptographic guarantees (`EncryptionServiceImpl`).

3. **Authentication**:
   - Mandatory Layered Authentication Flow (`Diagnostic Validation Code` → `Dashboard` → `Vault PIN`).
   - Independent authentication states (TOTP session layer vs. Vault PIN unlock state).
   - Zero-biometrics policy and zero-emergency-wipe mandate.

4. **Diagnostic Launch Flow & Screen**:
   - Diagnostic validation UI and randomized cover screen.
   - Auto-lock & background timeout handling returning to Diagnostic Launch Screen.

5. **TOTP Authentication**:
   - Microsoft Authenticator TOTP time-based one-time password verification engine.
   - 30-second lockout policy for rate-limiting invalid attempts.

6. **Vault PIN Authentication**:
   - Vault re-verification requirement for every Level 2 protected module entry.
   - Ephemeral memory handling without stale PIN caching.

7. **Vault Module & Data Layer**:
   - Metadata-only search indexing without indexing plaintext contents.
   - Unified metadata model (`BaseVaultItem`, `VaultItemPayload`, `VaultCategoryType`).

8. **Storage Contracts & Storage Engine**:
   - `StorageService`, `MetadataService`, `EncryptionService`, `IntegrityService`, `StorageRepository`, `ImportService`, `ExportService`, `TrashService`, `ThumbnailService`, `SessionStorageService`, `CacheService`.
   - Structural directory layout (`vault/images`, `videos`, `documents`, `passwords`, `notes`, `emails`, `thumbnails`, `trash`, `quarantine`, `temp`).
   - Ephemeral in-memory decrypted payload handling (`SessionStorageServiceImpl`) with explicit byte-zeroing.

9. **Room Metadata Schema**:
   - `VaultDatabase` (v1) with `VaultItemEntity`, `TagEntity`, `RecentActivityEntity`, `AuditLogEntity`.
   - `VaultDao`, `TagDao`, `RecentActivityDao`, `AuditLogDao`.

10. **Encryption & Integrity Services**:
    - AES-256-GCM IV packing (`iv + ciphertext`) and key profile rotation support.
    - SHA-256 checksum calculation, verification, and quarantine routing for corrupted payloads.

11. **Storage Health**:
    - `StorageHealthService` and `StorageHealthMetrics` internal diagnostic engine.

12. **Storage Statistics**:
    - `StorageStatisticsService`, `VaultStorageStatistics`, `CategoryStatistics` for multi-category aggregation.

13. **Audit Logging**:
    - `AuditLogService` and `AuditLogEntity` internal event logging engine (`AuditEventType`, `AuditLogSeverity`).

14. **Storage Configuration**:
    - `StorageConfigurationService` and `StorageConfiguration` centralized settings flow.

---

## Extension Rules for Future Milestones

- **Extension Only**: All upcoming feature modules (Gallery, Media, Documents, Passwords, Notes, Emails, Settings) must interface with the Storage Engine exclusively through the existing `StorageRepository`, `StorageService`, `MetadataService`, and specialized contracts.
- **No Parallel Engines**: Do NOT build parallel storage or database layers.
- **Backward Compatibility**: Preserve existing database schemas, entity structures, and encryption profiles.

---

## Vault Module Standard

- **Unified Specification**: All current and future Vault modules (such as Secure Notes or Email Vault) must strictly comply with the standards set forth in **[VAULT_MODULE_GUIDELINES.md](VAULT_MODULE_GUIDELINES.md)**.
- **Mandatory Requirements**: Every new module must implement standard structures including:
  - Ephemeral zero-disk encryption flows utilizing `EncryptionService`
  - Ephemeral raw memory zeroing (buffer erasure with `.fill(0)`)
  - Integration with the centralized `MetadataService`, `StorageService`, and `TrashService`
  - Comprehensive audit logging via `AuditLogService`
  - Integration with `StorageStatisticsService` for centralized rolled-up metrics
  - Multi-layered authentication requiring Vault PIN validation upon entry.

