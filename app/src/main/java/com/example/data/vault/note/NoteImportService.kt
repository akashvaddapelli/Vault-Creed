package com.example.data.vault.note

import android.net.Uri
import com.example.data.model.BaseVaultItem
import com.example.data.vault.note.model.NoteContentPayload
import kotlinx.coroutines.flow.Flow

sealed interface NoteImportState {
    object Preparing : NoteImportState
    data class Validating(val info: String) : NoteImportState
    object Encrypting : NoteImportState
    data class Success(val item: BaseVaultItem) : NoteImportState
    data class Failed(val error: Throwable) : NoteImportState
}

interface NoteImportService {
    suspend fun createNote(
        title: String,
        contentPayload: NoteContentPayload,
        isFavorite: Boolean = false,
        isPinned: Boolean = false,
        tags: List<com.example.data.model.VaultTag> = emptyList()
    ): Result<BaseVaultItem>

    suspend fun updateNote(
        itemId: String,
        title: String,
        contentPayload: NoteContentPayload,
        isFavorite: Boolean,
        isPinned: Boolean,
        tags: List<com.example.data.model.VaultTag>,
        modificationSummary: String
    ): Result<BaseVaultItem>

    fun importNoteFromUri(uri: Uri, customTitle: String? = null): Flow<NoteImportState>
}
