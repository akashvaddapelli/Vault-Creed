package com.example.ui.audit

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLog
import com.example.data.storage.model.AuditLogSeverity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

data class AuditFilters(
    val severity: AuditLogSeverity? = null,
    val eventType: AuditEventType? = null,
    val searchQuery: String = ""
)

class AuditCenterViewModel(
    private val auditLogService: AuditLogService
) : ViewModel() {

    private val _filters = MutableStateFlow(AuditFilters())
    val filters = _filters.asStateFlow()

    private val rawLogs: Flow<List<AuditLog>> = auditLogService.observeLogs(300)

    val filteredLogs: StateFlow<List<AuditLog>> = combine(
        rawLogs,
        _filters
    ) { logs, filters ->
        logs.filter { log ->
            val matchesSeverity = filters.severity == null || log.severity == filters.severity
            val matchesType = filters.eventType == null || log.eventType == filters.eventType
            val matchesSearch = filters.searchQuery.isBlank() || log.description.contains(filters.searchQuery, ignoreCase = true)
            
            matchesSeverity && matchesType && matchesSearch
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setSeverityFilter(severity: AuditLogSeverity?) {
        _filters.value = _filters.value.copy(severity = severity)
    }

    fun setEventTypeFilter(eventType: AuditEventType?) {
        _filters.value = _filters.value.copy(eventType = eventType)
    }

    fun setSearchQuery(query: String) {
        _filters.value = _filters.value.copy(searchQuery = query)
    }

    fun clearFilters() {
        _filters.value = AuditFilters()
    }

    fun purgeLogs(days: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            auditLogService.purgeLogsOlderThan(days)
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val db = VaultDatabase.getInstance(context.applicationContext)
            val auditLogService = AuditLogServiceImpl(db.auditLogDao(), context.applicationContext)

            return AuditCenterViewModel(auditLogService) as T
        }
    }
}
