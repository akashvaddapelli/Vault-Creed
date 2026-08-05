# Vault Module Engineering Guidelines & Canonical Specification

This document serves as the **canonical engineering specification** for every Vault module in the **Android Helper** application. It enforces strict structural, security, performance, and API consistency across the codebase. All existing modules must maintain compliance, and any future modules must implement these exact patterns without duplication.

---

## 1. Standard Module Structure

Every Vault module must be organized into a clean, decoupled architecture within the `data` and `ui` packages:
- **UI Package**: `com.example.ui.vault.<module_name>/`
- **Data Package**: `com.example.data.vault.<module_name>/`

The module must include the following core capabilities and components:

### 1.1. Import Pipeline
- **Role**: Handles picking, reading, parsing, validating, and saving external inputs (URIs, files, manual text entries) to the encrypted vault.
- **Contract**: `com.example.data.vault.<module_name>.<ModuleName>ImportService`
- **Implementation**: Realized via a concrete service class returning a coroutine `Flow` that streams progress updates using standardized progress/status states.
- **No Disk Trace**: Raw input streams must be consumed directly, processed in memory, encrypted, and written to secure storage. Temporary decrypted files are strictly forbidden.

### 1.2. Metadata Model
- **Role**: Defines the basic attributes of a protected item.
- **Contract**: Inherits from `com.example.data.model.BaseVaultItem`.
- **Rule**: All common attributes (ID, Title, created/modified dates, tags, size, etc.) must be defined in `BaseVaultItem`. Module-specific models must **never** duplicate these fields.

### 1.3. Payload Model
- **Role**: Models the category-specific metadata.
- **Contract**: Polymorphic sealed interface subclasses in `com.example.data.model.VaultItemPayload`.
- **Examples**:
  - `VaultItemPayload.Image` (with dimensions, orientation, mimeType, HDR flags, etc.)
  - `VaultItemPayload.Video` (with duration, frame rate, resolution, codec, etc.)
  - `VaultItemPayload.Document` (with documentType, pageCount, mimeType, etc.)
  - `VaultItemPayload.Password` (with websiteUrl, username, encryptedPasswordRef, history, etc.)

### 1.4. Room Metadata Mapping
- **Role**: Map file metadata to and from database entities.
- **Contract**: Handled via `VaultItemEntity` and mapped cleanly using mapper classes like `VaultEntityMapper` to keep Room entities separate from domain model representations.
- **Rule**: Payloads on disk are encrypted. Only non-sensitive indices, hashes, category enums, and non-identifying metadata reside in the SQLite database schema.

### 1.5. Encryption Pipeline
- **Role**: Perform fast, streaming or batch AES-256-GCM encryption/decryption of raw inputs.
- **API Reuse**: Must leverage the centralized `EncryptionService` to guarantee hardware-backed key generation via Android Keystore.
- **Key Rotation**: Every payload must contain an IV prefix (`iv + ciphertext`) to support rotating master keys or session keys cleanly.

### 1.6. Duplicate Detection
- **Role**: Prevent duplicate files from consuming physical storage and polluting indexes.
- **Mechanism**: Compute a cryptographically secure hash (SHA-256) of the plaintext payload *before* encryption. Compare the hash against the index in `VaultItemEntity`.
- **Resolution**: Prompt the user or automatically merge, reporting duplicated counts in the import progress state.

### 1.7. Integrity Verification
- **Role**: Continuously check for storage corruption or unauthorized file tampering.
- **Mechanism**: Leverage `IntegrityService` to periodically cross-reference SHA-256 hashes of decrypted payloads with database indexes.
- **Action**: Flag corrupt files and route them to safe quarantine directories if integrity checks fail.

### 1.8. Secure Viewer
- **Role**: Provide safe, interactive visualizers/readers for protected payloads.
- **Component**: Composable named `Secure<ModuleName>Viewer` or screen-level player.
- **Window Protection**: Must respect the application-level `FLAG_SECURE` setting, blocking screenshots, screen recordings, and system-level task switcher caching.

### 1.9. Statistics Dashboard
- **Role**: Roll up spatial and categoric metrics to the dashboard.
- **API Reuse**: Use the centralized `StorageStatisticsService` to aggregate item counts, file size distribution, and system-wide storage health metrics.

### 1.10. Search, Sorting, & Filtering
- **Role**: Enable high-performance, dynamic discovery of items inside the category view.
- **Search**: Bound strictly to **metadata-only fields** (titles, tag names, display names). Plaintext search of encrypted contents is forbidden.
- **Sorting**: Support standard enums (Date Created, Title, File Size) in ascending/descending directions.
- **Filtering**: Support filtering by custom tags, category labels, and favorite status.

### 1.11. Collections, Labels, & Favorites
- **Role**: Organize items into customizable folders or priority states.
- **Implementation**: Handled globally via the database schema and common models. Items can be marked as `isFavorite` (flagged in `BaseVaultItem`) or tagged with custom `TagEntity` instances representing labels or collections.

### 1.12. Pinning
- **Role**: Keep critical files pinned to the top of list displays.
- **Implementation**: Enforced via the `isPinned` boolean attribute in `BaseVaultItem`. Sorting engines must prioritize pinned items by default.

### 1.13. Secure Trash
- **Role**: Soft-delete items without immediately purging them from disk.
- **API Reuse**: Implement soft-deletions using `TrashService` to mark metadata status as deleted. Moving files into a distinct encrypted folder structure on disk (`vault/trash`) allows a 30-day grace period before physical disk sector overwriting.

### 1.14. Export Pipeline
- **Role**: Support exporting selected items back to public system directories.
- **Security constraint**: Require re-entering the **Vault PIN** before performing exports. Immediately overwrite in-memory plaintexts after writing to external storage.

### 1.15. Audit Logging
- **Role**: Log all lifecycle, access, modification, and export events for forensic verification.
- **API Reuse**: Leverage `AuditLogService` to persist `AuditLogEntity` entries detailing action severity, event type, and details.

### 1.16. Session Cleanup & Zero-Disk Trace
- **Role**: Eliminate any plaintexts left behind by operating systems or hardware buffers.
- **Rules**:
  - Decrypt payloads directly in memory (as byte arrays or temporary bitmaps).
  - Explicitly overwrite decrypted memory segments using `.fill(0)` or native zeroization mechanisms immediately after rendering.
  - Recycle and release references to decoded bitmaps (`bitmap.recycle()`) during Composable cleanup.

### 1.17. Accessibility
- **Role**: Ensure the interface is usable by people with disabilities.
- **Standards**: Minimum touch targets of `48.dp`, precise, non-redundant `contentDescription` mappings, and custom TestTags (`testTag("...")`) to facilitate automated accessibility and visual-regression sweeps.

### 1.18. Unit Testing & Documentation
- **Role**: Prevent architectural regressions and ensure clarity.
- **Practice**: Accompany each module with Robolectric/Roborazzi tests where appropriate, and document specific module behaviors.

---

## 2. Standardized Folder & Class Blueprint

Every vault module must structure its files according to this uniform template:

### 2.1. File Directory Blueprint
```
/app/src/main/java/com/example/
  ├── data/
  │    └── vault/
  │         └── <module_name>/
  │              ├── <ModuleName>ImportService.kt        // Interface
  │              ├── <ModuleName>ImportServiceImpl.kt    // Implementation
  │              ├── <ModuleName>FormatValidator.kt      // Input validation
  │              ├── <ModuleName>MetadataExtractor.kt    // Parses EXIF/header data
  │              └── model/
  │                   └── <ModuleName>ImportModels.kt    // DTOs and progress structures
  └── ui/
       └── vault/
            └── <module_name>/
                 ├── <ModuleName>Card.kt                 // Component card
                 ├── <ModuleName>VaultScreen.kt          // Category view Screen
                 ├── <ModuleName>VaultViewModel.kt       // MVVM ViewModel
                 ├── <ModuleName>VaultDialogs.kt         // Dialogs
                 └── Secure<ModuleName>Viewer.kt         // Ephemeral Decrypted Viewer Composable
```

---

## 3. Strict Security & Zero-Memory Wipe Mandates

1. **Explicit Memory Overwrite**: When decrypting files in memory, the returned raw `ByteArray` must be zeroed out immediately after decoding:
   ```kotlin
   val decryptedBytes = storageRepository.getItemRawBytes(itemId).getOrThrow()
   val bitmap = BitmapFactory.decodeByteArray(decryptedBytes, 0, decryptedBytes.size)
   decryptedBytes.fill(0) // Explicitly clear sensitive byte buffers
   ```
2. **Strict ViewModel Factory DI**: Every Vault ViewModel must be instantiated with context and dependencies routed through the existing static services via custom `ViewModelProvider.Factory` structures to ensure singletons remain shared.
3. **Double Authentication Boundary**: A successful TOTP verification only unlocks the navigation screen layer. Every transit from the Dashboard into an active Vault module (Image, Password, Document, Video) MUST prompt for the Vault PIN. Once a module screen is dismissed or the app is backgrounded, the PIN state is discarded.
4. **Hardware Key Enclosure**: Encryption master keys must never be output to log consoles, cache files, or memory states that can leak in crash logs.

---

## 4. Performance & Resource Reuse Blueprint

1. **Lazy Grids and Columns**: All items must render using lazy layout configurations (`LazyColumn` or `LazyVerticalGrid`) with unique stable item keys (`key = { it.metadata.id }`) to avoid complete list re-renders.
2. **On-Demand Decryption**: Never decrypt a full payload simply to display a list thumbnail. Instead, check the system thumbnail cache using `ThumbnailService` or generate low-resolution encrypted previews that do not expose the master file.
3. **No Memory Leaks**: Clear viewer bitmaps on Composable disposal:
   ```kotlin
   DisposableEffect(Unit) {
       onDispose {
           viewModel.purgeSessionMemory()
       }
   }
   ```
4. **Metadata Caching**: Keep Room database indices updated so that general sorting and filtering do not require filesystem reads.
