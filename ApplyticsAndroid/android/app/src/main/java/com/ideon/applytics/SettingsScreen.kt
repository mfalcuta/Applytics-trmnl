package com.ideon.applytics

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun SettingsScreen(vm: MainViewModel, onDone: () -> Unit) {
    val context = LocalContext.current
    var draft by remember { mutableStateOf(vm.creds) }
    BackHandler(enabled = vm.creds.isComplete) { onDone() }

    val pickKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            val text = context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            if (text != null) {
                draft = draft.copy(privateKey = text)
                // AuthKey_ABC123XYZ.p8 -> the Key ID is in the file name.
                val name = uri.lastPathSegment?.substringAfterLast('/') ?: ""
                if (draft.keyId.isBlank() && name.startsWith("AuthKey_")) {
                    draft = draft.copy(keyId = name.removePrefix("AuthKey_").substringBefore('.'))
                }
            }
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("App Store Connect", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Use a key with the Sales role (Users and Access → Integrations → App Store Connect API). " +
                    "It's stored encrypted on this phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Field("Key ID", draft.keyId) { draft = draft.copy(keyId = it) }
            Field("Issuer ID", draft.issuerId) { draft = draft.copy(issuerId = it) }
            Field("Vendor Number", draft.vendorNumber) { draft = draft.copy(vendorNumber = it) }
            Field("Analytics request ID (optional)", draft.analyticsRequestId) { draft = draft.copy(analyticsRequestId = it) }
            Field("Proceeds currency", draft.currency) { draft = draft.copy(currency = it.uppercase()) }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { pickKey.launch(arrayOf("*/*")) }) { Text("Choose .p8 file…") }
            }
            OutlinedTextField(
                value = draft.privateKey,
                onValueChange = { draft = draft.copy(privateKey = it) },
                label = { Text("Private key (.p8 contents)") },
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                modifier = Modifier.fillMaxWidth().height(150.dp),
            )

            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (vm.creds.isComplete) OutlinedButton(onClick = onDone) { Text("Cancel") }
                Button(
                    onClick = { vm.saveCredentials(draft); onDone() },
                    enabled = draft.isComplete,
                ) { Text("Save") }
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
