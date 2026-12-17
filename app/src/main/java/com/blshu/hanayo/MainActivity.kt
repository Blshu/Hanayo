package com.blshu.hanayo

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.blshu.kotori.api.KotoriApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.woheller69.freeDroidWarn.FreeDroidWarn
import com.blshu.hanayo.BuildConfig

// 기본 공식 레포
const val DEFAULT_REPO_URL = "https://raw.githubusercontent.com/Blshu/kotori-repo/main/repo.json"
private const val PREFS_NAME = "hanayo_prefs"
private const val KEY_REPO_URLS = "repo_urls"

data class HanayoPackage(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val apkUrl: String
)

data class HanayoRepo(
    val name: String,
    val url: String,
    val packages: List<HanayoPackage>
)

// SharedPreferences에 레포 URL 목록 저장/불러오기
fun loadSavedRepoUrls(context: Context): List<String> {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_REPO_URLS, null) ?: return listOf(DEFAULT_REPO_URL)
    return runCatching {
        val arr = JSONArray(raw)
        val list = List(arr.length()) { arr.getString(it) }.filter { it.isNotBlank() }
        if (list.isEmpty()) listOf(DEFAULT_REPO_URL) else list
    }.getOrElse { listOf(DEFAULT_REPO_URL) }
}

fun saveRepoUrls(context: Context, urls: List<String>) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val arr = JSONArray()
    urls.distinct().forEach { arr.put(it) }
    prefs.edit().putString(KEY_REPO_URLS, arr.toString()).apply()
}

// 앱 설치 여부 확인
fun isPackageInstalled(context: Context, packageName: String): Boolean {
    return runCatching {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    }.getOrDefault(false)
}

fun getInstalledVersion(context: Context, packageName: String): String? {
    return runCatching {
        context.packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull()
}

fun isNewerVersion(remote: String, local: String): Boolean {
    val rParts = remote.split(".").map { it.toIntOrNull() ?: 0 }
    val lParts = local.split(".").map { it.toIntOrNull() ?: 0 }
    val maxLen = maxOf(rParts.size, lParts.size)
    for (i in 0 until maxLen) {
        val r = rParts.getOrElse(i) { 0 }
        val l = lParts.getOrElse(i) { 0 }
        if (r > l) return true
        if (r < l) return false
    }
    return false
}

// repo.json 다운로드 & 파싱
suspend fun fetchRepo(repoUrl: String): Result<HanayoRepo> = withContext(Dispatchers.IO) {
    runCatching {
        // 캐시 우회용 쿼리 파라미터 추가
        val sep = if (repoUrl.contains("?")) "&" else "?"
        val freshUrl = "$repoUrl${sep}t=${System.currentTimeMillis()}"

        val conn = (URL(freshUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            requestMethod = "GET"
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache")
        }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()

        val root = JSONObject(text)
        val repoName = root.optString("name", repoUrl)
        val arr = root.getJSONArray("packages")
        val pkgs = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                add(
                    HanayoPackage(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        version = obj.optString("version", "1.0.0"),
                        description = obj.optString("description", ""),
                        apkUrl = obj.getString("apkUrl")
                    )
                )
            }
        }
        HanayoRepo(name = repoName, url = repoUrl, packages = pkgs)
    }
}

// APK 다운로드 후 KotoriApi.installApk()로 무소음 설치
suspend fun downloadAndInstall(
    context: Context,
    pkg: HanayoPackage
): String = withContext(Dispatchers.IO) {
    try {
        // cacheDir 대신 externalFilesDir 사용 (uid=2000이 바로 접근 가능!)
        val dir = context.getExternalFilesDir(null) ?: context.cacheDir
        val outFile = File(dir, "${pkg.id}.apk")

        val conn = (URL(pkg.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 30_000
            requestMethod = "GET"
            instanceFollowRedirects = true // GitHub Releases 리다이렉트 허용!
        }
        conn.inputStream.use { input ->
            outFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        conn.disconnect()

        val tmpPath = "/data/local/tmp/${pkg.id}.apk"
        val copyRes = KotoriApi.exec("cp '${outFile.absolutePath}' '$tmpPath' && chmod 644 '$tmpPath'")
        if (!copyRes.ok) {
            return@withContext "Copy failed (${outFile.length()} bytes): ${copyRes.output}"
        }

        val installRes = KotoriApi.installApk(tmpPath)
        KotoriApi.exec("rm -f '$tmpPath'")
        outFile.delete()

        if (installRes.ok && installRes.output.contains("Success", ignoreCase = true)) {
            "Installed ${pkg.name}!"
        } else {
            "Install result: ${installRes.output}"
        }
    } catch (e: Exception) {
        "ERROR: ${e.message}"
    }
}


// KotoriApi.uninstallPackage()로 무소음 삭제
suspend fun uninstallPkg(pkg: HanayoPackage): String = withContext(Dispatchers.IO) {
    val res = KotoriApi.uninstallPackage(pkg.id)
    if (res.ok && res.output.contains("Success", ignoreCase = true)) {
        "Removed ${pkg.name}!"
    } else {
        "Remove result: ${res.output}"
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        FreeDroidWarn.showWarningOnUpgrade(this, BuildConfig.VERSION_CODE);
        setContent {
            MaterialTheme {
                HanayoApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HanayoApp() {
    val appContext = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableIntStateOf(0) }
    var kotoriStatus by remember { mutableStateOf("Checking Kotori...") }
    var isConnected by remember { mutableStateOf(false) }

    var repoUrls by remember { mutableStateOf(loadSavedRepoUrls(appContext)) }
    var repos by remember { mutableStateOf<List<HanayoRepo>>(emptyList()) }
    var installedMap by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    var statusMessage by remember { mutableStateOf("") }
    var workingId by remember { mutableStateOf<String?>(null) }

    var installedVersions by remember { mutableStateOf(emptyMap<String, String?>()) }

    fun refreshInstalled(packages: List<HanayoPackage>) {
        installedVersions = packages.associate { it.id to getInstalledVersion(appContext, it.id) }
    }
    // 앱 켜질 때: 데몬 ping + 저장된 레포(기본 Blshu/kotori-repo 포함) 자동 로드
    LaunchedEffect(Unit) {
        val pingRes = KotoriApi.ping(retries = 2)
        isConnected = pingRes.ok
        kotoriStatus = if (pingRes.ok) "Kotori Connected (${pingRes.output})" else "Kotori Disconnected"

        val loaded = mutableListOf<HanayoRepo>()
        for (url in repoUrls) {
            fetchRepo(url).onSuccess { loaded.add(it) }
        }
        repos = loaded
        refreshInstalled(loaded.flatMap { it.packages })
    }

    val allPackages = remember(repos) { repos.flatMap { it.packages } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Hanayo", fontWeight = FontWeight.Bold)
                        Text(
                            text = kotoriStatus,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isConnected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error
                        )
                    }
                },
                actions = {
                    TextButton(onClick = {
                        scope.launch {
                            statusMessage = "Refreshing..."
                            val res = KotoriApi.ping(retries = 1)
                            isConnected = res.ok
                            kotoriStatus = if (res.ok) "Kotori Connected (${res.output})"
                            else "Kotori Disconnected"

                            val loaded = mutableListOf<HanayoRepo>()
                            for (url in repoUrls) {
                                fetchRepo(url).onSuccess { loaded.add(it) }
                            }
                            repos = loaded
                            refreshInstalled(loaded.flatMap { it.packages })
                            statusMessage = "Refreshed (${loaded.sumOf { it.packages.size }} pkgs)"
                        }
                    }) {
                        Text("Refresh")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Star, contentDescription = null) },
                    label = { Text("Featured") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.List, contentDescription = null) },
                    label = { Text("Sources") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Home, contentDescription = null) },
                    label = { Text("Packages") }
                )
            }
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (statusMessage.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = statusMessage,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            when (selectedTab) {
                0 -> FeaturedScreen(kotoriStatus, isConnected, repos.size, allPackages.size)
                1 -> SourcesScreen(
                    repos = repos,
                    onAddRepo = { rawUrl ->
                        val url = rawUrl.trim()
                        scope.launch {
                            statusMessage = "Loading repo..."
                            fetchRepo(url).fold(
                                onSuccess = { repo ->
                                    val newUrls = (repoUrls + repo.url).distinct()
                                    repoUrls = newUrls
                                    saveRepoUrls(appContext, newUrls)

                                    val updatedRepos = repos.filterNot { it.url == repo.url } + repo
                                    repos = updatedRepos
                                    refreshInstalled(updatedRepos.flatMap { it.packages })
                                    statusMessage = "Added ${repo.name} (${repo.packages.size} pkgs)"
                                },
                                onFailure = {
                                    statusMessage = "Repo load failed: ${it.message}"
                                }
                            )
                        }
                    },
                    onRemoveRepo = { repo ->
                        val newUrls = repoUrls.filterNot { it == repo.url }
                        repoUrls = newUrls
                        saveRepoUrls(appContext, newUrls)

                        val updatedRepos = repos.filterNot { it.url == repo.url }
                        repos = updatedRepos
                        refreshInstalled(updatedRepos.flatMap { it.packages })
                        statusMessage = "Removed ${repo.name}"
                    }
                )
                2 -> PackagesScreen(
                    packages = allPackages,
                    installedVersions = installedVersions,
                    workingId = workingId,
                    onGetClick = { pkg ->
                        scope.launch {
                            workingId = pkg.id
                            statusMessage = "Installing ${pkg.name}..."
                            statusMessage = downloadAndInstall(appContext, pkg)
                            refreshInstalled(allPackages)
                            workingId = null
                        }
                    },
                    onRemoveClick = { pkg ->
                        scope.launch {
                            workingId = pkg.id
                            statusMessage = "Removing ${pkg.name}..."
                            statusMessage = uninstallPkg(pkg)
                            refreshInstalled(allPackages)
                            workingId = null
                        }
                    }
                )
            }
        }
    }
}

@Composable
fun FeaturedScreen(status: String, connected: Boolean, repoCount: Int, pkgCount: Int) {
    Column(modifier = Modifier.padding(16.dp)) {
        Text("Welcome to Hanayo", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Daemon Status", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(status)
                if (!connected) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Kotori 앱에서 데몬을 먼저 실행해 줘!",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text("Sources: $repoCount • Packages: $pkgCount", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
fun SourcesScreen(
    repos: List<HanayoRepo>,
    onAddRepo: (String) -> Unit,
    onRemoveRepo: (HanayoRepo) -> Unit
) {
    var repoUrl by remember { mutableStateOf("") }
    Column(modifier = Modifier.padding(16.dp)) {
        Text("Repositories", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = repoUrl,
            onValueChange = { repoUrl = it },
            label = { Text("repo.json URL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                if (repoUrl.isNotBlank()) {
                    onAddRepo(repoUrl)
                    repoUrl = ""
                }
            }
        ) {
            Text("Add Source")
        }

        Spacer(Modifier.height(16.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(repos, key = { it.url }) { repo ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(12.dp).fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(repo.name, fontWeight = FontWeight.SemiBold)
                            Text(repo.url, style = MaterialTheme.typography.labelSmall)
                            Text("${repo.packages.size} packages", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { onRemoveRepo(repo) }) {
                            Text("Remove")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PackagesScreen(
    packages: List<HanayoPackage>,
    installedVersions: Map<String, String?>,
    workingId: String?,
    onGetClick: (HanayoPackage) -> Unit,
    onRemoveClick: (HanayoPackage) -> Unit
) {
    if (packages.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Sources 탭에서 repo.json을 먼저 추가해 줘!")
        }
        return
    }

    val context = LocalContext.current

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(packages, key = { it.id }) { pkg ->
            val installedVer = installedVersions[pkg.id]
            val hasUpdate = installedVer != null && isNewerVersion(pkg.version, installedVer)
            val isWorking = workingId == pkg.id

            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // 👇 이 Column(패키지 이름·버전·설명)이 빠져 있어서 버튼만 왼쪽에 뜬 거야!
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = pkg.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "${pkg.id} • v${pkg.version}",
                            style = MaterialTheme.typography.labelSmall
                        )
                        if (installedVer != null) {
                            Text(
                                text = "Installed: v$installedVer",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Text(
                            text = pkg.description,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    // 오른쪽 버튼 (GET / UPDATE / REMOVE)
                    when {
                        installedVer == null -> {
                            Button(
                                enabled = workingId == null,
                                onClick = { onGetClick(pkg) }
                            ) {
                                Text(if (isWorking) "..." else "GET")
                            }
                        }
                        hasUpdate -> {
                            Button(
                                enabled = workingId == null,
                                onClick = { onGetClick(pkg) }
                            ) {
                                Text(if (isWorking) "..." else "UPDATE")
                            }
                        }
                        else -> {
                            OutlinedButton(
                                enabled = workingId == null,
                                onClick = { onRemoveClick(pkg) }
                            ) {
                                Text(if (isWorking) "..." else "REMOVE")
                            }
                        }
                    }
                }
            }

        }
    }
}
