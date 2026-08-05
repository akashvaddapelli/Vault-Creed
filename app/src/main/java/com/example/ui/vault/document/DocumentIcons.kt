package com.example.ui.vault.document

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.DocumentType

/**
 * Visual styling and icon mappings for document types.
 */
object DocumentIcons {

    @Composable
    fun getDocumentIcon(documentType: DocumentType): ImageVector {
        return when (documentType) {
            DocumentType.PDF -> Icons.Default.PictureAsPdf
            DocumentType.DOCX, DocumentType.DOC -> Icons.Default.Description
            DocumentType.XLSX, DocumentType.XLS -> Icons.Default.TableChart
            DocumentType.PPTX, DocumentType.PPT -> Icons.Default.Slideshow
            DocumentType.TXT, DocumentType.CSV -> Icons.Default.Article
            DocumentType.JSON -> Icons.Default.Code
            DocumentType.XML -> Icons.Default.Code
            DocumentType.HTML -> Icons.Default.Html
            DocumentType.ZIP, DocumentType.RAR, DocumentType.SEVEN_ZIP -> Icons.Default.FolderZip
            DocumentType.APK -> Icons.Default.Android
            DocumentType.OTHER -> Icons.Default.InsertDriveFile
        }
    }

    @Composable
    fun getDocumentColor(documentType: DocumentType): Color {
        return when (documentType) {
            DocumentType.PDF -> Color(0xFFE53935) // PDF Red
            DocumentType.DOCX, DocumentType.DOC -> Color(0xFF1E88E5) // Word Blue
            DocumentType.XLSX, DocumentType.XLS -> Color(0xFF43A047) // Excel Green
            DocumentType.PPTX, DocumentType.PPT -> Color(0xFFFB8C00) // PowerPoint Orange
            DocumentType.TXT, DocumentType.CSV -> Color(0xFF546E7A) // Slate Text
            DocumentType.JSON, DocumentType.XML -> Color(0xFF8E24AA) // Code Purple
            DocumentType.HTML -> Color(0xFF00ACC1) // Web Cyan
            DocumentType.ZIP, DocumentType.RAR, DocumentType.SEVEN_ZIP -> Color(0xFFFFB300) // Archive Amber
            DocumentType.APK -> Color(0xFF3DDC84) // Android Green
            DocumentType.OTHER -> Color(0xFF757575) // Neutral Grey
        }
    }

    @Composable
    fun ExtensionBadge(
        extension: String,
        documentType: DocumentType,
        modifier: Modifier = Modifier
    ) {
        val color = getDocumentColor(documentType)
        val extText = extension.uppercase().take(5).ifEmpty { "DOC" }

        Box(
            modifier = modifier
                .background(
                    color = color.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(4.dp)
                )
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = extText,
                color = color,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}
