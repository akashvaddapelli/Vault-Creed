package com.example.ui.vault.password

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.example.data.SecurityPreferences
import com.example.data.model.VaultItemPayload
import com.example.data.vault.password.ExpiryOption
import com.example.data.vault.password.PasswordCategory
import com.example.data.vault.password.PasswordCollection
import com.example.data.vault.password.PasswordGenerator
import com.example.data.vault.password.PasswordGeneratorOptions
import com.example.data.vault.password.PasswordStrengthEvaluator
import com.example.data.vault.password.PasswordStrengthLevel
import com.example.data.vault.password.WebsiteUrlValidator
import com.example.security.SessionManager
import com.example.security.refreshVaultSessionOnInteraction
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D

/**
 * Material 3 Password Editor & Generator Dialog.
 * Features:
 * - Create new or update existing encrypted password credentials
 * - Form fields: Title, Username, Email, Password, Website URL, Recovery Email, Category, Collections, Expiry, Notes, Tags, Change Reason
 * - Real-time Website URL validation
 * - Integrated Real-time Password Strength Evaluator with progress bar & feedback
 * - Cryptographically Secure Password Generator Panel
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PasswordEditorDialog(
    initialItem: VaultItemPayload.Password? = null,
    initialPlaintextPassword: String = "",
    onSave: (
        title: String,
        username: String,
        email: String,
        password: String,
        websiteUrl: String,
        recoveryEmail: String,
        notes: String,
        tags: List<String>,
        strengthLabel: String,
        categoryName: String,
        collections: List<String>,
        expiryIntervalDays: Long,
        changeReason: String
    ) -> Unit,
    onDismiss: () -> Unit
) {
    var title by remember { mutableStateOf(initialItem?.metadata?.title ?: "") }
    var username by remember { mutableStateOf(initialItem?.username ?: "") }
    var email by remember { mutableStateOf(initialItem?.email ?: "") }
    var password by remember { mutableStateOf(initialPlaintextPassword) }
    var confirmPassword by remember { mutableStateOf(initialPlaintextPassword) }
    var websiteUrl by remember { mutableStateOf(initialItem?.websiteUrl ?: "") }
    var recoveryEmail by remember { mutableStateOf(initialItem?.recoveryEmail ?: "") }
    var notes by remember { mutableStateOf(initialItem?.metadata?.notes ?: "") }
    var tagsInput by remember {
        mutableStateOf(initialItem?.metadata?.tags?.joinToString(", ") { it.name } ?: "")
    }

    var selectedCategory by remember { mutableStateOf(initialItem?.categoryName ?: "Personal") }
    var selectedCollections by remember {
        mutableStateOf(PasswordCollection.parseCollectionsJson(initialItem?.collectionsJson ?: "[]").toSet())
    }
    var selectedExpiry by remember {
        mutableStateOf(ExpiryOption.fromDays(initialItem?.expiryIntervalDays ?: 0L))
    }
    var changeReason by remember { mutableStateOf("Password Update") }

    var isCategoryDropdownExpanded by remember { mutableStateOf(false) }
    var isExpiryDropdownExpanded by remember { mutableStateOf(false) }

    var isPasswordVisible by remember { mutableStateOf(false) }
    var isConfirmPasswordVisible by remember { mutableStateOf(false) }
    var isGeneratorExpanded by remember { mutableStateOf(false) }

    // Generator Options State
    var genLength by remember { mutableStateOf(16f) }
    var genUppercase by remember { mutableStateOf(true) }
    var genLowercase by remember { mutableStateOf(true) }
    var genNumbers by remember { mutableStateOf(true) }
    var genSymbols by remember { mutableStateOf(true) }
    var genExcludeAmbiguous by remember { mutableStateOf(false) }
    var genPronounceable by remember { mutableStateOf(false) }

    val strengthResult = remember(password) {
        PasswordStrengthEvaluator.evaluate(password)
    }

    var errorMessage by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val sessionManager = remember(context) { SessionManager.getInstance(context.applicationContext) }
    val securityPreferences = remember(context) { SecurityPreferences(context.applicationContext) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.92f)
                .clip(RoundedCornerShape(24.dp))
                .refreshVaultSessionOnInteraction(sessionManager) {
                    securityPreferences.sessionTimeoutSeconds
                }
                .testTag("password_editor_dialog"),
            color = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            border = BorderStroke(1.dp, SoftDivider)
        ) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = {
                            Text(
                                text = if (initialItem == null) "New Encrypted Credential" else "Edit Credential",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                        },
                        navigationIcon = {
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("editor_close_button")
                            ) {
                                Icon(imageVector = Icons.Default.Close, contentDescription = "Cancel")
                            }
                        },
                        actions = {
                            Button(
                                onClick = {
                                    if (title.isBlank()) {
                                        errorMessage = "Website / App name cannot be empty."
                                        return@Button
                                    }
                                    if (password.isBlank()) {
                                        errorMessage = "Password cannot be empty."
                                        return@Button
                                    }
                                    if (password != confirmPassword) {
                                        errorMessage = "Passwords do not match."
                                        return@Button
                                    }
                                    if (websiteUrl.isNotBlank() && !WebsiteUrlValidator.isValid(websiteUrl)) {
                                        errorMessage = "Invalid website URL format. Use http:// or https://"
                                        return@Button
                                    }

                                    val parsedTags = tagsInput.split(",")
                                        .map { it.trim() }
                                        .filter { it.isNotEmpty() }

                                    onSave(
                                        title.trim(),
                                        username.trim(),
                                        email.trim(),
                                        password,
                                        WebsiteUrlValidator.normalize(websiteUrl),
                                        recoveryEmail.trim(),
                                        notes.trim(),
                                        parsedTags,
                                        strengthResult.level.label,
                                        selectedCategory,
                                        selectedCollections.toList(),
                                        selectedExpiry.days,
                                        changeReason.trim()
                                    )
                                },
                                shape = RoundedCornerShape(12.dp),
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                modifier = Modifier
                                    .pressPop3D(shape = RoundedCornerShape(12.dp))
                                    .testTag("editor_save_button")
                            ) {
                                Icon(imageVector = Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Save")
                            }
                        }
                    )
                }
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    errorMessage?.let { error ->
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = error,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    // Website / App Name Field
                    OutlinedTextField(
                        value = title,
                        onValueChange = {
                            title = it
                            errorMessage = null
                        },
                        label = { Text("Website / App Name *") },
                        placeholder = { Text("e.g., Google, GitHub, Bank Account") },
                        leadingIcon = { Icon(imageVector = Icons.Default.Language, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_title_input")
                    )

                    // Category Dropdown
                    ExposedDropdownMenuBox(
                        expanded = isCategoryDropdownExpanded,
                        onExpandedChange = { isCategoryDropdownExpanded = !isCategoryDropdownExpanded },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = selectedCategory,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Category") },
                            leadingIcon = { Icon(imageVector = Icons.Default.Category, contentDescription = null) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = isCategoryDropdownExpanded) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .menuAnchor()
                                .fillMaxWidth()
                                .testTag("editor_category_input")
                        )
                        ExposedDropdownMenu(
                            expanded = isCategoryDropdownExpanded,
                            onDismissRequest = { isCategoryDropdownExpanded = false }
                        ) {
                            PasswordCategory.DEFAULTS.forEach { cat ->
                                DropdownMenuItem(
                                    text = { Text(cat) },
                                    onClick = {
                                        selectedCategory = cat
                                        isCategoryDropdownExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    // Username Field
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username") },
                        placeholder = { Text("e.g., john_doe") },
                        leadingIcon = { Icon(imageVector = Icons.Default.Person, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_username_input")
                    )

                    // Email Field
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it },
                        label = { Text("Account Email") },
                        placeholder = { Text("e.g., user@example.com") },
                        leadingIcon = { Icon(imageVector = Icons.Default.Email, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_email_input")
                    )

                    // Password Field
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            if (confirmPassword.isEmpty()) confirmPassword = it
                            errorMessage = null
                        },
                        label = { Text("Password *") },
                        visualTransformation = if (isPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        leadingIcon = { Icon(imageVector = Icons.Default.Lock, contentDescription = null) },
                        trailingIcon = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = { isPasswordVisible = !isPasswordVisible },
                                    modifier = Modifier.pressPop3D(shape = CircleShape)
                                ) {
                                    Icon(
                                        imageVector = if (isPasswordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                        contentDescription = "Toggle Visibility"
                                    )
                                }
                                IconButton(
                                    onClick = { isGeneratorExpanded = !isGeneratorExpanded },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("editor_generator_toggle")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.AutoFixHigh,
                                        contentDescription = "Generate Secure Password",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_password_input")
                    )

                    // Password Strength Indicator
                    if (password.isNotEmpty()) {
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Strength: ${strengthResult.level.label}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = when (strengthResult.level) {
                                        PasswordStrengthLevel.VERY_WEAK, PasswordStrengthLevel.WEAK -> MaterialTheme.colorScheme.error
                                        PasswordStrengthLevel.MEDIUM -> Color(0xFFFBC02D)
                                        PasswordStrengthLevel.STRONG, PasswordStrengthLevel.VERY_STRONG -> Color(0xFF388E3C)
                                    }
                                )
                                Text(
                                    text = "${strengthResult.score}/100",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            LinearProgressIndicator(
                                progress = { strengthResult.score / 100f },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = when (strengthResult.level) {
                                    PasswordStrengthLevel.VERY_WEAK, PasswordStrengthLevel.WEAK -> MaterialTheme.colorScheme.error
                                    PasswordStrengthLevel.MEDIUM -> Color(0xFFFBC02D)
                                    PasswordStrengthLevel.STRONG, PasswordStrengthLevel.VERY_STRONG -> Color(0xFF388E3C)
                                }
                            )
                        }
                    }

                    // Confirm Password Field
                    OutlinedTextField(
                        value = confirmPassword,
                        onValueChange = {
                            confirmPassword = it
                            errorMessage = null
                        },
                        label = { Text("Confirm Password *") },
                        visualTransformation = if (isConfirmPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        leadingIcon = { Icon(imageVector = Icons.Default.LockReset, contentDescription = null) },
                        trailingIcon = {
                            IconButton(
                                onClick = { isConfirmPasswordVisible = !isConfirmPasswordVisible },
                                modifier = Modifier.pressPop3D(shape = CircleShape)
                            ) {
                                Icon(
                                    imageVector = if (isConfirmPasswordVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = "Toggle Visibility"
                                )
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_confirm_password_input")
                    )

                    // Expandable Password Generator Panel
                    AnimatedVisibility(visible = isGeneratorExpanded) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f),
                            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f))
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = Icons.Outlined.AutoFixHigh,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "Password Generator",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }

                                    TextButton(
                                        onClick = {
                                            val generated = PasswordGenerator.generatePassword(
                                                PasswordGeneratorOptions(
                                                    length = genLength.toInt(),
                                                    includeUppercase = genUppercase,
                                                    includeLowercase = genLowercase,
                                                    includeNumbers = genNumbers,
                                                    includeSymbols = genSymbols,
                                                    excludeAmbiguous = genExcludeAmbiguous,
                                                    pronounceableMode = genPronounceable
                                                )
                                            )
                                            password = generated
                                            confirmPassword = generated
                                            isPasswordVisible = true
                                        },
                                        modifier = Modifier
                                            .pressPop3D(shape = RoundedCornerShape(12.dp))
                                            .testTag("generate_action_button")
                                    ) {
                                        Text("Generate Now")
                                    }
                                }

                                Spacer(modifier = Modifier.height(10.dp))

                                Text(
                                    text = "Length: ${genLength.toInt()} characters",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                                )
                                Slider(
                                    value = genLength,
                                    onValueChange = { genLength = it },
                                    valueRange = 8f..64f,
                                    steps = 55,
                                    modifier = Modifier.testTag("generator_length_slider")
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = genUppercase, onCheckedChange = { genUppercase = it })
                                        Text("A-Z", style = MaterialTheme.typography.labelMedium)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = genLowercase, onCheckedChange = { genLowercase = it })
                                        Text("a-z", style = MaterialTheme.typography.labelMedium)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = genNumbers, onCheckedChange = { genNumbers = it })
                                        Text("0-9", style = MaterialTheme.typography.labelMedium)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = genSymbols, onCheckedChange = { genSymbols = it })
                                        Text("!@#$", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }
                    }

                    // Website URL Field
                    OutlinedTextField(
                        value = websiteUrl,
                        onValueChange = {
                            websiteUrl = it
                            errorMessage = null
                        },
                        label = { Text("Website / App URL") },
                        placeholder = { Text("https://example.com") },
                        leadingIcon = { Icon(imageVector = Icons.Default.Link, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_url_input")
                    )

                    // Collections Selection (Chips)
                    Column {
                        Text(
                            text = "Collections",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            PasswordCollection.DEFAULTS.forEach { col ->
                                val isColSelected = selectedCollections.contains(col)
                                FilterChip(
                                    selected = isColSelected,
                                    onClick = {
                                        val updated = selectedCollections.toMutableSet()
                                        if (isColSelected) updated.remove(col) else updated.add(col)
                                        selectedCollections = updated
                                    },
                                    elevation = FilterChipDefaults.filterChipElevation(
                                        elevation = 0.dp,
                                        pressedElevation = 0.dp,
                                        focusedElevation = 0.dp,
                                        hoveredElevation = 0.dp,
                                        draggedElevation = 0.dp,
                                        disabledElevation = 0.dp
                                    ),
                                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(12.dp)),
                                    label = { Text(col, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                    }

                    // Expiry Interval Dropdown
                    ExposedDropdownMenuBox(
                        expanded = isExpiryDropdownExpanded,
                        onExpandedChange = { isExpiryDropdownExpanded = !isExpiryDropdownExpanded },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = selectedExpiry.label,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Password Expiry Interval") },
                            leadingIcon = { Icon(imageVector = Icons.Default.Timer, contentDescription = null) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = isExpiryDropdownExpanded) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .menuAnchor()
                                .fillMaxWidth()
                                .testTag("editor_expiry_input")
                        )
                        ExposedDropdownMenu(
                            expanded = isExpiryDropdownExpanded,
                            onDismissRequest = { isExpiryDropdownExpanded = false }
                        ) {
                            ExpiryOption.values().forEach { opt ->
                                DropdownMenuItem(
                                    text = { Text(opt.label) },
                                    onClick = {
                                        selectedExpiry = opt
                                        isExpiryDropdownExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    // Recovery Email Field
                    OutlinedTextField(
                        value = recoveryEmail,
                        onValueChange = { recoveryEmail = it },
                        label = { Text("Recovery Email") },
                        placeholder = { Text("e.g., recovery@example.com") },
                        leadingIcon = { Icon(imageVector = Icons.Default.AlternateEmail, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_recovery_email_input")
                    )

                    if (initialItem != null) {
                        OutlinedTextField(
                            value = changeReason,
                            onValueChange = { changeReason = it },
                            label = { Text("Update Reason (Stored in History)") },
                            placeholder = { Text("e.g. Scheduled password rotation") },
                            leadingIcon = { Icon(imageVector = Icons.Default.History, contentDescription = null) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    // Tags Input Field
                    OutlinedTextField(
                        value = tagsInput,
                        onValueChange = { tagsInput = it },
                        label = { Text("Tags (comma separated)") },
                        placeholder = { Text("work, social, finance, primary") },
                        leadingIcon = { Icon(imageVector = Icons.Default.LocalOffer, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_tags_input")
                    )

                    // Notes Field
                    OutlinedTextField(
                        value = notes,
                        onValueChange = { notes = it },
                        label = { Text("Notes / Security Questions") },
                        placeholder = { Text("Add secure personal notes or recovery hints...") },
                        leadingIcon = { Icon(imageVector = Icons.Default.Notes, contentDescription = null) },
                        minLines = 3,
                        maxLines = 5,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor_notes_input")
                    )
                }
            }
        }
    }
}
