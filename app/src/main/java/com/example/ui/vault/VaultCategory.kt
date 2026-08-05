package com.example.ui.vault

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector

enum class VaultCategoryType {
    IMAGES,
    VIDEOS,
    DOCUMENTS,
    PASSWORDS,
    NOTES,
    EMAILS,
    FAVORITES,
    RECENT
}

data class VaultCategoryItem(
    val type: VaultCategoryType,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val itemCountText: String,
    val testTag: String
) {
    companion object {
        fun getAllCategories(): List<VaultCategoryItem> {
            return listOf(
                VaultCategoryItem(
                    type = VaultCategoryType.IMAGES,
                    title = "Images",
                    subtitle = "Photos & Visual media",
                    icon = Icons.Default.Image,
                    itemCountText = "0 items",
                    testTag = "vault_category_images"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.VIDEOS,
                    title = "Videos",
                    subtitle = "Recorded clips & movies",
                    icon = Icons.Default.Videocam,
                    itemCountText = "0 items",
                    testTag = "vault_category_videos"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.DOCUMENTS,
                    title = "Documents",
                    subtitle = "PDFs, Text & Spreadsheets",
                    icon = Icons.Default.Description,
                    itemCountText = "0 items",
                    testTag = "vault_category_documents"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.PASSWORDS,
                    title = "Passwords",
                    subtitle = "Credentials & Login keys",
                    icon = Icons.Default.VpnKey,
                    itemCountText = "0 entries",
                    testTag = "vault_category_passwords"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.NOTES,
                    title = "Notes",
                    subtitle = "Encrypted personal notes",
                    icon = Icons.Default.StickyNote2,
                    itemCountText = "0 notes",
                    testTag = "vault_category_notes"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.EMAILS,
                    title = "Emails",
                    subtitle = "Protected communication archives",
                    icon = Icons.Default.Email,
                    itemCountText = "0 threads",
                    testTag = "vault_category_emails"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.FAVORITES,
                    title = "Favorites",
                    subtitle = "Starred secure items",
                    icon = Icons.Default.Star,
                    itemCountText = "0 starred",
                    testTag = "vault_category_favorites"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.RECENT,
                    title = "Recent",
                    subtitle = "Recently accessed vault items",
                    icon = Icons.Default.History,
                    itemCountText = "0 recent",
                    testTag = "vault_category_recent"
                )
            )
        }
    }
}
