package goto.app.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import goto.app.data.ApiClient
import goto.app.data.AppSettings
import goto.app.data.ProfileResponse
import goto.app.ui.ErrorState
import goto.app.ui.LoadingState
import goto.app.ui.dataOrNull

/**
 * 用户画像（GET /api/user/profile?peer=）：stated_facts / inferences 两个 section。
 */
@Composable
fun ProfileScreen(settings: AppSettings, api: ApiClient) {
    var profile by remember { mutableStateOf<ProfileResponse?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload, settings.baseUrl) {
        loading = true
        when (val r = api.userProfile(settings.peer)) {
            is goto.app.data.ApiResult.Ok -> {
                profile = r.data
                error = null
            }
            is goto.app.data.ApiResult.Err -> error = r.message
        }
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader("用户画像")
        when {
            loading && profile == null -> LoadingState()
            error != null -> ErrorState(error ?: "")
            profile == null -> ErrorState("无画像数据")
            else -> {
                val p = profile!!
                LazyColumn(
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item { FactSection("确定事实（亲述）", p.statedFacts, emphasized = true) }
                    item { FactSection("合理推断", p.inferences, emphasized = false) }
                }
            }
        }
    }
}

@Composable
private fun FactSection(title: String, facts: List<String>, emphasized: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "$title（${facts.size}）",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        if (facts.isEmpty()) {
            Text(
                "暂无",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            facts.forEach { fact ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (emphasized) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    ),
                ) {
                    Text(
                        fact,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    )
                }
            }
        }
    }
}
