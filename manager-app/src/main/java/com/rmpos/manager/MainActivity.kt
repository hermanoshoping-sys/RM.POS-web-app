package com.rmpos.manager

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rmpos.manager.ui.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF1D4ED8),
                    secondary = Color(0xFF0F766E),
                    background = Color(0xFFF1F5F9),
                    surface = Color.White
                )
            ) {
                ManagerRootApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManagerRootApp(vm: ManagerViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()

    if (!state.session.isLoggedIn) {
        ManagerLoginScreen(state = state, onLogin = vm::login)
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("RM.POS Manager") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFF0F172A),
                    titleContentColor = Color.White,
                    actionIconContentColor = Color.White
                ),
                actions = {
                    IconButton(onClick = vm::refreshAll) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                    }
                    IconButton(onClick = vm::logout) {
                        Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = "Sign Out")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = state.activeTab == ManagerTab.DASHBOARD,
                    onClick = { vm.selectTab(ManagerTab.DASHBOARD) },
                    icon = { Icon(Icons.Filled.Dashboard, contentDescription = "Dashboard") },
                    label = { Text("الرئيسية") }
                )
                NavigationBarItem(
                    selected = state.activeTab == ManagerTab.MERCHANTS,
                    onClick = { vm.selectTab(ManagerTab.MERCHANTS) },
                    icon = { Icon(Icons.Filled.Store, contentDescription = "Merchants") },
                    label = { Text("التجار") }
                )
                NavigationBarItem(
                    selected = state.activeTab == ManagerTab.OPERATIONS,
                    onClick = { vm.selectTab(ManagerTab.OPERATIONS) },
                    icon = { Icon(Icons.Filled.ReceiptLong, contentDescription = "Operations") },
                    label = { Text("العمليات") }
                )
                NavigationBarItem(
                    selected = state.activeTab == ManagerTab.LICENSES,
                    onClick = { vm.selectTab(ManagerTab.LICENSES) },
                    icon = { Icon(Icons.Filled.VerifiedUser, contentDescription = "Licenses") },
                    label = { Text("التراخيص") }
                )
                NavigationBarItem(
                    selected = state.activeTab == ManagerTab.NOTIFICATIONS,
                    onClick = { vm.selectTab(ManagerTab.NOTIFICATIONS) },
                    icon = { Icon(Icons.Filled.Notifications, contentDescription = "Notifications") },
                    label = { Text("التنبيهات") }
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFFF1F5F9))
                .padding(padding)
        ) {
            if (state.isLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            state.error?.let { err ->
                Surface(color = Color(0xFFFEE2E2), modifier = Modifier.fillMaxWidth()) {
                    Text(err, color = Color(0xFFB91C1C), modifier = Modifier.padding(12.dp))
                }
            }
            when (state.activeTab) {
                ManagerTab.DASHBOARD -> ManagerDashboardTab(state)
                ManagerTab.MERCHANTS -> ManagerMerchantsTab(state, vm::selectMerchantFilter, vm::toggleMerchantStatus)
                ManagerTab.OPERATIONS -> ManagerOperationsTab(state, vm::updateSearchQuery, vm::openSaleDetails, vm::dismissSaleDetails)
                ManagerTab.LICENSES -> ManagerLicensesTab(state, vm::renewSubscription)
                ManagerTab.NOTIFICATIONS -> ManagerNotificationsTab(state)
            }
        }
    }
}
