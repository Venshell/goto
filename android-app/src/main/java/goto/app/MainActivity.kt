package goto.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.Hub
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import goto.app.data.ApiClient
import goto.app.data.AppSettings
import goto.app.data.Prefs
import goto.app.screens.EntityGraphScreen
import goto.app.screens.HomeScreen
import goto.app.screens.LicensesScreen
import goto.app.screens.MemoryDetailScreen
import goto.app.screens.MemoryListScreen
import goto.app.screens.ProfileScreen
import goto.app.screens.SettingsScreen
import goto.app.screens.TimelineScreen
import goto.app.ui.theme.GotoTheme
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarDefaults
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 底部导航入口（契约：首页/记忆/时间线/实体/画像/设置）。 */
private data class NavItem(val route: String, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

private val bottomNavItems = listOf(
    NavItem("home", "首页", Icons.Filled.Home),
    NavItem("memories", "记忆", Icons.Filled.Memory),
    NavItem("timeline", "时间线", Icons.Filled.Timeline),
    NavItem("entities", "实体", Icons.Filled.Hub),
    NavItem("profile", "画像", Icons.Filled.Person),
    NavItem("settings", "设置", Icons.Filled.Settings),
)

/**
 * 管理端入口（M3-B）：单 Activity + NavHost + 底部 NavigationBar。
 * 数据流：AppContainer 持有 ApiClient 单例；BaseUrl/peer 从 SharedPreferences 读，
 * Settings 保存后经 onSettingsSaved 触发重组刷新。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()
        val api = AppContainer.apiClient(this)
        val initialSettings = Prefs.load(this)
        api.baseUrl = initialSettings.baseUrl
        setContent {
            var settings by remember { mutableStateOf(initialSettings) }
            GotoTheme {
                AppScaffold(api, settings) { settings = it }
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}

@Composable
private fun AppScaffold(api: ApiClient, settings: AppSettings, onSettingsSaved: (AppSettings) -> Unit) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    Scaffold(
        bottomBar = {
            // 详情类路由不显示底部导航
            if (currentRoute in bottomNavItems.map { it.route }) {
                // MIUI 底部导航：极简白底 + 顶部 0.5dp 细线，选中项只变色加粗，
                // 不使用 Material 的 pill 指示器（那是 Material3 的标志，不是 MIUI 语言）。
                NavigationBar(
                    color = MiuixTheme.colorScheme.surface,
                    showDivider = true,
                ) {
                    bottomNavItems.forEach { item ->
                        NavigationBarItem(
                            selected = currentRoute == item.route,
                            onClick = {
                                navController.navigate(item.route) {
                                    popUpTo(navController.graph.startDestinationId) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = item.icon,
                            label = item.label,
                            // 库默认选中/未选中同色（只靠字重区分）；本 App 用主色强化选中态，
                            // 未选中用次级文字色，符合 MIUI「选中蓝、未选中灰」的观感。
                            colors = NavigationBarDefaults.navigationBarItemColors(
                                unselectedContentColor = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                selectedContentColor = MiuixTheme.colorScheme.primary,
                            ),
                        )
                    }
                }
            }
        },
    ) { padding ->
        AppNavHost(
            navController = navController,
            api = api,
            settings = settings,
            onSettingsSaved = onSettingsSaved,
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
private fun AppNavHost(
    navController: NavHostController,
    api: ApiClient,
    settings: AppSettings,
    onSettingsSaved: (AppSettings) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavHost(navController = navController, startDestination = "home", modifier = modifier) {
        composable("home") {
            HomeScreen(settings, api)
        }
        composable("memories") {
            MemoryListScreen(settings, api, onOpenMemory = { id ->
                navController.navigate("memory/$id")
            })
        }
        composable("memory/{id}") { entry ->
            val id = entry.arguments?.getString("id").orEmpty()
            MemoryDetailScreen(id, api, onBack = { navController.popBackStack() })
        }
        composable("timeline") {
            TimelineScreen(settings, api)
        }
        composable("entities") {
            EntityGraphScreen(settings, api)
        }
        composable("profile") {
            ProfileScreen(settings, api)
        }
        composable("settings") {
            SettingsScreen(
                settings, api,
                onSettingsSaved = onSettingsSaved,
                onOpenLicenses = { navController.navigate("licenses") },
            )
        }
        // 开源许可页：Apache-2.0 依赖的声明义务（随 APK 分发须可查阅）
        composable("licenses") {
            LicensesScreen()
        }
    }
}
