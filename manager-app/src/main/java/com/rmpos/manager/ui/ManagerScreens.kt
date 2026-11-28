package com.rmpos.manager.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rmpos.manager.data.formatCents

@Composable
fun ManagerLoginScreen(
    state: ManagerUiState,
    onLogin: (String, String, String, String?) -> Unit
) {
    var serverUrl by remember(state.session.baseUrl) { mutableStateOf(state.session.baseUrl) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var mfaCode by remember { mutableStateOf("") }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F172A))
            .padding(20.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier.fillMaxWidth().widthIn(max = 460.dp),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Filled.Dashboard, contentDescription = null, tint = Color(0xFF1D4ED8))
                    Text("RM.POS Manager", fontWeight = FontWeight.ExtraBold, fontSize = 22.sp, color = Color(0xFF0F172A))
                }
                Text("لوحة المدير الرئيسي لمتابعة التجار والمحلات عن بُعد", fontSize = 13.sp, color = Color(0xFF64748B))

                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    label = { Text("Cloud API URL (HTTPS)") },
                    placeholder = { Text("https://api.your-domain.com") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("manager_server_url_input")
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("البريد الإلكتروني / Email") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("manager_email_input")
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("كلمة المرور / Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("manager_password_input")
                )
                if (state.mfaRequired) {
                    OutlinedTextField(
                        value = mfaCode,
                        onValueChange = { mfaCode = it },
                        label = { Text("رمز التحقق TOTP (6 أرقام)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("manager_mfa_input")
                    )
                }
                state.error?.let {
                    Text(it, color = Color(0xFFDC2626), fontSize = 13.sp)
                }
                Button(
                    onClick = { onLogin(serverUrl, email, password, mfaCode.takeIf { it.isNotBlank() }) },
                    enabled = !state.isLoading && serverUrl.isNotBlank() && email.isNotBlank() && password.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).testTag("manager_login_button")
                ) {
                    Text(if (state.isLoading) "..." else "دخول آمن / Sign In", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun ManagerDashboardTab(state: ManagerUiState) {
    val k = state.kpis
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                KpiCard("مبيعات اليوم", formatCents(k.todaySalesCents), Color(0xFF1D4ED8), Modifier.weight(1f))
                KpiCard("إجمالي المبيعات", formatCents(k.totalSalesCents), Color(0xFF15803D), Modifier.weight(1f))
            }
        }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                KpiCard("المشتريات", formatCents(k.totalPurchasesCents), Color(0xFF0F172A), Modifier.weight(1f))
                KpiCard("المصاريف", formatCents(k.totalExpensesCents), Color(0xFFB45309), Modifier.weight(1f))
            }
        }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                KpiCard("ديون العملاء", formatCents(k.customerDebtsCents), Color(0xFFB91C1C), Modifier.weight(1f))
                KpiCard("ديون الموردين", formatCents(k.supplierDebtsCents), Color(0xFF7C3AED), Modifier.weight(1f))
            }
        }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                KpiCard("التجار / المحلات", "${k.activeMerchants} / ${k.activeStores}", Color(0xFF0F766E), Modifier.weight(1f))
                KpiCard("تنبيه مخزون منخفض", "${k.lowStockProducts}", Color(0xFFDC2626), Modifier.weight(1f))
            }
        }
        if (k.dailySeries.isNotEmpty()) {
            item {
                Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("تطور المبيعات اليومية", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        val maxVal = k.dailySeries.maxOfOrNull { it.second }?.coerceAtLeast(1L) ?: 1L
                        k.dailySeries.takeLast(7).forEach { (day, cents) ->
                            val ratio = (cents.toFloat() / maxVal.toFloat()).coerceIn(0.05f, 1f)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(day, fontSize = 12.sp, color = Color(0xFF475569))
                                    Text(formatCents(cents), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                                LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth().height(8.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ManagerMerchantsTab(
    state: ManagerUiState,
    onSelectMerchant: (Long?) -> Unit,
    onToggleMerchantStatus: (com.rmpos.manager.data.MerchantItem) -> Unit
) {
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state.selectedMerchantId != null) {
            item {
                AssistChip(
                    onClick = { onSelectMerchant(null) },
                    label = { Text("إظهار جميع التجار / All Merchants") }
                )
            }
        }
        items(state.merchants, key = { it.id }) { m ->
            Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${m.businessName} (${m.code})", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text(m.ownerEmail, fontSize = 12.sp, color = Color(0xFF64748B))
                        }
                        Badge(containerColor = if (m.status == "ACTIVE") Color(0xFF15803D) else Color(0xFFDC2626)) {
                            Text(m.status, color = Color.White, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                        }
                    }
                    Text("الخطة: ${m.planCode} • المحلات: ${m.storesCount} • الأجهزة: ${m.devicesCount}", fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { onSelectMerchant(m.id) }) {
                            Text("تصفية حسب التاجر")
                        }
                        OutlinedButton(onClick = { onToggleMerchantStatus(m) }) {
                            Text(if (m.status == "ACTIVE") "تعليق" else "تفعيل")
                        }
                    }
                }
            }
        }
        if (state.stores.isNotEmpty()) {
            item {
                Text("المحلات والفروع (${state.stores.size})", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }
            items(state.stores, key = { "store_${it.id}" }) { s ->
                Card(shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("${s.name} (${s.code})", fontWeight = FontWeight.SemiBold)
                            Text("${s.merchantName} • آخر مزامنة: ${s.lastSyncAt}", fontSize = 12.sp, color = Color(0xFF64748B))
                        }
                        Text(s.currency, fontWeight = FontWeight.Bold, color = Color(0xFF1D4ED8))
                    }
                }
            }
        }
    }
}

@Composable
private fun KpiCard(title: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Card(modifier = modifier, shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, fontSize = 12.sp, color = Color(0xFF64748B))
            Text(value, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold, color = color)
        }
    }
}
