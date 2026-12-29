package top.yukonga.mishka.ui.screen.subscription

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import top.yukonga.mishka.R
import top.yukonga.mishka.domain.model.ProfileType
import top.yukonga.mishka.domain.model.Subscription
import top.yukonga.mishka.platform.showToast
import top.yukonga.mishka.ui.component.AdaptiveTopAppBar
import top.yukonga.mishka.ui.component.AppSymbols
import top.yukonga.mishka.ui.component.GlassDialogTextButton
import top.yukonga.mishka.ui.component.TopBarIconButton
import top.yukonga.mishka.ui.component.TopLayer
import top.yukonga.mishka.ui.component.blur.BlurredBar
import top.yukonga.mishka.ui.component.blur.LocalPageBackdrop
import top.yukonga.mishka.ui.component.blur.rememberBlurBackdrop
import top.yukonga.mishka.ui.component.overScrollVertical
import top.yukonga.mishka.ui.platform.setPlainText
import top.yukonga.mishka.ui.theme.StatusColors
import top.yukonga.mishka.ui.util.horizontalCutoutPadding
import top.yukonga.mishka.util.FormatUtils
import top.yukonga.mishka.util.formatEpochMillisAsLocal
import top.yukonga.mishka.util.formatExpireAsLocal
import top.yukonga.mishka.viewmodel.ProfileOperation
import top.yukonga.mishka.viewmodel.SubscriptionUiState
import top.yukonga.mishka.viewmodel.SubscriptionViewModel
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * 订阅列表页面
 */
@Composable
fun SubscriptionScreen(
    viewModel: SubscriptionViewModel,
    bottomPadding: Dp = 0.dp,
    onNavigateAdd: () -> Unit = {},
    onNavigateEdit: (uuid: String) -> Unit = {},
    onActiveChanged: (() -> Unit)? = null,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    SubscriptionScreenContent(
        uiState = uiState,
        bottomPadding = bottomPadding,
        onUpdateAll = { viewModel.updateAllSubscriptions() },
        onNavigateAdd = onNavigateAdd,
        onSelect = { id ->
            if (viewModel.setActive(id)) {
                onActiveChanged?.invoke()
            }
        },
        onRefresh = { viewModel.fetchSubscription(it) },
        onDelete = { id ->
            viewModel.removeSubscription(id) { onActiveChanged?.invoke() }
        },
        onEdit = onNavigateEdit,
        onCancelUpdate = { viewModel.cancelCurrentUpdate() },
        onReorder = { ids -> viewModel.reorderSubscriptions(ids) },
    )
}

@Composable
private fun SubscriptionScreenContent(
    uiState: SubscriptionUiState = SubscriptionUiState(),
    bottomPadding: Dp = 0.dp,
    onUpdateAll: () -> Unit = {},
    onNavigateAdd: () -> Unit = {},
    onSelect: (String) -> Unit = {},
    onRefresh: (String) -> Unit = {},
    onDelete: (String) -> Unit = {},
    onEdit: (String) -> Unit = {},
    onCancelUpdate: () -> Unit = {},
    onReorder: (List<String>) -> Unit = {},
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop()
    val blurActive = backdrop != null
    var showOrderDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            BlurredBar(backdrop = backdrop, blurActive = blurActive) {
                AdaptiveTopAppBar(
                    title = stringResource(R.string.subscription_title),
                    scrollBehavior = scrollBehavior,
                    navigationIcon = {},
                    actions = {
                        if (uiState.subscriptions.size > 1) {
                            TopBarIconButton(
                                onClick = { showOrderDialog = true },
                                glassIcon = AppSymbols.Sort1,
                                contentDescription = stringResource(R.string.subscription_order_title),
                            )
                        }
                        if (uiState.subscriptions.any { it.url.isNotBlank() }) {
                            TopBarIconButton(
                                onClick = onUpdateAll,
                                enabled = !uiState.isLoading,
                                glassIcon = AppSymbols.Refresh,
                                contentDescription = stringResource(R.string.subscription_update_all),
                            )
                        }
                        TopBarIconButton(
                            onClick = onNavigateAdd,
                            glassIcon = AppSymbols.Add,
                            contentDescription = stringResource(R.string.subscription_add),
                        )
                    },
                )
            }
        },
    ) { innerPadding ->
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 320.dp),
            modifier = Modifier
                .fillMaxSize()
                .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                .horizontalCutoutPadding()
                .scrollEndHaptic()
                .overScrollVertical(scrollBehavior)
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                start = 12.dp,
                end = 12.dp,
                top = innerPadding.calculateTopPadding() + 12.dp,
                bottom = bottomPadding + 12.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (uiState.error.isNotEmpty()) {
                item(key = "error", span = { GridItemSpan(maxLineSpan) }) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        insideMargin = PaddingValues(16.dp),
                    ) {
                        Text(
                            text = uiState.error,
                            color = StatusColors.danger,
                        )
                    }
                }
            }

            if (uiState.subscriptions.isEmpty()) {
                item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 120.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.subscription_no_config),
                            fontSize = 16.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Text(
                            text = stringResource(R.string.subscription_tap_add),
                            modifier = Modifier.padding(top = 6.dp),
                            fontSize = 14.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else {
                items(uiState.subscriptions, key = { it.id }) { sub ->
                    SubscriptionItem(
                        subscription = sub,
                        isLoading = uiState.isLoading,
                        modifier = Modifier.fillMaxWidth(),
                        onSelect = { onSelect(sub.id) },
                        onRefresh = { onRefresh(sub.id) },
                        onDelete = { onDelete(sub.id) },
                        onEdit = { onEdit(sub.id) },
                    )
                }
            }
        }
    }

    // 批量更新优先展示（含 currentName + (done/total) + step）；
    // 单条走 importProgress，标题由 operation 区分（列表页触发的是 Update）。
    val updateAll = uiState.updateAll
    if (updateAll != null) {
        val progressText = stringResource(
            R.string.subscription_updating_progress,
            updateAll.currentName,
            updateAll.completed + 1,
            updateAll.total,
        )
        val step = updateAll.currentStep?.let { "$progressText\n${importStepLabel(it)}" } ?: progressText
        ImportProgressDialog(
            show = true,
            step = step,
            title = stringResource(R.string.subscription_updating_title),
            onCancel = onCancelUpdate,
        )
    } else {
        val title = when (uiState.operation) {
            ProfileOperation.Update -> stringResource(R.string.subscription_update_config)
            else -> stringResource(R.string.subscription_import_config)
        }
        ImportProgressDialog(
            show = uiState.importProgress != null,
            step = uiState.importProgress?.let { importStepLabel(it) } ?: stringResource(R.string.common_processing),
            title = title,
            onCancel = onCancelUpdate,
        )
    }

    SubscriptionOrderDialog(
        show = showOrderDialog,
        subscriptions = uiState.subscriptions,
        onDismiss = { showOrderDialog = false },
        onConfirm = { ids ->
            showOrderDialog = false
            onReorder(ids)
        },
    )
}

/**
 * 自定义排序弹窗：用上下按钮而不是拖拽——列表项高度不一，拖拽要接管 Lazy 手势，
 * 换来的收益远小于维护成本；顺序本身也会被「失效自动切换」复用，需要的是稳定结果。
 */
@Composable
private fun SubscriptionOrderDialog(
    show: Boolean,
    subscriptions: List<Subscription>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    var ordered by remember(subscriptions) {
        mutableStateOf(subscriptions.map { it.id to it.name.ifBlank { "" } })
    }

    fun move(from: Int, to: Int) {
        if (to !in ordered.indices) return
        ordered = ordered.toMutableList().apply { add(to, removeAt(from)) }
    }

    GlassDialog(
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = stringResource(R.string.subscription_order_title),
        summary = stringResource(R.string.subscription_order_summary),
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 340.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            ordered.forEachIndexed { index, (_, name) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = name.ifBlank { stringResource(R.string.subscription_config) },
                        modifier = Modifier.weight(1f),
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(
                        onClick = { move(index, index - 1) },
                        enabled = index > 0,
                        minHeight = 32.dp,
                        minWidth = 32.dp,
                    ) {
                        Text("↑", fontSize = 18.sp)
                    }
                    IconButton(
                        onClick = { move(index, index + 1) },
                        enabled = index < ordered.lastIndex,
                        minHeight = 32.dp,
                        minWidth = 32.dp,
                    ) {
                        Text("↓", fontSize = 18.sp)
                    }
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlassDialogTextButton(
                text = stringResource(R.string.common_cancel),
                modifier = Modifier.weight(1f),
                onClick = onDismiss,
            )
            GlassDialogTextButton(
                text = stringResource(R.string.common_confirm),
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
                onClick = { onConfirm(ordered.map { it.first }) },
            )
        }
    }
}

@Composable
private fun SubscriptionItem(
    subscription: Subscription,
    isLoading: Boolean,
    modifier: Modifier = Modifier,
    onSelect: () -> Unit,
    onRefresh: () -> Unit,
    onDelete: () -> Unit,
    onEdit: () -> Unit,
) {
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    val moreAnchor = rememberGlassPopupAnchor()
    val displayName = subscription.name.ifBlank { stringResource(R.string.subscription_config) }

    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val hasUrl = subscription.url.isNotBlank()

    fun copyLink() {
        if (!hasUrl) return
        scope.launch { clipboard.setPlainText(subscription.url) }
        showToast(context.getString(R.string.subscription_link_copied))
    }

    fun shareLink() {
        if (!hasUrl) return
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT, subscription.url)
        }
        context.startActivity(android.content.Intent.createChooser(intent, context.getString(R.string.subscription_share_link)))
    }

    val moreEntries = buildList {
        if (hasUrl) {
            add(DropdownEntry(items = listOf(
                DropdownItem(text = stringResource(R.string.subscription_copy_link), selected = false, onClick = { copyLink() }),
                DropdownItem(text = stringResource(R.string.subscription_share_link), selected = false, onClick = { shareLink() }),
            )))
        }
        val actionItems = buildList {
            add(DropdownItem(text = stringResource(R.string.common_edit), selected = false, onClick = onEdit))
            if (hasUrl && !isLoading) {
                add(DropdownItem(text = stringResource(R.string.common_update), selected = false, onClick = onRefresh))
            }
        }
        add(DropdownEntry(items = actionItems))
        add(DropdownEntry(items = listOf(
            DropdownItem(text = stringResource(R.string.common_delete), selected = false, onClick = { showDeleteDialog = true }),
        )))
    }

    Card(
        modifier = modifier,
        insideMargin = PaddingValues(16.dp),
        onClick = onSelect,
        pressFeedbackType = PressFeedbackType.Sink,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = subscription.name.ifBlank { stringResource(R.string.subscription_config) },
                modifier = Modifier.weight(1f),
                fontSize = 17.sp,
                fontWeight = FontWeight(550),
                color = MiuixTheme.colorScheme.onSurface,
            )
            if (subscription.isActive) {
                val activeColor = StatusColors.healthy
                Text(
                    text = stringResource(R.string.subscription_in_use),
                    fontSize = 12.sp,
                    fontWeight = FontWeight(750),
                    color = activeColor,
                    modifier = Modifier
                        .squircleBackground(activeColor.copy(alpha = 0.15f), 6.dp)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
            ) {
                if (subscription.total > 0) {
                    val used = subscription.upload + subscription.download
                    Text(
                        text = stringResource(
                            R.string.subscription_used_traffic,
                            FormatUtils.formatBytes(used),
                            FormatUtils.formatBytes(subscription.total)
                        ),
                        modifier = Modifier.padding(top = 2.dp),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.subscription_no_traffic),
                        modifier = Modifier.padding(top = 2.dp),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }

                if (subscription.updatedAt > 0) {
                    Text(
                        text = stringResource(R.string.subscription_updated_at, formatEpochMillisAsLocal(subscription.updatedAt)),
                        modifier = Modifier.padding(top = 2.dp),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }

                if (subscription.expire > 0) {
                    // 到期时间标准为 Unix 秒，阈值换算与 formatExpireAsLocal 保持一致
                    val expireMillis = if (subscription.expire < 10_000_000_000L) subscription.expire * 1000 else subscription.expire
                    val expired = expireMillis < System.currentTimeMillis()
                    Text(
                        text = stringResource(R.string.subscription_expire, formatExpireAsLocal(subscription.expire)),
                        modifier = Modifier.padding(top = 2.dp),
                        fontSize = 12.sp,
                        color = if (expired) StatusColors.danger else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }


            IconButton(
                onClick = { showMoreMenu = true },
                minHeight = 35.dp,
                minWidth = 35.dp,
                backgroundColor = MiuixTheme.colorScheme.secondaryContainer,
                modifier = Modifier.glassPopupAnchor(anchor = moreAnchor, cornerRadius = 17.dp),
            ) {
                Icon(
                    modifier = Modifier
                        .size(20.dp)
                        .glassPopupAnchorContent(moreAnchor),
                    imageVector = AppSymbols.MoreCircle,
                    contentDescription = stringResource(R.string.common_edit),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Spacer(Modifier.width(8.dp))
            IconButton(
                onClick = onRefresh,
                enabled = !isLoading && subscription.url.isNotBlank(),
                minHeight = 35.dp,
                minWidth = 35.dp,
                backgroundColor = MiuixTheme.colorScheme.secondaryContainer,
            ) {
                Icon(
                    modifier = Modifier.size(20.dp),
                    imageVector = AppSymbols.Refresh,
                    contentDescription = stringResource(R.string.common_update),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Spacer(Modifier.width(8.dp))
            IconButton(
                onClick = { showDeleteDialog = true },
                minHeight = 35.dp,
                minWidth = 35.dp,
                backgroundColor = MiuixTheme.colorScheme.secondaryContainer,
            ) {
                Icon(
                    modifier = Modifier.size(20.dp),
                    imageVector = AppSymbols.Delete,
                    contentDescription = stringResource(R.string.common_delete),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }

    GlassDialog(
        show = showDeleteDialog,
        backdrop = LocalPageBackdrop.current,
        title = stringResource(R.string.subscription_delete_title),
        summary = stringResource(R.string.subscription_delete_summary, displayName),
        onDismissRequest = { showDeleteDialog = false },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlassDialogTextButton(
                text = stringResource(R.string.common_cancel),
                modifier = Modifier.weight(1f),
                onClick = { showDeleteDialog = false },
            )
            GlassDialogTextButton(
                text = stringResource(R.string.common_confirm),
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
                onClick = {
                    showDeleteDialog = false
                    onDelete()
                },
            )
        }
    }

    TopLayer {
        GlassIconDropdownMenu(
            show = showMoreMenu,
            onDismissRequest = { showMoreMenu = false },
            anchor = moreAnchor,
            anchorContent = {
                Icon(
                    imageVector = AppSymbols.MoreCircle,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.size(20.dp),
                )
            },
            entries = moreEntries,
            backdrop = LocalPageBackdrop.current,
        )
    }
}

private fun sampleSubscriptionUiState(): SubscriptionUiState = SubscriptionUiState(
    subscriptions = persistentListOf(
        Subscription(
            id = "sub-1",
            name = "ATRI",
            type = ProfileType.Url,
            url = "https://example.com/sub",
            upload = 31L * 1024 * 1024 * 1024,
            download = 120L * 1024 * 1024 * 1024,
            total = 1000L * 1024 * 1024 * 1024,
            expire = 1792661580L,
            updatedAt = 1792575180000L,
            isActive = true,
            imported = true,
        ),
        Subscription(
            id = "sub-2",
            name = "Backup Airport",
            type = ProfileType.Url,
            url = "https://example.com/backup",
            upload = 5L * 1024 * 1024 * 1024,
            download = 25L * 1024 * 1024 * 1024,
            total = 200L * 1024 * 1024 * 1024,
            expire = 1792315180L,
            updatedAt = 1792488780000L,
            isActive = false,
            imported = true,
        ),
    ),
)

@Preview(showBackground = true)
@Composable
private fun SubscriptionScreenPreview() {
    MiuixTheme {
        SubscriptionScreenContent(uiState = sampleSubscriptionUiState())
    }
}

@Preview(showBackground = true, widthDp = 1280, heightDp = 800)
@Composable
private fun SubscriptionScreenTabletPreview() {
    MiuixTheme {
        SubscriptionScreenContent(uiState = sampleSubscriptionUiState())
    }
}
