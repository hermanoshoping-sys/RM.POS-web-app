package com.rmpos.manager.data

import java.util.Locale

data class ManagerSession(
    val baseUrl: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val email: String = "",
    val fullName: String = "",
    val role: String = ""
) {
    val isLoggedIn: Boolean get() = baseUrl.isNotBlank() && accessToken.isNotBlank()
}

data class DashboardKpis(
    val todaySalesCents: Long = 0L,
    val totalSalesCents: Long = 0L,
    val totalPurchasesCents: Long = 0L,
    val totalExpensesCents: Long = 0L,
    val customerDebtsCents: Long = 0L,
    val supplierDebtsCents: Long = 0L,
    val activeMerchants: Int = 0,
    val activeStores: Int = 0,
    val lowStockProducts: Int = 0,
    val dailySeries: List<Pair<String, Long>> = emptyList()
)

data class MerchantItem(
    val id: Long,
    val code: String,
    val businessName: String,
    val ownerEmail: String,
    val planCode: String,
    val status: String,
    val storesCount: Int,
    val devicesCount: Int
)

data class StoreItem(
    val id: Long,
    val merchantId: Long,
    val merchantName: String,
    val code: String,
    val name: String,
    val currency: String,
    val status: String,
    val lastSyncAt: String
)

data class SaleSummaryItem(
    val id: Long,
    val invoiceNumber: String,
    val merchantName: String,
    val storeName: String,
    val customerName: String,
    val cashierName: String,
    val totalAmountCents: Long,
    val paidAmountCents: Long,
    val paymentMethod: String,
    val isVoided: Boolean
)

data class SaleLineItem(
    val productName: String,
    val quantity: Double,
    val unitPriceCents: Long,
    val totalLinePriceCents: Long
)

data class PurchaseSummaryItem(
    val id: Long,
    val invoiceNumber: String,
    val merchantName: String,
    val storeName: String,
    val supplierName: String,
    val totalAmountCents: Long,
    val paidAmountCents: Long,
    val isVoided: Boolean
)

data class ProductStockItem(
    val id: Long,
    val barcode: String,
    val name: String,
    val storeName: String,
    val sellPriceCents: Long,
    val currentStock: Double,
    val minStock: Double
)

data class SubscriptionItem(
    val id: Long,
    val merchantName: String,
    val planCode: String,
    val status: String,
    val maxStores: Int,
    val maxDevices: Int,
    val expiresAt: String
)

data class NotificationItem(
    val id: Long,
    val category: String,
    val severity: String,
    val title: String,
    val body: String,
    val createdAt: String
)

fun formatCents(cents: Long, currency: String = "MAD"): String {
    return String.format(Locale.US, "%.2f %s", cents / 100.0, currency)
}
