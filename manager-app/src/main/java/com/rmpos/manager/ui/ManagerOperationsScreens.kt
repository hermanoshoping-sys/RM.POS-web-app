package com.rmpos.manager.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rmpos.manager.data.SaleSummaryItem
import com.rmpos.manager.data.formatCents

@Composable
fun ManagerOperationsTab(
    state: ManagerUiState,
    onSearchChange: (String) -> Unit,
    onSaleClick: (SaleSummaryItem) -> Unit,
    onDismissSaleDialog: () -> Unit
) {
    var subTab by remember { mutableIntStateOf(0) }
    val subTabs = listOf("المبيعات", "المشتريات", "المخزون")

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = subTab) {
            subTabs.forEachIndexed { idx, label ->
                Tab(selected = subTab == idx, onClick = { subTab = idx }, text = { Text(label) })
            }
        }
        if (subTab == 0) {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onSearchChange,
                placeholder = { Text("بحث برقم الفاتورة / العميل / البائع...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(12.dp)
            )
            LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.sales, key = { it.id }) { sale ->
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        modifier = Modifier.fillMaxWidth().clickable { onSaleClick(sale) }
                    ) {
                        Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("فاتورة #${sale.invoiceNumber}", fontWeight = FontWeight.Bold)
                                Text("${sale.storeName} • ${sale.cashierName}", fontSize = 12.sp, color = Color(0xFF64748B))
                                if (sale.customerName.isNotBlank()) Text(sale.customerName, fontSize = 12.sp)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(formatCents(sale.totalAmountCents), fontWeight = FontWeight.ExtraBold, color = if (sale.isVoided) Color(0xFFDC2626) else Color(0xFF15803D))
                                Text(if (sale.isVoided) "VOID" else sale.paymentMethod, fontSize = 11.sp, color = Color(0xFF64748B))
                            }
                        }
                    }
                }
            }
        } else if (subTab == 1) {
            LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.purchases, key = { it.id }) { p ->
                    Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                        Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column {
                                Text("شراء #${p.invoiceNumber}", fontWeight = FontWeight.Bold)
                                Text("${p.storeName} • ${p.supplierName}", fontSize = 12.sp, color = Color(0xFF64748B))
                            }
                            Text(formatCents(p.totalAmountCents), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.products, key = { it.id }) { p ->
                    val low = p.currentStock <= p.minStock
                    Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                        Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(p.name, fontWeight = FontWeight.Bold)
                                Text("${p.storeName} • ${p.barcode}", fontSize = 12.sp, color = Color(0xFF64748B))
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(formatCents(p.sellPriceCents), fontWeight = FontWeight.Bold)
                                Text(
                                    "Stock: ${p.currentStock}",
                                    color = if (low) Color(0xFFDC2626) else Color(0xFF15803D),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    state.selectedSaleLines?.let { (sale, lines) ->
        AlertDialog(
            onDismissRequest = onDismissSaleDialog,
            title = { Text("تفاصيل الفاتورة #${sale.invoiceNumber}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${sale.storeName} • ${sale.cashierName}", fontSize = 12.sp, color = Color(0xFF64748B))
                    HorizontalDivider()
                    lines.forEach { l ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${l.productName} x${l.quantity}", fontSize = 13.sp, modifier = Modifier.weight(1f))
                            Text(formatCents(l.totalLinePriceCents), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                    HorizontalDivider()
                    Text("الإجمالي: ${formatCents(sale.totalAmountCents)}", fontWeight = FontWeight.ExtraBold)
                }
            },
            confirmButton = { TextButton(onClick = onDismissSaleDialog) { Text("إغلاق") } }
        )
    }
}

@Composable
fun ManagerLicensesTab(
    state: ManagerUiState,
    onRenew: (Long) -> Unit
) {
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(state.subscriptions, key = { it.id }) { sub ->
            Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(sub.merchantName, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text(sub.planCode, fontWeight = FontWeight.Bold, color = Color(0xFF1D4ED8))
                    }
                    Text("الحالة: ${sub.status} • ينتهي: ${sub.expiresAt}", fontSize = 12.5.sp, color = Color(0xFF475569))
                    Text("المحلات: ${sub.maxStores} • الأجهزة: ${sub.maxDevices}", fontSize = 12.sp, color = Color(0xFF64748B))
                    Button(onClick = { onRenew(sub.id) }, modifier = Modifier.padding(top = 4.dp)) {
                        Text("تجديد سنة (+365 يوم)")
                    }
                }
            }
        }
    }
}

@Composable
fun ManagerNotificationsTab(state: ManagerUiState) {
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(state.notifications, key = { it.id }) { n ->
            Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(n.title, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(
                            n.severity,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (n.severity == "CRITICAL") Color(0xFFDC2626) else Color(0xFF1D4ED8)
                        )
                    }
                    Text(n.body, fontSize = 13.sp, color = Color(0xFF334155))
                    Text(n.createdAt, fontSize = 11.sp, color = Color(0xFF94A3B8))
                }
            }
        }
    }
}
