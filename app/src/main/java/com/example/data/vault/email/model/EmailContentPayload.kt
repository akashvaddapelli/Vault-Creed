package com.example.data.vault.email.model

import org.json.JSONArray
import org.json.JSONObject

data class SecurityQuestionAnswer(
    val question: String,
    val answer: String
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("question", question)
            put("answer", answer)
        }
    }

    companion object {
        fun fromJsonObject(json: JSONObject): SecurityQuestionAnswer {
            return SecurityQuestionAnswer(
                question = json.optString("question", ""),
                answer = json.optString("answer", "")
            )
        }
    }
}

data class EmailAttachment(
    val id: String,
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long,
    val encryptedFileRef: String
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put("filename", filename)
            put("mimeType", mimeType)
            put("sizeBytes", sizeBytes)
            put("encryptedFileRef", encryptedFileRef)
        }
    }

    companion object {
        fun fromJsonObject(json: JSONObject): EmailAttachment {
            return EmailAttachment(
                id = json.optString("id", ""),
                filename = json.optString("filename", ""),
                mimeType = json.optString("mimeType", ""),
                sizeBytes = json.optLong("sizeBytes", 0L),
                encryptedFileRef = json.optString("encryptedFileRef", "")
            )
        }
    }
}

data class EmailContentPayload(
    val emailAddress: String,
    val displayName: String,
    val provider: String,
    val recoveryEmail: String,
    val recoveryPhone: String = "",
    val backupCodes: List<String> = emptyList(),
    val securityQuestions: List<SecurityQuestionAnswer> = emptyList(),
    val website: String = "",
    val notes: String = "",
    val attachments: List<EmailAttachment> = emptyList()
) {
    fun toJsonString(): String {
        val json = JSONObject().apply {
            put("emailAddress", emailAddress)
            put("displayName", displayName)
            put("provider", provider)
            put("recoveryEmail", recoveryEmail)
            put("recoveryPhone", recoveryPhone)
            put("website", website)
            put("notes", notes)
            
            val codesArr = JSONArray()
            backupCodes.forEach { codesArr.put(it) }
            put("backupCodes", codesArr)

            val questionsArr = JSONArray()
            securityQuestions.forEach { questionsArr.put(it.toJsonObject()) }
            put("securityQuestions", questionsArr)

            val attachArr = JSONArray()
            attachments.forEach { attachArr.put(it.toJsonObject()) }
            put("attachments", attachArr)
        }
        return json.toString()
    }

    companion object {
        fun fromJsonString(jsonStr: String): EmailContentPayload {
            val json = try { JSONObject(jsonStr) } catch (_: Exception) { JSONObject() }
            
            val codesList = mutableListOf<String>()
            val codesArr = json.optJSONArray("backupCodes")
            if (codesArr != null) {
                for (i in 0 until codesArr.length()) {
                    codesList.add(codesArr.optString(i, ""))
                }
            }

            val questionsList = mutableListOf<SecurityQuestionAnswer>()
            val questionsArr = json.optJSONArray("securityQuestions")
            if (questionsArr != null) {
                for (i in 0 until questionsArr.length()) {
                    val obj = questionsArr.optJSONObject(i)
                    if (obj != null) {
                        questionsList.add(SecurityQuestionAnswer.fromJsonObject(obj))
                    }
                }
            }

            val attachList = mutableListOf<EmailAttachment>()
            val attachArr = json.optJSONArray("attachments")
            if (attachArr != null) {
                for (i in 0 until attachArr.length()) {
                    val obj = attachArr.optJSONObject(i)
                    if (obj != null) {
                        attachList.add(EmailAttachment.fromJsonObject(obj))
                    }
                }
            }

            return EmailContentPayload(
                emailAddress = json.optString("emailAddress", ""),
                displayName = json.optString("displayName", ""),
                provider = json.optString("provider", "Generic IMAP/SMTP"),
                recoveryEmail = json.optString("recoveryEmail", ""),
                recoveryPhone = json.optString("recoveryPhone", ""),
                backupCodes = codesList,
                securityQuestions = questionsList,
                website = json.optString("website", ""),
                notes = json.optString("notes", ""),
                attachments = attachList
            )
        }
    }
}
