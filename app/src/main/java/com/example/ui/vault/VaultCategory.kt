package com.example.ui.vault

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector
import com.example.data.model.VaultCategoryType

data class VaultCategoryItem(
    val type: VaultCategoryType,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val itemCountText: String,
    val testTag: String
) {
    companion object {
        private fun formatCount(count: Int, singular: String, plural: String): String {
            return if (count == 1) "$count $singular" else "$count $plural"
        }

        fun getAllCategories(counts: Map<VaultCategoryType, Int> = emptyMap()): List<VaultCategoryItem> {
            return listOf(
                VaultCategoryItem(
                    type = VaultCategoryType.IMAGES,
                    title = "Images",
                    subtitle = "Photos & Visual media",
                    icon = Icons.Default.Image,
                    itemCountText = formatCount(counts[VaultCategoryType.IMAGES] ?: 0, "item", "items"),
                    testTag = "vault_category_images"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.VIDEOS,
                    title = "Videos",
                    subtitle = "Recorded clips & movies",
                    icon = Icons.Default.Videocam,
                    itemCountText = formatCount(counts[VaultCategoryType.VIDEOS] ?: 0, "item", "items"),
                    testTag = "vault_category_videos"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.DOCUMENTS,
                    title = "Documents",
                    subtitle = "PDFs, Text & Spreadsheets",
                    icon = Icons.Default.Description,
                    itemCountText = formatCount(counts[VaultCategoryType.DOCUMENTS] ?: 0, "item", "items"),
                    testTag = "vault_category_documents"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.PASSWORDS,
                    title = "Passwords",
                    subtitle = "Credentials & Login keys",
                    icon = Icons.Default.VpnKey,
                    itemCountText = formatCount(counts[VaultCategoryType.PASSWORDS] ?: 0, "entry", "entries"),
                    testTag = "vault_category_passwords"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.NOTES,
                    title = "Notes",
                    subtitle = "Encrypted personal notes",
                    icon = Icons.Default.StickyNote2,
                    itemCountText = formatCount(counts[VaultCategoryType.NOTES] ?: 0, "note", "notes"),
                    testTag = "vault_category_notes"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.EMAILS,
                    title = "Emails",
                    subtitle = "Protected communication archives",
                    icon = Icons.Default.Email,
                    itemCountText = formatCount(counts[VaultCategoryType.EMAILS] ?: 0, "thread", "threads"),
                    testTag = "vault_category_emails"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.FAVORITES,
                    title = "Favorites",
                    subtitle = "Starred secure items",
                    icon = Icons.Default.Star,
                    itemCountText = "${counts[VaultCategoryType.FAVORITES] ?: 0} starred",
                    testTag = "vault_category_favorites"
                ),
                VaultCategoryItem(
                    type = VaultCategoryType.RECENT,
                    title = "Recent",
                    subtitle = "Recently accessed vault items",
                    icon = Icons.Default.History,
                    itemCountText = "${counts[VaultCategoryType.RECENT] ?: 0} recent",
                    testTag = "vault_category_recent"
                )
            )
        }
    }
}
