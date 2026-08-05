package com.example.data.vault.document

import com.example.data.model.DocumentType

/**
 * Validates document formats and categorizes file extensions and MIME types.
 *
 * Supported Formats:
 * - PDF (.pdf)
 * - Office (.docx, .doc, .xlsx, .xls, .pptx, .ppt)
 * - Text & Data (.txt, .csv, .json, .xml, .html, .htm)
 * - Archives (.zip, .rar, .7z)
 * - Packages (.apk)
 * - Generic binary / Unknown formats
 *
 * Security Considerations:
 * - Sanitizes file extension strings to lowercase alphanumeric characters.
 * - Prevents path traversal patterns in extension strings.
 */
object DocumentFormatValidator {

    /**
     * Resolves [DocumentType] from file extension and MIME type.
     */
    fun resolveDocumentType(extension: String, mimeType: String): DocumentType {
        val ext = extension.lowercase().trim().removePrefix(".")
        val mime = mimeType.lowercase().trim()

        return when {
            ext == "pdf" || mime.contains("pdf") -> DocumentType.PDF
            ext == "docx" || mime.contains("wordprocessingml") -> DocumentType.DOCX
            ext == "doc" || mime.contains("msword") -> DocumentType.DOC
            ext == "xlsx" || mime.contains("spreadsheetml") -> DocumentType.XLSX
            ext == "xls" || mime.contains("ms-excel") -> DocumentType.XLS
            ext == "pptx" || mime.contains("presentationml") -> DocumentType.PPTX
            ext == "ppt" || mime.contains("ms-powerpoint") -> DocumentType.PPT
            ext == "txt" || mime.contains("text/plain") -> DocumentType.TXT
            ext == "csv" || mime.contains("text/csv") -> DocumentType.CSV
            ext == "json" || mime.contains("json") -> DocumentType.JSON
            ext == "xml" || mime.contains("xml") -> DocumentType.XML
            ext == "html" || ext == "htm" || mime.contains("html") -> DocumentType.HTML
            ext == "zip" || mime.contains("zip") -> DocumentType.ZIP
            ext == "rar" || mime.contains("rar") || mime.contains("x-rar") -> DocumentType.RAR
            ext == "7z" || mime.contains("7z") || mime.contains("x-7z") -> DocumentType.SEVEN_ZIP
            ext == "apk" || mime.contains("android.package-archive") -> DocumentType.APK
            else -> DocumentType.OTHER
        }
    }

    /**
     * Categorizes document into display category string.
     * Categories: "PDF", "Office", "Text", "Archives", "APK", "JSON/XML", "Other"
     */
    fun resolveCategoryName(documentType: DocumentType): String {
        return when (documentType) {
            DocumentType.PDF -> "PDF"
            DocumentType.DOCX, DocumentType.DOC,
            DocumentType.XLSX, DocumentType.XLS,
            DocumentType.PPTX, DocumentType.PPT -> "Office"
            DocumentType.TXT, DocumentType.CSV, DocumentType.HTML -> "Text"
            DocumentType.JSON, DocumentType.XML -> "JSON/XML"
            DocumentType.ZIP, DocumentType.RAR, DocumentType.SEVEN_ZIP -> "Archives"
            DocumentType.APK -> "APK"
            DocumentType.OTHER -> "Other"
        }
    }

    /**
     * Sanitizes file extension name.
     */
    fun sanitizeExtension(filename: String): String {
        val lastDot = filename.lastIndexOf('.')
        if (lastDot == -1 || lastDot == filename.length - 1) return "bin"
        val ext = filename.substring(lastDot + 1).lowercase().trim()
        return ext.filter { it.isLetterOrDigit() }.ifEmpty { "bin" }
    }
}
