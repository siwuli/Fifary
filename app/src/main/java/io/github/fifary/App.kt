package io.github.fifary

import io.github.fifary.ui.S
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import io.github.fifary.ui.list.LockedState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.fifary.data.Dav
import io.github.fifary.data.Note
import io.github.fifary.data.NotesStore
import io.github.fifary.data.PrivateVault
import io.github.fifary.data.SettingsStore
import io.github.fifary.data.SortMode
import io.github.fifary.data.ViewMode
import io.github.fifary.nav.PageHost
import io.github.fifary.nav.Screen
import io.github.fifary.nav.rememberNavigator
import io.github.fifary.ui.categories.CategoryManagerScreen
import io.github.fifary.ui.components.rememberSecretGate
import io.github.fifary.ui.editor.EditorScreen
import io.github.fifary.ui.list.NoteListScreen
import io.github.fifary.ui.settings.AboutScreen
import io.github.fifary.ui.settings.DebugScreen
import io.github.fifary.ui.settings.SettingsScreen
import io.github.fifary.ui.settings.SyncScreen
import io.github.fifary.ui.theme.FifaryTheme

@Composable
fun FifaryApp() {
    FifaryTheme {
        LaunchedEffect(Unit) { PrivateVault.prepare() }
        val navigator = rememberNavigator()
        val gate = rememberSecretGate()
        val lifecycle = LocalLifecycleOwner.current
        val context = LocalContext.current

        fun applyChange(operation: () -> Unit) {
            try {
                operation()
            } catch (error: Exception) {
                Toast.makeText(context, S("部分操作未完成，请检查文件和存储权限"), Toast.LENGTH_SHORT).show()
            }
        }

        // 私密区域 = 私密列表或一篇私密笔记。只有真的离开这块区域才上锁：
        // 在私密列表里打开一篇笔记、或者在里面新建，都不该再要一次密码
        val inPrivate = privateArea(navigator.stack.last())
        val window = LocalActivity.current?.window
        DisposableEffect(inPrivate, window) {
            val flag = WindowManager.LayoutParams.FLAG_SECURE
            val alreadySecure = window?.attributes?.flags?.and(flag) == flag
            if (inPrivate) window?.addFlags(flag)
            onDispose {
                if (inPrivate) {
                    PrivateVault.lock()
                    if (!alreadySecure) window?.clearFlags(flag)
                }
            }
        }

        // 一进私密区就自己弹验证，不用再点一下；取消之后那一下留给页面上的按钮。
        // 放在这里而不是列表页：列表页在后台栈里还挂着，别的地方不该突然冒出一张验证薄片
        LaunchedEffect(inPrivate, PrivateVault.unlocked, PrivateVault.verified) {
            if (inPrivate && PrivateVault.verified == true && !PrivateVault.unlocked && lifecycle.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                gate.run { }
            }
        }

        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    // 切后台就上锁：私密内容不能在最近任务里露脸
                    Lifecycle.Event.ON_STOP -> PrivateVault.lock()
                    // 回来时私密区域已经锁着了：先把密码要回来，不然这次的改动存不进去
                    Lifecycle.Event.ON_START -> {
                        // 回到前台先对一遍远端，再去开门（要密码的页面这时候可能已经锁了）
                        if (navigator.stack.last() !is Screen.Editor) Dav.auto(context)
                        if (PrivateVault.verified == true && !PrivateVault.unlocked && privateArea(navigator.stack.last())) gate.run { }
                    }
                    else -> Unit
                }
            }
            lifecycle.lifecycle.addObserver(observer)
            onDispose { lifecycle.lifecycle.removeObserver(observer) }
        }

        PageHost(navigator) { screen ->
            when (screen) {
                is Screen.Notes -> {
                    val folder = screen.folder
                    val sortMode = SettingsStore.sortMode
                    val notes = NotesStore.notesFor(folder)
                        // 私密笔记存的是密文，列表和编辑器只看明文
                        .map { note -> if (note.secret) note.copy(body = PrivateVault.plain(note)) else note }
                        .sortedWith(
                            compareByDescending<Note> { it.pinned }
                                .thenByDescending {
                                    if (sortMode == SortMode.UPDATED) it.updatedAt else it.createdAt
                                }
                        )
                    NoteListScreen(
                        folder = folder,
                        categories = NotesStore.folders(),
                        notes = notes,
                        viewMode = SettingsStore.viewMode,
                        sortMode = sortMode,
                        // 切分组替换根页面，不堆栈：返回键始终是"退出"
                        onSelectCategory = { path -> navigator.toRoot(Screen.Notes(path)) },
                        onOpenNote = { note ->
                            val area = if (note.secret) NotesStore.PRIVATE else note.folder
                            navigator.open(Screen.Editor(note.path, area))
                        },
                        onCreate = { navigator.open(Screen.Editor("", folder), fromBubble = true) },
                        onMove = { paths, target -> applyChange { NotesStore.move(paths, target) } },
                        onDelete = { paths -> applyChange { NotesStore.delete(paths) } },
                        onRestore = { paths -> applyChange { NotesStore.restore(paths) } },
                        onPurge = { paths -> applyChange { NotesStore.purge(paths) } },
                        onPin = { paths -> applyChange { NotesStore.togglePin(paths) } },
                        onSetSecret = { paths, secret ->
                            val key = PrivateVault.key
                            if (key != null) {
                                if (secret) {
                                    applyChange {
                                        NotesStore.makeSecret(paths, key)
                                        navigator.toRoot(Screen.Notes(NotesStore.PRIVATE))
                                    }
                                } else {
                                    applyChange { NotesStore.makePublic(paths, key) }
                                }
                            }
                        },
                        onToggleView = {
                            SettingsStore.updateViewMode(
                                if (SettingsStore.viewMode == ViewMode.LIST) ViewMode.GRID else ViewMode.LIST
                            )
                        },
                        onSelectSort = { mode -> SettingsStore.updateSortMode(mode) },
                        onOpenCategories = { navigator.open(Screen.Categories) },
                        onOpenSettings = { navigator.open(Screen.Settings) },
                    )
                }

                is Screen.Editor -> {
                    var path by remember(screen.path) { mutableStateOf(screen.path) }
                    val note = NotesStore.byPath(path)
                        ?.let { n -> if (n.secret) n.copy(body = PrivateVault.plain(n)) else n }
                    val stash: (String, String) -> Boolean = { title, body ->
                        try {
                            path = NotesStore.save(path, screen.folder, title, body)
                            true
                        } catch (error: Exception) {
                            val locked = (note?.secret == true || screen.folder == NotesStore.PRIVATE) && !PrivateVault.unlocked
                            val message = if (locked) "私密笔记已锁定，这次改动没保存" else "保存失败，请检查笔记和存储空间后重试"
                            Toast.makeText(context, S(message), Toast.LENGTH_SHORT).show()
                            false
                        }
                    }
                    // 换笔记时必须重开编辑页：页面槽位会被复用，WebView 里还是上一条的正文，
                    // 点完成就把上一条的内容写进这一条（真把用户笔记覆盖过）
                    key(screen.path) {
                        val locked = (screen.folder == NotesStore.PRIVATE || note?.secret == true) && !PrivateVault.unlocked
                        var opened by remember { mutableStateOf(!locked) }
                        LaunchedEffect(locked) { if (!locked) opened = true }
                        // 未解锁时不初始化空白正文。切后台后保留已有编辑器，但遮住内容并清掉输入焦点。
                        Box(Modifier.fillMaxSize()) {
                            if (opened) {
                                Box(if (locked) Modifier.alpha(0f).clearAndSetSemantics { } else Modifier) {
                                    EditorScreen(
                                        note = note,
                                        folder = note?.folder ?: screen.folder,
                                        onDiscard = { navigator.back() },
                                        onStash = { title, body -> stash(title, body) },
                                        onSave = { title, body ->
                                            if (stash(title, body)) navigator.back()
                                        },
                                    )
                                }
                            }
                            if (locked) {
                                val focus = LocalFocusManager.current
                                LaunchedEffect(Unit) { focus.clearFocus(force = true) }
                                Surface(Modifier.fillMaxSize()) { LockedState(0.dp) { gate.run { } } }
                                BackHandler { navigator.back() }
                            }
                        }
                    }
                }

                Screen.Categories -> CategoryManagerScreen(
                    categories = NotesStore.folders(),
                    totalNotes = NotesStore.notesFor("").size,
                    trashCount = NotesStore.notesFor(NotesStore.TRASH).size,
                    secretCount = NotesStore.notesFor(NotesStore.PRIVATE).size,
                    secretEnabled = PrivateVault.enabled,
                    onOpenAll = { navigator.selectCategory("") },
                    onOpenCategory = { path -> navigator.selectCategory(path) },
                    onOpenTrash = { navigator.selectCategory(NotesStore.TRASH) },
                    onOpenSecret = { navigator.selectCategory(NotesStore.PRIVATE) },
                    onCreate = { name ->
                        if (!NotesStore.createFolder(name)) {
                            Toast.makeText(context, S("分组名无效、已存在或目录不可写"), Toast.LENGTH_SHORT).show()
                        }
                    },
                    onRename = { from, to ->
                        if (from != to.trim() && !NotesStore.renameFolder(from, to)) {
                            Toast.makeText(context, S("分组名无效、已存在或目录不可写"), Toast.LENGTH_SHORT).show()
                        }
                    },
                    onDelete = { path -> applyChange { NotesStore.deleteFolder(path) } },
                    onSetSecret = { path ->
                        PrivateVault.key?.let { key ->
                            applyChange { NotesStore.makeSecret(NotesStore.notesFor(path).map { it.path }.toSet(), key) }
                        }
                    },
                    onReorder = { order -> SettingsStore.updateFolderOrder(order) },
                    onClose = { navigator.back() },
                )

                Screen.Settings -> SettingsScreen(
                    onBack = { navigator.back() },
                    onOpenSync = { navigator.open(Screen.Sync) },
                    onOpenAbout = { navigator.open(Screen.About) },
                    onOpenDebug = { navigator.open(Screen.Debug) },
                )

                Screen.Sync -> SyncScreen(onBack = { navigator.back() })
                Screen.About -> AboutScreen(onBack = { navigator.back() })
                Screen.Debug -> DebugScreen(onBack = { navigator.back() })
            }
        }
    }
}

// 这一屏算不算在私密区域里：私密列表，或者正在编辑一篇私密笔记
private fun privateArea(screen: Screen): Boolean = when (screen) {
    is Screen.Notes -> screen.folder == NotesStore.PRIVATE
    is Screen.Editor -> screen.folder == NotesStore.PRIVATE || NotesStore.byPath(screen.path)?.secret == true
    else -> false
}
