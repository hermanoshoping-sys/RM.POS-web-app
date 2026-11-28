package com.rmpos.manager.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rmpos.manager.data.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ManagerTab {
    DASHBOARD,
    MERCHANTS,
    OPERATIONS,
    LICENSES,
    NOTIFICATIONS
}

data class ManagerUiState(
    val session: ManagerSession = ManagerSession(),
    val activeTab: ManagerTab = ManagerTab.DASHBOARD,
    val isLoading: Boolean = false,
    val mfaRequired: Boolean = false,
    val error: String? = null,
    val selectedMerchantId: Long? = null,
    val selectedStoreId: Long? = null,
    val searchQuery: String = "",
    val kpis: DashboardKpis = DashboardKpis(),
    val merchants: List<MerchantItem> = emptyList(),
    val stores: List<StoreItem> = emptyList(),
    val sales: List<SaleSummaryItem> = emptyList(),
    val selectedSaleLines: Pair<SaleSummaryItem, List<SaleLineItem>>? = null,
    val purchases: List<PurchaseSummaryItem> = emptyList(),
    val products: List<ProductStockItem> = emptyList(),
    val subscriptions: List<SubscriptionItem> = emptyList(),
    val notifications: List<NotificationItem> = emptyList()
)

class ManagerViewModel(application: Application) : AndroidViewModel(application) {
    private val sessionStore = ManagerSessionStore(application)
    private val api = ManagerApiClient(sessionStore)

    private val _state = MutableStateFlow(ManagerUiState(session = sessionStore.load()))
    val state: StateFlow<ManagerUiState> = _state.asStateFlow()

    init {
        if (_state.value.session.isLoggedIn) {
            refreshAll()
        }
    }

    fun selectTab(tab: ManagerTab) {
        _state.update { it.copy(activeTab = tab) }
    }

    fun selectMerchantFilter(merchantId: Long?) {
        _state.update { it.copy(selectedMerchantId = merchantId, selectedStoreId = null) }
        refreshAll()
    }

    fun updateSearchQuery(query: String) {
        _state.update { it.copy(searchQuery = query) }
        refreshAll()
    }

    fun login(serverUrl: String, email: String, password: String, mfaCode: String?) {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            try {
                val sess = api.login(serverUrl, email, password, mfaCode)
                _state.update { it.copy(session = sess, isLoading = false, mfaRequired = false) }
                refreshAll()
            } catch (mfa: MfaRequiredException) {
                _state.update { it.copy(isLoading = false, mfaRequired = true, error = mfa.message) }
            } catch (t: Throwable) {
                _state.update { it.copy(isLoading = false, error = t.message ?: "Login failed") }
            }
        }
    }

    fun logout() {
        viewModelScope.launch {
            api.logout()
            _state.value = ManagerUiState(session = sessionStore.load())
        }
    }

    fun refreshAll() {
        if (!_state.value.session.isLoggedIn) return
        val mId = _state.value.selectedMerchantId
        val sId = _state.value.selectedStoreId
        val q = _state.value.searchQuery
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            try {
                val kpis = api.fetchDashboard(mId, sId)
                val merchants = runCatching { api.fetchMerchants() }.getOrDefault(emptyList())
                val stores = runCatching { api.fetchStores(mId) }.getOrDefault(emptyList())
                val sales = runCatching { api.fetchSales(mId, sId, q) }.getOrDefault(emptyList())
                val purchases = runCatching { api.fetchPurchases(mId, sId) }.getOrDefault(emptyList())
                val products = runCatching { api.fetchProducts(mId, sId) }.getOrDefault(emptyList())
                val subs = runCatching { api.fetchSubscriptions() }.getOrDefault(emptyList())
                val notifs = runCatching { api.fetchNotifications(mId) }.getOrDefault(emptyList())
                _state.update {
                    it.copy(
                        isLoading = false,
                        kpis = kpis,
                        merchants = merchants,
                        stores = stores,
                        sales = sales,
                        purchases = purchases,
                        products = products,
                        subscriptions = subs,
                        notifications = notifs
                    )
                }
            } catch (t: Throwable) {
                _state.update { it.copy(isLoading = false, error = t.message) }
            }
        }
    }

    fun openSaleDetails(sale: SaleSummaryItem) {
        viewModelScope.launch {
            runCatching { api.fetchSaleLines(sale.id) }
                .onSuccess { lines -> _state.update { it.copy(selectedSaleLines = sale to lines) } }
        }
    }

    fun dismissSaleDetails() {
        _state.update { it.copy(selectedSaleLines = null) }
    }

    fun toggleMerchantStatus(merchant: MerchantItem) {
        val next = if (merchant.status == "ACTIVE") "SUSPENDED" else "ACTIVE"
        viewModelScope.launch {
            runCatching { api.updateMerchantStatus(merchant.id, next) }
                .onSuccess { refreshAll() }
                .onFailure { err -> _state.update { it.copy(error = err.message) } }
        }
    }

    fun renewSubscription(subId: Long) {
        viewModelScope.launch {
            runCatching { api.renewSubscription(subId, 365) }
                .onSuccess { refreshAll() }
                .onFailure { err -> _state.update { it.copy(error = err.message) } }
        }
    }
}
