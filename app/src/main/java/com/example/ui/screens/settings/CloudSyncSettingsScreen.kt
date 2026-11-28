package com.example.ui.screens.settings

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.sync.SyncStatus
import com.example.ui.theme.Bilingual
import com.example.ui.viewmodels.PosViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun CloudSyncSettingsScreen(
    viewModel: PosViewModel,
    lang: String,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val syncState by viewModel.cloudSyncUiState.collectAsStateWithLifecycle()
    val conflicts by viewModel.cloudSyncConflicts.collectAsStateWithLifecycle()
    val migration by viewModel.cloudMigrationProgress.collectAsStateWithLifecycle()

    var serverUrl by remember(syncState.session.serverUrl) { mutableStateOf(syncState.session.serverUrl) }
    var email by remember { mutableStateOf(syncState.session.userEmail) }
    var password by remember { mutableStateOf("") }
    var mfaCode by remember { mutableStateOf("") }
    var isLoggingIn by remember { mutableStateOf(false) }

    val primaryBlue = Color(0xFF1D6AE5)
    val surfaceBg = Color(0xFFF8FAFC)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(surfaceBg)
    ) {
        SettingsSubHeader(
            title = Bilingual.tr(lang, "المزامنة السحابية والمتاجر", "Sync Cloud & Magasins", "Cloud Sync & Stores"),
            onBack = onBack
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Live Sync Status Overview Card
            val statusColor = when (syncState.status) {
                SyncStatus.SYNCED -> Color(0xFF16A34A)
                SyncStatus.SYNCING -> Color(0xFF2563EB)
                SyncStatus.PENDING -> Color(0xFFD97706)
                SyncStatus.FAILED -> Color(0xFFDC2626)
                SyncStatus.CONFLICT -> Color(0xFF9333EA)
            }
            val statusLabel = when (syncState.status) {
                SyncStatus.SYNCED -> Bilingual.tr(lang, "متزامن (SYNCED)", "Synchronisé", "SYNCED")
                SyncStatus.SYNCING -> Bilingual.tr(lang, "جاري المزامنة...", "Synchronisation...", "SYNCING")
                SyncStatus.PENDING -> Bilingual.tr(lang, "قيد الانتظار (${syncState.pendingCount})", "En attente (${syncState.pendingCount})", "PENDING (${syncState.pendingCount})")
                SyncStatus.FAILED -> Bilingual.tr(lang, "فشل مؤقت (${syncState.failedCount})", "Échec (${syncState.failedCount})", "FAILED (${syncState.failedCount})")
                SyncStatus.CONFLICT -> Bilingual.tr(lang, "تعارض محاسبي (${syncState.openConflictsCount})", "Conflit (${syncState.openConflictsCount})", "CONFLICT (${syncState.openConflictsCount})")
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, Color(0xFFE2E8F0)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Filled.CloudSync, contentDescription = null, tint = primaryBlue)
                            Text(
                                text = Bilingual.tr(lang, "حالة المزامنة السحابية", "État de la synchronisation", "Cloud Sync Status"),
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                        }
                        Surface(color = statusColor.copy(alpha = 0.14f), shape = RoundedCornerShape(20.dp)) {
                            Text(
                                text = statusLabel,
                                color = statusColor,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        MetricPill(Bilingual.tr(lang, "قيد الانتظار", "En attente", "Pending"), "${syncState.pendingCount}", Color(0xFFD97706))
                        MetricPill(Bilingual.tr(lang, "متزامن", "Sync", "Synced"), "${syncState.syncedCount}", Color(0xFF16A34A))
                        MetricPill(Bilingual.tr(lang, "أخطاء", "Erreurs", "Failed"), "${syncState.failedCount}", Color(0xFFDC2626))
                        MetricPill(Bilingual.tr(lang, "تعارضات", "Conflits", "Conflicts"), "${syncState.openConflictsCount}", Color(0xFF9333EA))
                    }

                    if (syncState.session.lastSyncAt > 0L) {
                        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(syncState.session.lastSyncAt))
                        Text(
                            text = Bilingual.tr(lang, "آخر مزامنة: $fmt", "Dernière sync : $fmt", "Last sync: $fmt"),
                            fontSize = 12.sp,
                            color = Color(0xFF64748B)
                        )
                    }
                    syncState.lastError?.let { err ->
                        Text(text = err, color = Color(0xFFDC2626), fontSize = 12.5.sp)
                    }
                    syncState.lastMessage?.let { msg ->
                        Text(text = msg, color = Color(0xFF15803D), fontSize = 12.5.sp)
                    }
                }
            }

            // 2. Cloud Account Login OR Connected Merchant/Store Card
            Card(
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, Color(0xFFE2E8F0)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!syncState.session.isAuthenticated) {
                        Text(
                            text = Bilingual.tr(lang, "ربط الجهاز بحساب RM.POS السحابي", "Connecter au Cloud RM.POS", "Connect to RM.POS Cloud"),
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        OutlinedTextField(
                            value = serverUrl,
                            onValueChange = { serverUrl = it },
                            label = { Text(Bilingual.tr(lang, "رابط الخادم (HTTPS)", "URL du serveur (HTTPS)", "Cloud API URL (HTTPS)")) },
                            placeholder = { Text("https://api.your-domain.com") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("cloud_server_url_input")
                        )
                        OutlinedTextField(
                            value = email,
                            onValueChange = { email = it },
                            label = { Text(Bilingual.tr(lang, "البريد الإلكتروني للحساب", "E-mail du compte", "Cloud Email")) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("cloud_email_input")
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text(Bilingual.tr(lang, "كلمة المرور", "Mot de passe", "Password")) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("cloud_password_input")
                        )
                        if (syncState.mfaRequired) {
                            OutlinedTextField(
                                value = mfaCode,
                                onValueChange = { mfaCode = it },
                                label = { Text(Bilingual.tr(lang, "رمز التحقق TOTP (6 أرقام)", "Code MFA TOTP (6 chiffres)", "TOTP MFA Code")) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("cloud_mfa_input")
                            )
                        }
                        Button(
                            onClick = {
                                if (serverUrl.isBlank() || email.isBlank() || password.isBlank()) {
                                    Toast.makeText(context, Bilingual.tr(lang, "يرجى إدخال رابط الخادم والبريد وكلمة المرور", "Veuillez remplir tous les champs", "Please fill all required fields"), Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                isLoggingIn = true
                                viewModel.loginToCloud(serverUrl, email, password, mfaCode.takeIf { it.isNotBlank() }) { ok, msg ->
                                    isLoggingIn = false
                                    if (ok) password = ""
                                    Toast.makeText(context, if (ok) Bilingual.tr(lang, "تم الاتصال بالسحابة بنجاح", "Connecté au Cloud", "Cloud connected") else msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                            enabled = !isLoggingIn,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("cloud_login_button")
                        ) {
                            Icon(Icons.Filled.CloudDone, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(Bilingual.tr(lang, "تسجيل الدخول وربط المتجر", "Se connecter et lier", "Sign In & Link Store"))
                        }
                    } else {
                        Text(
                            text = Bilingual.tr(lang, "الحساب السحابي المرتبط", "Compte Cloud lié", "Connected Cloud Account"),
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Text(
                            text = "${syncState.session.userFullName} (${syncState.session.userEmail})",
                            fontSize = 13.5.sp,
                            color = Color(0xFF0F172A)
                        )
                        Text(
                            text = Bilingual.tr(
                                lang,
                                "التاجر: ${syncState.session.activeMerchantName.ifBlank { syncState.session.activeMerchantId }} • المتجر: ${syncState.session.activeStoreName.ifBlank { syncState.session.activeStoreId }}",
                                "Marchand : ${syncState.session.activeMerchantName} • Magasin : ${syncState.session.activeStoreName}",
                                "Merchant: ${syncState.session.activeMerchantName} • Store: ${syncState.session.activeStoreName}"
                            ),
                            fontSize = 13.sp,
                            color = Color(0xFF334155)
                        )

                        // Multi-store switcher for merchants with multiple branches
                        val allStores = syncState.session.memberships.flatMap { m ->
                            m.stores.map { s -> Triple(m.merchantId, s.storeId, "${m.merchantName} - ${s.storeName}") }
                        }
                        if (allStores.size > 1) {
                            Text(
                                text = Bilingual.tr(lang, "تبديل الفرع / المتجر:", "Changer de magasin :", "Switch Store:"),
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            )
                            allStores.forEach { (mId, sId, label) ->
                                val selected = mId == syncState.session.activeMerchantId && sId == syncState.session.activeStoreId
                                OutlinedButton(
                                    onClick = { viewModel.switchCloudStore(mId, sId) },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                ) {
                                    if (selected) Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = Color(0xFF16A34A))
                                    Spacer(Modifier.width(6.dp))
                                    Text(label)
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = Bilingual.tr(lang, "المزامنة التلقائية في الخلفية", "Sync automatique en arrière-plan", "Automatic Background Sync"),
                                fontSize = 14.sp
                            )
                            Switch(
                                checked = syncState.session.autoSyncEnabled,
                                onCheckedChange = { viewModel.setCloudAutoSyncEnabled(it) },
                                modifier = Modifier.testTag("cloud_auto_sync_switch")
                            )
                        }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { viewModel.triggerCloudSyncNow() },
                                enabled = !syncState.isSyncing,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("cloud_sync_now_button")
                            ) {
                                Icon(Icons.Filled.Sync, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(Bilingual.tr(lang, "مزامنة الآن", "Synchroniser", "Sync Now"))
                            }
                            OutlinedButton(
                                onClick = { viewModel.logoutFromCloud() },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("cloud_logout_button")
                            ) {
                                Icon(Icons.Filled.CloudOff, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text(Bilingual.tr(lang, "فصل الحساب", "Déconnecter", "Sign Out"))
                            }
                        }
                    }
                }
            }

            // 3. Safe Legacy Local-to-Cloud Migration Card (Phase 8)
            if (syncState.session.isAuthenticated) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, Color(0xFFCBD5E1)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Filled.CloudUpload, contentDescription = null, tint = Color(0xFF0F766E))
                            Text(
                                text = Bilingual.tr(lang, "ترحيل البيانات المحلية القديمة إلى السحابة", "Migration des données locales vers le Cloud", "Migrate Legacy Local Data to Cloud"),
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.5.sp
                            )
                        }
                        Text(
                            text = Bilingual.tr(
                                lang,
                                "يأخذ نسخة احتياطية مشفّرة تلقائياً قبل الرفع، ويحافظ على أرقام الفواتير والتواريخ دون حذف البيانات المحلية، مع إمكانية الاستئناف عند انقطاع الإنترنت.",
                                "Crée une sauvegarde chiffrée avant l'envoi, conserve les numéros de factures et ne supprime jamais les données locales.",
                                "Creates an encrypted safety backup first, preserves original invoice numbers & timestamps, supports resumable uploads, and never deletes local data."
                            ),
                            fontSize = 12.5.sp,
                            color = Color(0xFF475569)
                        )
                        if (migration.isRunning) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                text = "${migration.stage}: ${migration.enqueuedRecords} / ${migration.totalRecords}",
                                fontSize = 12.sp,
                                color = primaryBlue
                            )
                        }
                        if (migration.verificationNote.isNotBlank()) {
                            Text(
                                text = migration.verificationNote,
                                fontSize = 12.5.sp,
                                color = if (migration.verifiedWithCloud) Color(0xFF15803D) else Color(0xFFB45309)
                            )
                        }
                        migration.errorMessage?.let { err ->
                            Text(text = err, fontSize = 12.5.sp, color = Color(0xFFDC2626))
                        }
                        Button(
                            onClick = { viewModel.runLegacyCloudMigration() },
                            enabled = !migration.isRunning,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F766E)),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("cloud_migrate_legacy_button")
                        ) {
                            Icon(Icons.Filled.Backup, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(Bilingual.tr(lang, "بدء / استئناف ترحيل البيانات إلى السحابة", "Démarrer / Reprendre la migration", "Start / Resume Cloud Migration"))
                        }
                    }
                }
            }

            // 4. Accounting Conflict Resolution Log (No Silent LWW)
            if (conflicts.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFAF5FF)),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, Color(0xFFD8B4FE)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = Bilingual.tr(lang, "تعارضات المزامنة المحاسبية (${conflicts.size})", "Conflits comptables (${conflicts.size})", "Accounting Sync Conflicts (${conflicts.size})"),
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF6B21A8)
                        )
                        conflicts.forEach { c ->
                            Surface(color = Color.White, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Color(0xFFE9D5FF))) {
                                Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("${c.entityType} #${c.localId} (${c.conflictCode})", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                    Text(c.conflictReason, fontSize = 12.sp, color = Color(0xFF475569))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = { viewModel.resolveCloudSyncConflict(c.id, "RESOLVED_KEEP_SERVER") }) {
                                            Text(Bilingual.tr(lang, "اعتماد السحابة", "Garder Cloud", "Accept Cloud"))
                                        }
                                        TextButton(onClick = { viewModel.resolveCloudSyncConflict(c.id, "RESOLVED_ADJUSTMENT") }) {
                                            Text(Bilingual.tr(lang, "تسوية محاسبية", "Ajustement", "Marked Adjusted"))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun MetricPill(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = color)
        Text(label, fontSize = 11.sp, color = Color(0xFF64748B))
    }
}
