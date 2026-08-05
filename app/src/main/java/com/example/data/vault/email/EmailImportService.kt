package com.example.data.vault.email

import android.net.Uri
import com.example.data.model.BaseVaultItem
import com.example.data.vault.email.model.EmailContentPayload

interface EmailImportService {
    suspend fun createEmailAccount(
        displayName: String,
        contentPayload: EmailContentPayload,
        isFavorite: Boolean = false,
        isPinned: Boolean = false,
        tags: List<com.example.data.model.VaultTag> = emptyList()
    ): Result<BaseVaultItem>

    suspend fun updateEmailAccount(
        itemId: String,
        displayName: String,
        contentPayload: EmailContentPayload,
        isFavorite: Boolean,
        isPinned: Boolean,
        tags: List<com.example.data.model.VaultTag>
    ): Result<BaseVaultItem>

    suspend fun addAttachment(
        emailItemId: String,
        uri: Uri,
        filename: String
    ): Result<BaseVaultItem>

    suspend fun deleteAttachment(
        emailItemId: String,
        attachmentId: String
    ): Result<BaseVaultItem>
}
