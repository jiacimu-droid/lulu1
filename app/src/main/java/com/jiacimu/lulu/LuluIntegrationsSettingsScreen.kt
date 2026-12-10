package com.jiacimu.lulu

import com.jiacimu.lulu.design.LuluCssScaffold
import com.jiacimu.lulu.design.LuluCssTopAppBar
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.data.WebSearchProvider
import com.jiacimu.lulu.data.ImageSearchProvider
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LuluIntegrationsSettingsScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var searchProvider by remember { mutableStateOf(WebSearchProvider.savedProvider(context)) }
    var googleKey by remember { mutableStateOf(WebSearchProvider.savedGoogleKey(context)) }
    var googleModel by remember { mutableStateOf(WebSearchProvider.savedGoogleModel(context)) }
    var fallback by remember { mutableStateOf(WebSearchProvider.savedFallback(context)) }
    var deepSeekKey by remember { mutableStateOf(WebSearchProvider.savedDeepSeekKey(context)) }
    var tavilyKey by remember { mutableStateOf(WebSearchProvider.savedKey(context)) }
    var searchStatus by remember { mutableStateOf("") }
    var searchBusy by remember { mutableStateOf(false) }
    var searchExpanded by remember { mutableStateOf(false) }
    var imageExpanded by remember { mutableStateOf(false) }
    var serperKey by remember { mutableStateOf(ImageSearchProvider.serperKey(context)) }
    var giphyKey by remember { mutableStateOf(ImageSearchProvider.giphyKey(context)) }
    var imageBusy by remember { mutableStateOf(false) }
    var imageStatus by remember { mutableStateOf("") }


    LuluCssScaffold(
        cssPage = "Integrations",
        topBar = {
            LuluCssTopAppBar(
                title = { Text("联网与阅读") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Outlined.ArrowBack, contentDescription = "返回设置")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            IntegrationSettingsCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("网络搜索", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { searchExpanded = !searchExpanded }) {
                        Text(if (searchExpanded) "收起" else "设置")
                    }
                }
                if (searchExpanded) {
                    Text("搜索服务商", style = MaterialTheme.typography.labelLarge)
                    WebSearchProvider.providerOptions.forEach { provider ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = searchProvider == provider, onClick = {
                                searchProvider = provider; searchStatus = "尚未保存"
                            })
                            Text(provider)
                        }
                    }
                    OutlinedTextField(
                        value = googleKey,
                        onValueChange = { googleKey = it.take(256); searchStatus = "尚未保存" },
                        label = { Text("Google API Key（留空复用 AI Studio）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible(),
                    )
                    Text(if (WebSearchProvider.hasGoogleLibraryKey()) "已找到官方 AI Studio API 配置，可留空复用"
                        else "未找到官方 AI Studio 配置，请填写 Google API Key",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = googleModel,
                        onValueChange = { googleModel = it.take(100); searchStatus = "尚未保存" },
                        label = { Text("Google 搜索专用模型 ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("余额／权限／限额拒绝时使用其他已配置搜索服务", modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall)
                        Switch(checked = fallback, onCheckedChange = { fallback = it; searchStatus = "尚未保存" })
                    }
                    Text("搜索和网页提取可能产生 API 费用；Google 检索摘要不等于网页正文。",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = deepSeekKey,
                        onValueChange = { deepSeekKey = it.take(256); searchStatus = "" },
                        label = { Text("DeepSeek Search API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible(),
                    )
                    OutlinedTextField(
                        value = tavilyKey,
                        onValueChange = { tavilyKey = it.take(256); searchStatus = "" },
                        label = { Text("Tavily API Key（备用）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible(),
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "当前：${WebSearchProvider.configuredProvider(context)}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            searchStatus = runCatching {
                                check(WebSearchProvider.saveSearchSettings(context, searchProvider,
                                    googleKey, googleModel, fallback, deepSeekKey, tavilyKey))
                                "已保存"
                            }.getOrElse { "保存失败：" + it.message.orEmpty() }
                        }) { Text("保存") }
                        TextButton(
                            enabled = !searchBusy && searchStatus != "尚未保存" && WebSearchProvider.isConfigured(context),
                            onClick = {
                                searchBusy = true
                                searchStatus = "正在测试…"
                                scope.launch {
                                    val outcome = withContext(Dispatchers.IO) {
                                        runCatching { WebSearchProvider.testSearch(context, "Google Gemini API 官方文档").size }
                                    }
                                    searchStatus = outcome.fold(
                                        onSuccess = { "搜索成功 · ${it} 条结果" },
                                        onFailure = { "搜索失败：${it.message.orEmpty().take(130)}" },
                                    )
                                    searchBusy = false
                                }
                            },
                        ) { Text("测试搜索") }
                    }
                    IntegrationFeedback(searchStatus)
                }
            }

            IntegrationSettingsCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("图片搜索", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { imageExpanded = !imageExpanded }) {
                        Text(if (imageExpanded) "收起" else "设置")
                    }
                }
                if (imageExpanded) {
                    OutlinedTextField(
                        value = serperKey,
                        onValueChange = { serperKey = it.take(256); imageStatus = "" },
                        label = { Text("Serper API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible(),
                    )
                    OutlinedTextField(
                        value = giphyKey,
                        onValueChange = { giphyKey = it.take(256); imageStatus = "" },
                        label = { Text("GIPHY API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().keepFocusedFieldVisible(),
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = {
                            imageStatus = runCatching {
                                check(ImageSearchProvider.saveKeys(context, serperKey, giphyKey))
                                "已保存"
                            }.getOrElse { "保存失败：${it.message.orEmpty()}" }
                        }) { Text("保存") }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            enabled = !imageBusy && ImageSearchProvider.configured(context, "serper"),
                            onClick = {
                                imageBusy = true
                                imageStatus = "正在测试 Serper…"
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching { ImageSearchProvider.search(context, "serper", "熊猫头表情包").size }
                                    }
                                    imageStatus = result.fold(
                                        onSuccess = { "Serper · ${it} 张" },
                                        onFailure = { "Serper 失败：${it.message.orEmpty().take(110)}" },
                                    )
                                    imageBusy = false
                                }
                            },
                        ) { Text("测 Serper") }
                        TextButton(
                            enabled = !imageBusy && ImageSearchProvider.configured(context, "giphy"),
                            onClick = {
                                imageBusy = true
                                imageStatus = "正在测试 GIPHY…"
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching { ImageSearchProvider.search(context, "giphy", "funny cat").size }
                                    }
                                    imageStatus = result.fold(
                                        onSuccess = { "GIPHY · ${it} 张" },
                                        onFailure = { "GIPHY 失败：${it.message.orEmpty().take(110)}" },
                                    )
                                    imageBusy = false
                                }
                            },
                        ) { Text("测 GIPHY") }
                    }
                    IntegrationFeedback(imageStatus)
                }
            }


        }
    }
}

@Composable
private fun IntegrationSettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
private fun IntegrationFeedback(message: String) {
    if (message.isNotBlank()) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = if (message.contains("失败") || message.contains("错误"))
                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
