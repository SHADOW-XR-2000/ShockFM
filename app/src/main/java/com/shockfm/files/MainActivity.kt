package com.shockfm.files

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.hardware.usb.UsbManager
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

class MainActivity : Activity() {

    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private val ui = Handler(Looper.getMainLooper())

    // состояние
    private var fs: Fs? = null
    private var cwd = ""
    private var rootPath = ""
    private var entries: List<Entry> = emptyList()
    private val sel = LinkedHashSet<String>()
    private var sort = 0 // 0 имя, 1 размер, 2 дата (сначала новые)
    private var userSort = 0 // сортировка, выбранная кнопкой SORT; «Загрузки» открываются по дате временно
    private lateinit var head: LinearLayout
    private lateinit var headDiv: View
    private lateinit var mini: MiniPlayer
    private var screen: PlayerScreen? = null
    private var videoScr: VideoScreen? = null
    private var videoLandscape = false

    /** Куда вернуться, когда закрывается архив: накопитель, папка, корень и сортировка. */
    private class Back(val fs: Fs, val cwd: String, val root: String, val sort: Int)
    private var archiveBack: Back? = null
    private var seq = 0
    private var loading = false
    private var error: String? = null
    private var space: Space? = null
    private val remotes = HashMap<String, Fs>()
    private val opticals = HashMap<String, OpticalFs>()

    // вью
    private lateinit var titleTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var infoBox: LinearLayout
    private lateinit var pathTv: TextView
    private lateinit var spaceTv: TextView
    private lateinit var spaceBar: SpaceBar
    private lateinit var msgTv: TextView
    private lateinit var list: ListView
    private lateinit var home: ScrollView
    private lateinit var homeBox: LinearLayout
    private lateinit var tools: LinearLayout
    private val fileAdapter = FileAdapter()
    private lateinit var frame: FrameLayout
    private var viewer: ImageViewer? = null

    // режим выбора файла для другого приложения (GET_CONTENT / PICK)
    private var pick = false
    private var pickMulti = false
    private var pickMimes: List<String> = emptyList()

    private class Stat {
        @Volatile var files = 0L
        @Volatile var dirs = 0L
        @Volatile var bytes = 0L
        @Volatile var errs = 0
        @Volatile var done = false
        @Volatile var cancel = false
        @Volatile var dim = ""
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            // тома монтируются с задержкой
            for (d in longArrayOf(800, 2500, 5000)) {
                ui.postDelayed({ if (fs == null) buildHome() }, d)
            }
        }
    }

    // ------------------------------------------------------------------ жизненный цикл

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = C.BG
        window.navigationBarColor = C.BG
        File(cacheDir, "open").deleteRecursively()
        Ops.exec.execute { sweep() }

        val act = intent?.action
        pick = act == Intent.ACTION_GET_CONTENT || act == Intent.ACTION_PICK
        if (pick) {
            pickMulti = intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
            val arr = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)
            pickMimes = if (arr != null && arr.isNotEmpty()) arr.toList() else listOfNotNull(intent.type)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.BG)
        }

        // шапка
        head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
        }
        titleTv = tv("SHOCK//FILES", 15f, C.CYAN, true)
        statusTv = tv("", 11f, C.AMBER)
        head.addView(titleTv, lp(0, WRAP, 1f))
        head.addView(statusTv)
        head.addView(
            shockButton(this, "CFG", C.CYAN) { settingsDialog() },
            lp(WRAP, WRAP).apply { leftMargin = dp(10) }
        )
        root.addView(head)
        headDiv = divider()
        root.addView(headDiv)

        // путь + свободное место
        infoBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        pathTv = tv("", 12f, C.TEXT).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
        }
        spaceBar = SpaceBar(this)
        spaceTv = tv("", 10.5f, C.DIM)
        infoBox.addView(pathTv)
        infoBox.addView(spaceBar, lp(MATCH, WRAP).apply { topMargin = dp(8) })
        infoBox.addView(spaceTv, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        root.addView(infoBox)
        root.addView(divider())

        msgTv = tv("", 12f, C.RED).apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
        }
        root.addView(msgTv)

        // список файлов
        list = ListView(this).apply {
            divider = null
            dividerHeight = 0
            selector = ColorDrawable(Color.TRANSPARENT)
            cacheColorHint = Color.TRANSPARENT
            adapter = fileAdapter
            setOnItemClickListener { _, _, pos, _ -> onRowClick(pos) }
            setOnItemLongClickListener { _, _, pos, _ ->
                onRowLong(pos)
                true
            }
        }
        root.addView(list, lp(MATCH, 0, 1f))

        // главный экран источников
        homeBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(16))
        }
        home = ScrollView(this).apply { addView(homeBox) }
        root.addView(home, lp(MATCH, 0, 1f))

        mini = MiniPlayer(this) { openPlayer() }
        root.addView(mini)

        // панель действий
        root.addView(divider())
        tools = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        root.addView(tools)

        frame = FrameLayout(this).apply { addView(root, FrameLayout.LayoutParams(MATCH, MATCH)) }
        setContentView(frame)

        registerReceiver(receiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        })
        registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addDataScheme("file")
        })

        if (pick) titleTv.text = "SELECT FILE" + if (pickMulti) "S" else ""
        render()
        if (!hasAccess()) askAccess()
    }

    override fun onResume() {
        super.onResume()
        if (fs == null) buildHome()
    }

    override fun onDestroy() {
        try { unregisterReceiver(receiver) } catch (e: Exception) { }
        viewer?.close()
        val all = remotes.values.toList()
        Ops.exec.execute { all.forEach { try { it.close() } catch (e: Exception) { } } }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            videoScr != null -> videoScr?.close(false)
            viewer != null -> viewer?.close()
            screen != null -> screen?.close()
            sel.isNotEmpty() -> { sel.clear(); render() }
            fs != null && canUp() -> goUp()
            fs is ZipFs && archiveBack != null -> leaveArchive()
            fs != null -> toHome()
            else -> super.onBackPressed()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (fs == null) buildHome()
    }

    // ------------------------------------------------------------------ доступ к памяти

    private fun hasAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun askAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            AlertDialog.Builder(this)
                .setTitle("ACCESS REQUIRED")
                .setMessage("GRANT ALL-FILES ACCESS TO BROWSE STORAGE.")
                .setPositiveButton("GRANT") { _, _ ->
                    try {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                        )
                    } catch (e: Exception) {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
                .setNegativeButton("LATER", null)
                .show()
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1
            )
        }
    }

    // ------------------------------------------------------------------ хелперы UI

    private fun lp(w: Int, h: Int, wt: Float = 0f) = LinearLayout.LayoutParams(w, h, wt)

    private fun tv(t: String, sp: Float, c: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = t
            mono(sp, c, bold)
        }

    private fun divider() = View(this).apply {
        setBackgroundColor(C.LINE)
        layoutParams = lp(MATCH, dp(1))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun msg(x: Throwable): String =
        x.message?.takeIf { it.isNotBlank() } ?: x.javaClass.simpleName

    private fun wrap(v: View) = FrameLayout(this).apply {
        setPadding(dp(16), dp(8), dp(16), dp(4))
        addView(v)
    }

    private fun alert(title: String, text: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun field(hint: String, value: String, pass: Boolean = false, num: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            setText(value)
            mono(13f, C.TEXT)
            setHintTextColor(C.DIM)
            inputType = when {
                pass -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                num -> InputType.TYPE_CLASS_NUMBER
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            setSingleLine()
            background = box(this@MainActivity, C.PANEL, C.LINE)
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = states(box(this@MainActivity, C.SEL, C.CYAN), box(this@MainActivity, C.PANEL, C.LINE))
        isClickable = true
        layoutParams = lp(MATCH, WRAP).apply { topMargin = dp(8) }
    }

    private fun section(t: String) = tv("// $t", 11f, C.AMBER, true).apply {
        setPadding(dp(2), dp(16), 0, dp(2))
    }

    private fun kindColor(k: String) = when (k) {
        "SD" -> C.AMBER
        "USB" -> C.GREEN
        else -> C.CYAN
    }

    // ------------------------------------------------------------------ настройки

    private fun settingsDialog() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }

        fun toggle(label: String, get: () -> Boolean, set: (Boolean) -> Unit) {
            val b = shockButton(this, "", C.CYAN) {}
            fun upd() {
                b.text = "$label: ${if (get()) "ON" else "OFF"}"
                b.setTextColor(if (get()) C.CYAN else C.DIM)
            }
            b.setOnClickListener {
                set(!get())
                upd()
            }
            upd()
            col.addView(b, lp(MATCH, WRAP).apply { topMargin = dp(6) })
        }

        toggle("ASK APP ON OPEN", { Prefs.askOpen }, { Prefs.askOpen = it })
        toggle("AUDIO PLAYER", { Prefs.player }, { Prefs.player = it })
        toggle("VIDEO PLAYER", { Prefs.video }, { Prefs.video = it })
        toggle("THUMBNAILS", { Prefs.thumbs }, { Prefs.thumbs = it })
        toggle("ANIMATE GIF / WEBP", { Prefs.anim }, { Prefs.anim = it })
        col.addView(
            tv(
                "ASK APP ON OPEN: OFF = FILES OPEN IN THE DEFAULT APP, ON = ALWAYS SHOW THE APP LIST. " +
                    "THE OPEN… BUTTON ALWAYS SHOWS IT.\n" +
                    "THUMBNAILS ARE SHOWN FOR LOCAL STORAGE ONLY. GIF ANIMATION NEEDS ANDROID 9+.",
                10f, C.DIM
            )
                .apply { setPadding(0, dp(10), 0, 0) }
        )

        AlertDialog.Builder(this)
            .setTitle("SETTINGS")
            .setView(col)
            .setPositiveButton("OK", null)
            .setOnDismissListener { fileAdapter.notifyDataSetChanged() }
            .show()
    }

    // ------------------------------------------------------------------ главный экран

    private fun buildHome() {
        homeBox.removeAllViews()

        homeBox.addView(section("QUICK ACCESS"))
        homeBox.addView(downloadsCard())
        homeBox.addView(trashCard())
        // категории: открывается список папок, где лежат файлы выбранного типа
        val cats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in Cat.values()) {
            cats.addView(
                shockButton(this, c.tab, C.CYAN) { openCategory(c) },
                lp(0, WRAP, 1f).apply { setMargins(dp(2), dp(8), dp(2), 0) }
            )
        }
        homeBox.addView(cats)

        homeBox.addView(section("STORAGE"))
        for (v in Volumes.list(this)) homeBox.addView(volCard(v))

        homeBox.addView(section("USB HOST (OTG)"))
        val usb = Volumes.usb(this)
        if (usb.isEmpty()) homeBox.addView(tv("NO USB MASS-STORAGE DEVICES ATTACHED", 11f, C.DIM))
        for (d in usb) homeBox.addView(usbCard(d))

        homeBox.addView(section("EXTERNAL (OTHER APPS)"))
        homeBox.addView(shockButton(this, "+ ADD STORAGE FROM ANOTHER APP", C.AMBER) { addExternal() })
        for (x in Ext.load()) homeBox.addView(extCard(x))

        homeBox.addView(section("NETWORK"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(shockButton(this, "+ ADD LINK") { editProfile(null) }, lp(0, WRAP, 1f).apply { rightMargin = dp(4) })
        row.addView(shockButton(this, "SCAN LAN", C.AMBER) { scanDialog() }, lp(0, WRAP, 1f).apply { leftMargin = dp(4) })
        homeBox.addView(row)
        val profs = Store.load()
        if (profs.isEmpty()) {
            homeBox.addView(tv("NO SAVED LINKS", 11f, C.DIM).apply { setPadding(0, dp(8), 0, 0) })
        }
        for (p in profs) homeBox.addView(profCard(p))
    }

    private fun openCategory(c: Cat) {
        if (!hasAccess()) {
            askAccess()
            return
        }
        openBrowser(CategoryFs(c, Volumes.list(this)), 2)
    }

    /** Загрузки: папка Download, сразу отсортированная по дате, сначала новые. */
    private fun downloadsCard(): View {
        val c = card()
        c.addView(tv("[DIR] DOWNLOADS", 13f, C.AMBER, true))
        c.addView(tv("SORTED BY DATE, NEWEST FIRST", 10f, C.DIM))
        c.setOnClickListener {
            if (!hasAccess()) {
                askAccess()
                return@setOnClickListener
            }
            @Suppress("DEPRECATION")
            val d = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!d.exists()) d.mkdirs()
            openBrowser(LocalFs("DOWNLOADS", d.path), 2)
        }
        return c
    }

    // Накопитель, который предоставляет другое приложение (монтировщик дисков и т. п.), через системный выбор папки.
    private fun addExternal() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, 7)
        } catch (x: Exception) {
            toast("NO STORAGE PICKER ON THIS DEVICE")
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 7 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (x: Exception) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (y: Exception) { }
        }
        var name = ""
        try {
            val id = DocumentsContract.getTreeDocumentId(uri)
            contentResolver.query(
                DocumentsContract.buildDocumentUriUsingTree(uri, id),
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
            )?.use { if (it.moveToFirst()) name = it.getString(0) ?: "" }
        } catch (x: Exception) { }
        Ext.add(name.ifBlank { uri.lastPathSegment ?: "EXTERNAL" }, uri.toString())
        if (fs == null) buildHome()
    }

    private fun extCard(x: Ext.Item): View {
        val c = card()
        c.addView(tv("[EXT] ${x.name}", 13f, C.AMBER, true))
        c.addView(tv("PROVIDED BY ANOTHER APP", 10f, C.DIM))
        c.setOnClickListener { openBrowser(SafFs(x.name, Uri.parse(x.uri))) }
        c.setOnLongClickListener {
            AlertDialog.Builder(this).setTitle(x.name)
                .setMessage("REMOVE THIS STORAGE FROM THE LIST?")
                .setPositiveButton("REMOVE") { _, _ ->
                    Ext.remove(x.uri)
                    buildHome()
                }
                .setNegativeButton("CANCEL", null)
                .show()
            true
        }
        return c
    }

    private fun trashCard(): View {
        val c = card()
        c.addView(tv("[DIR] TRASH", 13f, C.RED, true))
        c.addView(tv("DELETED FILES: RESTORE OR EMPTY", 10f, C.DIM))
        c.setOnClickListener {
            if (!hasAccess()) {
                askAccess()
                return@setOnClickListener
            }
            openBrowser(TrashFs(), 2)
        }
        return c
    }

    private fun volCard(v: Vol): View {
        val c = card()
        val col = kindColor(v.kind)
        c.addView(tv("[${v.kind}] ${v.label}", 13f, col, true))
        c.addView(tv(v.path, 10f, C.DIM))
        var total = 0L
        var free = 0L
        try {
            val s = StatFs(v.path)
            total = s.blockCountLong * s.blockSizeLong
            free = s.availableBytes
        } catch (e: Exception) { }
        val bar = SpaceBar(this)
        if (total > 0) bar.frac = (total - free).toFloat() / total
        c.addView(bar, lp(MATCH, WRAP).apply { topMargin = dp(8) })
        c.addView(
            tv(
                if (total > 0) "FREE ${fmtSize(free)} / ${fmtSize(total)}" else "FREE: N/A",
                10.5f, C.TEXT
            ).apply { setPadding(0, dp(4), 0, 0) }
        )
        c.setOnClickListener {
            if (!hasAccess()) askAccess() else openBrowser(LocalFs(v.label, v.path))
        }
        return c
    }

    private fun usbCard(d: UsbDev): View {
        val c = card()
        val col = if (d.optical) C.AMBER else C.GREEN
        c.addView(tv("[${if (d.optical) "OPTICAL" else "USB"}] ${d.name}", 13f, col, true))
        c.addView(tv(d.id, 10f, C.DIM))
        c.addView(
            tv(
                if (d.optical) "TAP TO READ THE DISC DIRECTLY (ISO9660 / JOLIET). LONG PRESS FOR INFO."
                else "APPEARS IN STORAGE ONCE THE SYSTEM MOUNTS IT. LONG PRESS: READ AS DISC / INFO.",
                10f, C.DIM
            ).apply { setPadding(0, dp(4), 0, 0) }
        )
        c.setOnClickListener {
            if (d.optical) openOptical(d) else usbInfo()
        }
        c.setOnLongClickListener {
            AlertDialog.Builder(this).setTitle(d.name)
                .setItems(arrayOf("READ AS OPTICAL DISC", "INFO")) { _, w ->
                    if (w == 0) openOptical(d) else usbInfo()
                }
                .show()
            true
        }
        return c
    }

    private fun usbInfo() {
        alert(
            "USB DEVICE",
            "Android itself mounts flash drives and card readers (FAT32/exFAT, often NTFS on newer builds). " +
                "A mounted drive shows up under STORAGE after a few seconds.\n\n" +
                "Optical drives are usually not mounted by the system. For them this app has its own reader: " +
                "tap an OPTICAL card. It reads data discs (CD, DVD) with ISO9660 / Joliet / Rock Ridge. " +
                "Audio CDs, Blu-ray and UDF-only discs are not supported."
        )
    }

    /** Прямое чтение диска: разрешение на USB-устройство, затем виртуальная ФС с содержимым диска. */
    private fun openOptical(d: UsbDev) {
        UsbAccess.request(this, d.device) { ok ->
            if (!ok) {
                toast("USB PERMISSION DENIED")
            } else {
                val f = opticals.getOrPut(d.id) { OpticalFs(d.device, "DISC") }
                f.close() // диск мог смениться: открываем заново
                openBrowser(f)
            }
        }
    }

    private fun profCard(p: Profile): View {
        val c = card()
        c.addView(tv("[${p.proto.label}${if (p.tls) "S" else ""}] ${p.name}", 13f, C.CYAN, true))
        val tail = if (p.path.isNotBlank()) "  /${p.path.trim('/')}" else ""
        c.addView(tv("${p.host}:${p.port}$tail", 10f, C.DIM))
        c.setOnClickListener {
            val f = remotes.getOrPut(p.id) { openFs(p) }
            openBrowser(f)
        }
        c.setOnLongClickListener {
            AlertDialog.Builder(this).setTitle(p.name)
                .setItems(arrayOf("EDIT", "DELETE")) { _, w ->
                    if (w == 0) editProfile(p) else {
                        AlertDialog.Builder(this).setTitle("DELETE LINK")
                            .setMessage("REMOVE ${p.name}?")
                            .setPositiveButton("DELETE") { _, _ -> drop(p.id); Store.remove(p.id); buildHome() }
                            .setNegativeButton("CANCEL", null).show()
                    }
                }.show()
            true
        }
        return c
    }

    private fun drop(id: String) {
        val f = remotes.remove(id) ?: return
        Ops.exec.execute { try { f.close() } catch (e: Exception) { } }
    }

    // ------------------------------------------------------------------ редактор подключения

    private fun editProfile(old: Profile?, preset: Profile? = null) {
        val base = old ?: preset
        var cur = base?.proto ?: Proto.SMB

        val nameF = field("NAME", base?.name ?: "")
        val hostF = field("HOST / IP", base?.host ?: "")
        val portF = field("PORT", (base?.port ?: cur.port).toString(), num = true)
        val userF = field("USER (EMPTY = GUEST / ANONYMOUS)", base?.user ?: "")
        val passF = field("PASSWORD", base?.pass ?: "", pass = true)
        val pathF = field("", base?.path ?: "")
        val tlsB = shockButton(this, "HTTPS", C.CYAN) {}
        tlsB.isSelected = base?.tls ?: false
        val protoBtns = ArrayList<TextView>()

        fun defPort() = if (cur == Proto.DAV && tlsB.isSelected) 443 else cur.port
        var lastDef = if (base != null) -1 else defPort()

        fun sync() {
            val all = Proto.values()
            protoBtns.forEachIndexed { i, b -> b.isSelected = all[i] == cur }
            tlsB.visibility = if (cur == Proto.DAV) View.VISIBLE else View.GONE
            pathF.hint = if (cur == Proto.SMB) "SHARE NAME (EMPTY = LIST ALL SHARES)" else "START PATH (OPTIONAL)"
            val t = portF.text.toString()
            if (t.isBlank() || t == lastDef.toString()) portF.setText(defPort().toString())
            lastDef = defPort()
        }

        tlsB.setOnClickListener {
            tlsB.isSelected = !tlsB.isSelected
            sync()
        }

        val protoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (pr in Proto.values()) {
            val b = shockButton(this, pr.label) {
                cur = pr
                sync()
            }
            protoBtns.add(b)
            protoRow.addView(b, lp(0, WRAP, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }
        for (v in listOf<View>(protoRow, nameF, hostF, portF, userF, passF, pathF, tlsB)) {
            col.addView(v, lp(MATCH, WRAP).apply { topMargin = dp(6) })
        }
        sync()

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (old == null) "NEW LINK" else "EDIT LINK")
            .setView(ScrollView(this).apply { addView(col) })
            .setPositiveButton("SAVE", null)
            .setNegativeButton("CANCEL", null)
            .create()
        dlg.show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val host = hostF.text.toString().trim()
            val port = portF.text.toString().toIntOrNull() ?: cur.port
            if (host.isEmpty()) {
                toast("HOST REQUIRED")
                return@setOnClickListener
            }
            var p = Profile(
                name = nameF.text.toString().trim().ifEmpty { host },
                proto = cur,
                host = host,
                port = port,
                user = userF.text.toString().trim(),
                pass = passF.text.toString(),
                path = pathF.text.toString().trim(),
                tls = cur == Proto.DAV && tlsB.isSelected
            )
            if (old != null) p = p.copy(id = old.id)
            Store.put(p)
            drop(p.id)
            dlg.dismiss()
            buildHome()
        }
    }

    // ------------------------------------------------------------------ автопоиск сети

    private fun scanDialog() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        val prog = tv("SCANNING...", 11f, C.AMBER)
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(prog)
        panel.addView(ScrollView(this).apply { addView(listBox) }, lp(MATCH, dp(320)).apply { topMargin = dp(8) })

        var dlg: AlertDialog? = null
        var disc: Discovery? = null

        fun rebuild() {
            val d = disc ?: return
            listBox.removeAllViews()
            val hs = d.hosts.values.sortedBy { h ->
                h.ip.split('.').fold(0L) { a, s -> a * 256 + (s.toLongOrNull() ?: 0L) }
            }
            if (hs.isEmpty()) listBox.addView(tv("NOTHING FOUND YET", 11f, C.DIM))
            for (h in hs) {
                val c = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = box(this@MainActivity, C.PANEL, C.LINE)
                    layoutParams = lp(MATCH, WRAP).apply { bottomMargin = dp(6) }
                }
                c.addView(tv(h.ip + (h.name?.let { "  ($it)" } ?: ""), 12f, C.TEXT, true))
                val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for ((proto, port) in h.svc) {
                    chips.addView(
                        shockButton(this, proto.label, C.CYAN) {
                            dlg?.dismiss()
                            editProfile(
                                null,
                                Profile(name = h.name ?: h.ip, proto = proto, host = h.ip, port = port)
                            )
                        },
                        lp(0, WRAP, 1f).apply { setMargins(0, dp(6), dp(4), 0) }
                    )
                }
                c.addView(chips)
                listBox.addView(c)
            }
        }

        val d = Discovery(
            this,
            onChange = { rebuild() },
            onProgress = { a, b ->
                prog.text = when {
                    b == 0 -> "NO LOCAL NETWORK (WI-FI / ETHERNET / HOTSPOT)"
                    a < b -> "SCANNING $a / $b"
                    else -> "SCAN COMPLETE"
                }
            }
        )
        disc = d
        val dg = AlertDialog.Builder(this)
            .setTitle("LAN SCAN")
            .setView(panel)
            .setNegativeButton("CLOSE", null)
            .setOnDismissListener { d.stop() }
            .create()
        dlg = dg
        dg.show()
        rebuild()
        d.start()
    }

    // ------------------------------------------------------------------ навигация

    /** sortMode: временная сортировка для этого открытия (null — та, что выбрана кнопкой SORT). */
    private fun openBrowser(f: Fs, sortMode: Int? = null) {
        fs = f
        sort = sortMode ?: userSort
        entries = emptyList()
        cwd = ""
        rootPath = ""
        space = null
        error = null
        sel.clear()
        loading = true
        val my = ++seq
        render()
        Ops.exec.execute {
            try {
                val st = f.start()
                ui.post {
                    if (my == seq && fs === f) {
                        rootPath = st
                        load(st)
                    }
                }
            } catch (x: Exception) {
                ui.post {
                    if (fs === f) {
                        loading = false
                        error = msg(x)
                        render()
                    }
                }
            }
        }
    }

    private fun load(path: String) {
        val f = fs ?: return
        val my = ++seq
        loading = true
        error = null
        sel.clear()
        render()
        Ops.exec.execute {
            var res: List<Entry>? = null
            var err: String? = null
            var sp: Space? = null
            try {
                res = f.list(path)
                sp = try { f.space(path) } catch (x: Exception) { null }
            } catch (x: Exception) {
                err = msg(x)
            }
            ui.post {
                if (my == seq && fs === f) {
                    loading = false
                    if (err != null) {
                        error = err
                    } else {
                        cwd = path
                        entries = sortList((res ?: emptyList()).let { l ->
                            if (pick) l.filter { it.dir || mimeOk(it.name) } else l
                        })
                        space = sp
                    }
                    render()
                }
            }
        }
    }

    private fun canUp(): Boolean {
        val f = fs ?: return false
        if (cwd.isEmpty()) return false
        if (f is CategoryFs || f is TrashFs) return cwd != "/" // из папки — назад к списку
        return if (f.local) cwd.trimEnd('/') != rootPath.trimEnd('/') else cwd.trimEnd('/').isNotEmpty()
    }

    private fun goUp() = when {
        fs is CategoryFs -> load("/")
        fs is TrashFs -> load(if (Trash.isTop(cwd)) "/" else parentOf(cwd))
        else -> load(parentOf(cwd))
    }

    private fun toHome() {
        val z = fs as? ZipFs
        val od = fs as? OpticalFs
        archiveBack = null
        fs = null
        if (z != null) dropZip(z)
        if (od != null && Clip.fs !== od) Ops.exec.execute { od.close() }
        seq++
        loading = false
        error = null
        sel.clear()
        render()
    }

    // Сначала папки, потом файлы при любой сортировке; внутри группы порядок по имени, размеру или дате (сначала новые).
    private fun sortList(l: List<Entry>): List<Entry> = l.sortedWith(Comparator { a, b ->
        if (a.dir != b.dir) {
            if (a.dir) -1 else 1
        } else when (sort) {
            1 -> b.size.compareTo(a.size)
            2 -> b.mtime.compareTo(a.mtime)
            else -> a.name.compareTo(b.name, true)
        }
    })

    // ------------------------------------------------------------------ отрисовка

    private fun render() {
        val browsing = fs != null
        home.visibility = if (browsing) View.GONE else View.VISIBLE
        list.visibility = if (browsing) View.VISIBLE else View.GONE
        infoBox.visibility = if (browsing) View.VISIBLE else View.GONE
        tools.visibility = if (browsing) View.VISIBLE else View.GONE
        // в накопителе или папке шапка скрыта: остаются только путь и объём (в режиме выбора файла шапка нужна)
        val hideHead = browsing && !pick
        head.visibility = if (hideHead) View.GONE else View.VISIBLE
        headDiv.visibility = if (hideHead) View.GONE else View.VISIBLE

        if (!browsing) {
            statusTv.text = ""
            msgTv.visibility = View.GONE
            buildHome()
            return
        }

        val status = when {
            loading -> "LOADING..."
            sel.isNotEmpty() -> "SEL ${sel.size}"
            else -> "${entries.size} OBJ"
        }
        statusTv.text = status
        pathTv.text = "${fs?.title} > ${cwd.ifEmpty { "..." }}"

        // статус живёт в строке объёма, потому что шапка скрыта
        val s = space
        if (s != null && s.total > 0) {
            val used = s.total - s.free
            spaceBar.frac = used.toFloat() / s.total
            spaceTv.text = "FREE ${fmtSize(s.free)} / ${fmtSize(s.total)}  |  ${(used * 100 / s.total)}% USED  |  $status"
        } else {
            spaceBar.frac = 0f
            spaceTv.text = "FREE: N/A  |  $status"
        }

        val e = error
        when {
            e != null -> { msgTv.text = "! $e"; msgTv.setTextColor(C.RED); msgTv.visibility = View.VISIBLE }
            !loading && entries.isEmpty() && cwd.isNotEmpty() -> {
                msgTv.text = "[ EMPTY ]"; msgTv.setTextColor(C.DIM); msgTv.visibility = View.VISIBLE
            }
            else -> msgTv.visibility = View.GONE
        }

        fileAdapter.notifyDataSetChanged()
        buildTools()
    }

    private fun buildTools() {
        tools.removeAllViews()
        fun row(): LinearLayout {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            tools.addView(r)
            return r
        }
        fun add(r: LinearLayout, t: String, c: Int = C.CYAN, a: () -> Unit) {
            r.addView(
                shockButton(this, t, c, a),
                lp(0, WRAP, 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
            )
        }
        fun sortBtn(r: LinearLayout) = add(r, "SORT:" + arrayOf("NAME", "SIZE", "DATE")[sort]) {
            sort = (sort + 1) % 3
            userSort = sort
            entries = sortList(entries)
            render()
        }

        if (pick) {
            val r = row()
            add(r, "CANCEL", C.AMBER) {
                setResult(RESULT_CANCELED)
                finish()
            }
            if (pickMulti) {
                if (sel.isNotEmpty()) add(r, "DONE ${sel.size}", C.GREEN) { finishPick(selected()) }
                add(r, "ALL") { sel.addAll(entries.filter { !it.dir }.map { it.path }); render() }
                if (sel.isNotEmpty()) add(r, "X", C.AMBER) { sel.clear(); render() }
            }
            sortBtn(r)
            add(r, "HOME") { toHome() }
            return
        }

        val arch = fs is ZipFs // открытый архив
        val ro = arch || fs is OpticalFs // только для чтения
        val cat = fs is CategoryFs // в категориях нельзя создавать, вставлять и сжимать: вид отфильтрован
        val trash = fs is TrashFs
        val virt = cat || trash

        if (sel.isNotEmpty()) {
            val one = selected().singleOrNull()
            val r1 = row()
            add(r1, "COPY") { buffer(false) }
            if (ro) {
                if (arch) add(r1, "EXTRACT", C.GREEN) { extractArchive() }
            } else if (trash) {
                add(r1, "RESTORE", C.GREEN) { trashRestore() }
                add(r1, "DEL", C.RED) { confirmDelete() }
            } else {
                add(r1, "CUT") { buffer(true) }
                if (sel.size == 1) add(r1, "REN") { renameDialog() }
                add(r1, "DEL", C.RED) { confirmDelete() }
            }
            val r2 = row()
            add(r2, "SHARE") { shareSel() }
            // «открыть с помощью…»: всегда показывает выбор приложения
            if (one != null && !one.dir) add(r2, "OPEN…") { openFile(one, true) }
            add(r2, "INFO") { propsDialog() }
            add(r2, "ALL") { sel.addAll(entries.map { it.path }); render() }
            add(r2, "X", C.AMBER) { sel.clear(); render() }

            // третий ряд: сжатие, архивы, плеер
            val extra = ArrayList<Triple<String, Int, () -> Unit>>()
            if (!ro && !virt) extra.add(Triple("ZIP", C.CYAN, { zipDialog() }))
            if (!ro && one != null && !one.dir && isArchive(one.name)) {
                extra.add(Triple("UNZIP", C.GREEN, { unzipHere(one) }))
                extra.add(Triple("BROWSE", C.CYAN, { openArchive(one) }))
            }
            if (selected().any { !it.dir && Cat.AUDIO.has(it.name) }) {
                extra.add(Triple("PLAY", C.AMBER, { playSelected() }))
            }
            if (extra.isNotEmpty()) {
                val r3 = row()
                for ((t, c, a) in extra) add(r3, t, c, a)
            }
        } else {
            val r = row()
            if (arch) add(r, "EXTRACT ALL", C.GREEN) { extractArchive() }
            if (trash) add(r, "EMPTY", C.RED) { trashEmpty() }
            if (!virt && !ro) add(r, "NEW") { newDialog() }
            if (!virt && !ro && Clip.items.isNotEmpty()) {
                add(r, (if (Clip.cut) "MOVE " else "PASTE ") + Clip.items.size, C.AMBER) { paste() }
            }
            if (cat && cwd == "/") add(r, "REFRESH", C.AMBER) { Scan.invalidate(); load("/") }
            sortBtn(r)
            add(r, "HOME") { toHome() }
        }
    }

    // ------------------------------------------------------------------ список

    private fun hasUp() = canUp()

    private fun onRowClick(pos: Int) {
        val up = hasUp()
        if (up && pos == 0) {
            goUp()
            return
        }
        val e = entries.getOrNull(pos - (if (up) 1 else 0)) ?: return
        if (pick) {
            when {
                e.dir -> load(e.path)
                pickMulti -> toggle(e)
                else -> finishPick(listOf(e))
            }
            return
        }
        when {
            sel.isNotEmpty() -> toggle(e)
            e.dir -> load(e.path)
            else -> openFile(e)
        }
    }

    private fun onRowLong(pos: Int) {
        val up = hasUp()
        if (up && pos == 0) return
        val e = entries.getOrNull(pos - (if (up) 1 else 0)) ?: return
        if (pick) {
            if (pickMulti && !e.dir) toggle(e)
            return
        }
        if (fs is CategoryFs && cwd == "/") return // папки в списке категории нельзя выделять и удалять
        toggle(e)
    }

    private fun toggle(e: Entry) {
        if (!sel.add(e.path)) sel.remove(e.path)
        render()
    }

    private fun selected(): List<Entry> = entries.filter { it.path in sel }

    private fun kind(e: Entry): Pair<String, Int> {
        if (e.dir) return "DIR" to C.AMBER
        val x = e.name.substringAfterLast('.', "").lowercase()
        return when (x) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "svg" -> "IMG" to C.CYAN
            "mp4", "mkv", "avi", "mov", "webm", "3gp", "ts" -> "VID" to C.CYAN
            "mp3", "flac", "ogg", "wav", "m4a", "aac", "opus" -> "AUD" to C.CYAN
            "zip", "rar", "7z", "tar", "gz", "xz", "bz2" -> "ARC" to C.RED
            "apk", "xapk", "apks" -> "APK" to C.GREEN
            "iso", "bin", "cue", "img" -> "ISO" to C.AMBER
            "txt", "md", "log", "json", "xml", "csv", "pdf", "doc", "docx", "xls", "xlsx", "ini", "cfg" -> "DOC" to C.TEXT
            "" -> "FIL" to C.DIM
            else -> x.take(3).uppercase() to C.DIM
        }
    }

    private inner class RowV(c: Context) : LinearLayout(c) {
        val badge = TextView(c)
        val name = TextView(c)
        val sub = TextView(c)
        val thumb = ImageView(c)

        fun showThumb(b: android.graphics.Bitmap?) {
            thumb.visibility = if (b != null) View.VISIBLE else View.GONE
            badge.visibility = if (b != null) View.GONE else View.VISIBLE
            if (b != null) thumb.setImageBitmap(b)
        }

        init {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minimumHeight = dp(54)
            badge.mono(11f, C.CYAN, true)
            badge.gravity = Gravity.CENTER
            // слот 46x40: бейдж типа файла или миниатюра изображения
            thumb.scaleType = ImageView.ScaleType.CENTER_CROP
            thumb.background = box(c, Color.TRANSPARENT, C.LINE)
            thumb.setPadding(dp(1), dp(1), dp(1), dp(1))
            thumb.visibility = View.GONE
            val slot = FrameLayout(c)
            slot.addView(badge, FrameLayout.LayoutParams(MATCH, dp(30), Gravity.CENTER))
            slot.addView(thumb, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(slot, LinearLayout.LayoutParams(dp(46), dp(40)))
            val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
            name.mono(14f, C.TEXT)
            name.maxLines = 1
            name.ellipsize = TextUtils.TruncateAt.MIDDLE
            sub.mono(10.5f, C.DIM)
            sub.maxLines = 1
            col.addView(name)
            col.addView(sub)
            addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
        }
    }

    private inner class FileAdapter : BaseAdapter() {
        override fun getCount(): Int = if (fs == null) 0 else entries.size + (if (hasUp()) 1 else 0)
        override fun getItem(position: Int): Any = position
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(pos: Int, v: View?, parent: ViewGroup?): View {
            val r = (v as? RowV) ?: RowV(this@MainActivity)
            val up = hasUp()
            if (up && pos == 0) {
                r.badge.text = ".."
                r.badge.setTextColor(C.AMBER)
                r.badge.background = box(this@MainActivity, Color.TRANSPARENT, alpha(C.AMBER, 150))
                r.name.text = "[ UP ]"
                r.name.setTextColor(C.AMBER)
                r.sub.text = if (fs is CategoryFs) "FOLDERS" else parentOf(cwd)
                r.setBackgroundColor(Color.TRANSPARENT)
                r.thumb.tag = null
                r.showThumb(null)
                return r
            }
            val e = entries[pos - (if (up) 1 else 0)]
            val (tg, col) = kind(e)
            val on = e.path in sel
            r.badge.text = tg
            r.badge.setTextColor(col)
            r.badge.background = box(this@MainActivity, Color.TRANSPARENT, alpha(col, 150))
            r.name.text = e.name
            r.name.setTextColor(if (on) C.CYAN else C.TEXT)
            r.sub.text = when {
                e.info.isNotEmpty() -> "${e.info}   ${fmtDate(e.mtime)}"
                e.dir -> fmtDate(e.mtime)
                else -> "${fmtSize(e.size)}   ${fmtDate(e.mtime)}"
            }
            r.setBackgroundColor(if (on) C.SEL else Color.TRANSPARENT)

            // миниатюра: только локальные изображения и только если включено в CFG
            r.thumb.tag = null
            r.showThumb(null)
            if (!e.dir && Prefs.thumbs && fs?.local == true && isImage(e.name)) {
                val cached = Thumbs.peek(e)
                r.thumb.tag = e.path
                if (cached != null) {
                    r.showThumb(cached)
                } else {
                    Thumbs.load(e, { r.thumb.tag == e.path }) { b ->
                        if (r.thumb.tag == e.path) r.showThumb(b)
                    }
                }
            }
            return r
        }
    }

    // ------------------------------------------------------------------ операции

    private fun runOp(title: String, work: (Progress) -> Unit, after: (Boolean) -> Unit = {}) {
        val pg = Progress()
        val body = tv("", 12f, C.TEXT)
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(wrap(body))
            .setCancelable(false)
            .setNegativeButton("ABORT", null)
            .create()
        dlg.show()
        dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { pg.cancel = true }
        val tick = object : Runnable {
            override fun run() {
                body.text = "${pg.line}\n${fmtSize(pg.bytes)}  |  ${pg.files} FILES"
                ui.postDelayed(this, 200)
            }
        }
        ui.post(tick)
        Ops.exec.execute {
            var err: String? = null
            try {
                work(pg)
            } catch (x: Cancelled) {
                err = "ABORTED"
            } catch (x: Exception) {
                err = msg(x)
            }
            ui.post {
                ui.removeCallbacks(tick)
                dlg.dismiss()
                Scan.invalidate() // файлы изменились: списки категорий надо построить заново
                if (err != null) alert(title, err)
                after(err == null)
            }
        }
    }

    private fun buffer(cut: Boolean) {
        val f = fs ?: return
        val items = selected()
        Clip.set(f, items, cut)
        sel.clear()
        render()
        toast("${items.size} OBJ IN BUFFER")
    }

    private fun paste() {
        val f = fs ?: return
        val src = Clip.fs ?: return
        if (cwd.isEmpty()) return
        val items = Clip.items
        val cut = Clip.cut
        val dir = cwd
        runOp(if (cut) "MOVE" else "COPY", { pg -> Ops.copy(src, items, f, dir, cut, pg) }) { ok ->
            if (ok && (cut || src is ZipFs)) Clip.clear()
            if (src is ZipFs) dropZip(src)
            load(dir)
        }
    }

    private fun confirmDelete() {
        val dir = cwd
        val f = fs ?: return
        if (f is TrashFs) {
            trashPurge(selected())
            return
        }
        deleteDialog(selected()) { ok -> if (ok) load(dir) }
    }

    /**
     * Удаление: по умолчанию в корзину, флажок включает безвозвратное удаление.
     * На сетевых накопителях корзины нет, удаляется сразу.
     */
    private fun deleteDialog(items: List<Entry>, after: (Boolean) -> Unit) {
        val f = fs ?: return
        if (items.isEmpty()) return
        val canTrash = f.local && f !is TrashFs && items.all { Trash.rootOf(it.path) != null }
        val msg = TextView(this).apply { mono(12f, C.TEXT) }
        val perm = CheckBox(this).apply {
            text = "DELETE PERMANENTLY"
            mono(12f, C.RED, true)
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(msg)
        fun upd() {
            msg.text = if (!canTrash) {
                "DELETE ${items.size} OBJECT(S) FROM ${f.title}?\nNO TRASH HERE: THIS CANNOT BE UNDONE."
            } else if (perm.isChecked) {
                "DELETE ${items.size} OBJECT(S) PERMANENTLY?\nTHIS CANNOT BE UNDONE."
            } else {
                "MOVE ${items.size} OBJECT(S) TO TRASH?"
            }
        }
        if (canTrash) {
            box.addView(perm, lp(MATCH, WRAP).apply { topMargin = dp(10) })
            perm.setOnCheckedChangeListener { _, _ -> upd() }
        }
        upd()
        AlertDialog.Builder(this)
            .setTitle("DELETE")
            .setView(wrap(box))
            .setPositiveButton("OK") { _, _ ->
                val toTrash = canTrash && !perm.isChecked
                runOp(if (toTrash) "TRASH" else "PURGE", { pg ->
                    for (e in items) {
                        if (toTrash) {
                            pg.line = e.name
                            Trash.move(e.path)
                            pg.files++
                        } else {
                            Ops.deleteTree(f, e, pg)
                        }
                    }
                }) { ok -> after(ok) }
            }
            .setNegativeButton("CANCEL") { _, _ -> after(false) }
            .setOnCancelListener { after(false) }
            .show()
    }

    // ------------------------------------------------------------------ корзина

    private fun trashPurge(items: List<Entry>) {
        val f = fs ?: return
        if (items.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("PURGE")
            .setMessage("DELETE ${items.size} OBJECT(S) PERMANENTLY?\nTHIS CANNOT BE UNDONE.")
            .setPositiveButton("PURGE") { _, _ ->
                val dir = cwd
                runOp("PURGE", { pg ->
                    for (e in items) {
                        if (Trash.canRestore(e.path)) {
                            pg.line = e.name
                            Trash.purge(e.path)
                            pg.files++
                        } else {
                            Ops.deleteTree(f, e, pg)
                        }
                    }
                }) { load(dir) }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun trashRestore() {
        val items = selected().filter { Trash.canRestore(it.path) }
        if (items.isEmpty()) {
            toast("SELECT TOP-LEVEL ITEMS TO RESTORE")
            return
        }
        val dir = cwd
        runOp("RESTORE", { pg ->
            for (e in items) {
                pg.line = e.name
                Trash.restore(e.path)
                pg.files++
            }
        }) { ok ->
            if (ok) toast("RESTORED ${items.size}")
            load(dir)
        }
    }

    private fun trashEmpty() {
        AlertDialog.Builder(this)
            .setTitle("EMPTY TRASH")
            .setMessage("DELETE EVERYTHING IN TRASH PERMANENTLY?")
            .setPositiveButton("EMPTY") { _, _ ->
                runOp("EMPTY", { _ -> Trash.empty() }) { load("/") }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun renameDialog() {
        val f = fs ?: return
        val e = selected().firstOrNull() ?: return
        val dir = cwd
        val et = field("NAME", e.name)
        AlertDialog.Builder(this)
            .setTitle("RENAME")
            .setView(wrap(et))
            .setPositiveButton("OK") { _, _ ->
                val n = et.text.toString().trim()
                if (n.isEmpty() || n.contains('/')) {
                    toast("BAD NAME")
                } else if (n != e.name) {
                    runOp("RENAME", { f.rename(e.path, join(parentOf(e.path), n)) }) { load(dir) }
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun newDialog() {
        val f = fs ?: return
        if (cwd.isEmpty()) return
        val dir = cwd
        val et = field("NAME", "")
        AlertDialog.Builder(this)
            .setTitle("CREATE")
            .setView(wrap(et))
            .setPositiveButton("FOLDER") { _, _ ->
                val n = et.text.toString().trim()
                if (n.isEmpty() || n.contains('/')) toast("BAD NAME")
                else runOp("MKDIR", { f.mkdir(join(dir, n)) }) { load(dir) }
            }
            .setNeutralButton("FILE") { _, _ ->
                val n = et.text.toString().trim()
                if (n.isEmpty() || n.contains('/')) toast("BAD NAME")
                else runOp("TOUCH", { f.output(join(dir, n), 0).close() }) { load(dir) }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    // ------------------------------------------------------------------ открытие файлов

    // ------------------------------------------------------------------ аудиоплеер

    private fun startPlayback(tracks: List<Player.Track>, i: Int) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        Player.play(this, tracks, i)
    }

    /** Нажатие на аудиофайл: играет вся папка, начиная с него. */
    private fun playAudio(e: Entry) {
        val f = fs ?: return
        val list = entries.filter { !it.dir && Cat.AUDIO.has(it.name) }
        val i = list.indexOfFirst { it.path == e.path }
        if (i < 0) return
        startPlayback(list.map { Player.Track(f, it) }, i)
    }

    private fun playSelected() {
        val f = fs ?: return
        val l = selected().filter { !it.dir && Cat.AUDIO.has(it.name) }
        if (l.isEmpty()) return
        sel.clear()
        render()
        startPlayback(l.map { Player.Track(f, it) }, 0)
    }

    // ------------------------------------------------------------------ видеоплеер

    private fun openVideo(e: Entry) {
        val f = fs ?: return
        if (videoScr != null) return
        if (f.local) {
            showVideo(e, File(e.path))
            return
        }
        var out: File? = null
        runOp("FETCH ${e.name}", { pg ->
            val d = File(File(cacheDir, "vid"), Integer.toHexString(e.path.hashCode())).apply { mkdirs() }
            val o = File(d, e.name)
            pg.line = e.name
            try {
                f.input(e.path).use { i -> FileOutputStream(o).use { w -> Ops.pump(i, w, pg) } }
            } catch (x: Throwable) {
                o.delete()
                throw x
            }
            out = o
        }) { ok ->
            val o = out
            if (ok && o != null) {
                showVideo(e, o)
            } else {
                videoLandscape = false
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    /** Уход с экрана видео: к соседнему файлу ленты (next) или совсем (null). Ориентация сохраняется между видео. */
    private fun leaveVideo(next: Entry?) {
        val s = videoScr
        val keep = next != null && !isImage(next.name)
        videoLandscape = keep && s?.landscape == true
        s?.close(keep)
        if (next != null) {
            if (isImage(next.name)) openViewer(next) else openVideo(next)
        }
    }

    private fun showVideo(e: Entry, file: File) {
        if (videoScr != null) return
        val list = mediaList()
        val i = list.indexOfFirst { it.path == e.path }
        val land = videoLandscape
        videoLandscape = false
        val v = VideoScreen(
            this, file, e.name, i > 0, i >= 0 && i < list.size - 1, land,
            { d -> leaveVideo(list.getOrNull(i + d)) },
            {
                deleteDialog(listOf(e)) { ok ->
                    if (ok) {
                        entries = entries.filter { it.path != e.path }
                        load(cwd)
                        val rest = list.filter { it.path != e.path }
                        leaveVideo(rest.getOrNull(i) ?: rest.getOrNull(i - 1))
                    }
                }
            },
            {
                toast("CANNOT PLAY HERE, OPENING EXTERNALLY")
                launch(file, true)
            },
            {
                videoScr?.let { frame.removeView(it) }
                videoScr = null
            }
        )
        videoScr = v
        frame.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun openPlayer() {
        if (screen != null || Player.state == 0) return
        val s = PlayerScreen(this) {
            screen?.let { frame.removeView(it) }
            screen = null
        }
        screen = s
        frame.addView(s, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    // ------------------------------------------------------------------ архивы и сжатие

    /** Локальный файл для работы с архивом: свой путь или копия в кэше (для сетевых); second — временная ли она. */
    private fun localCopy(f: Fs, e: Entry, pg: Progress): Pair<File, Boolean> {
        if (f.local) return Pair(File(e.path), false)
        val dir = File(File(cacheDir, "arc"), Integer.toHexString(e.path.hashCode())).apply { mkdirs() }
        val out = File(dir, e.name)
        pg.line = e.name
        try {
            f.input(e.path).use { i -> FileOutputStream(out).use { o -> Ops.pump(i, o, pg) } }
        } catch (x: Throwable) {
            out.delete()
            throw x
        }
        return Pair(out, true)
    }

    private fun openArchive(e: Entry) {
        val f = fs ?: return
        var z: ZipFs? = null
        runOp("OPEN ${e.name}", { pg ->
            val (file, temp) = localCopy(f, e, pg)
            z = try {
                ZipFs(file, e.name, temp)
            } catch (x: Throwable) {
                if (temp) file.delete()
                throw x
            }
        }) { ok ->
            val zz = z
            if (ok && zz != null) enterArchive(zz)
        }
    }

    private fun enterArchive(z: ZipFs) {
        val f = fs ?: return
        archiveBack = Back(f, cwd, rootPath, sort)
        openBrowser(z)
    }

    private fun leaveArchive() {
        val b = archiveBack ?: return
        val z = fs as? ZipFs
        archiveBack = null
        fs = b.fs
        rootPath = b.root
        sort = b.sort
        sel.clear()
        space = null
        if (z != null) dropZip(z)
        load(b.cwd)
    }

    /** Закрывает архив, если он больше никому не нужен (просмотру, плееру, буферу обмена). */
    private fun dropZip(z: ZipFs) {
        if (fs === z || Clip.fs === z || Player.queue.any { it.fs === z }) return
        Ops.exec.execute { z.close() }
    }

    /** Из открытого архива: выделенное или всё содержимое — в папку рядом с архивом, названную по нему. */
    private fun extractArchive() {
        val z = fs as? ZipFs ?: return
        val b = archiveBack ?: return
        val items = if (sel.isNotEmpty()) selected() else z.list("/")
        val dstFs = b.fs
        val dstDir = join(b.cwd, z.title.substringBeforeLast('.', z.title))
        runOp("EXTRACT", { pg ->
            try { dstFs.mkdir(dstDir) } catch (x: Exception) { }
            Ops.copy(z, items, dstFs, dstDir, false, pg)
        }) { ok ->
            if (ok) toast("EXTRACTED TO $dstDir")
        }
    }

    /** Распаковать архив целиком в папку рядом с ним, не открывая его. */
    private fun unzipHere(e: Entry) {
        val f = fs ?: return
        val dir = cwd
        runOp("UNZIP ${e.name}", { pg ->
            val (file, temp) = localCopy(f, e, pg)
            val z = try {
                ZipFs(file, e.name, temp)
            } catch (x: Throwable) {
                if (temp) file.delete()
                throw x
            }
            try {
                val dst = join(dir, e.name.substringBeforeLast('.', e.name))
                try { f.mkdir(dst) } catch (x: Exception) { }
                Ops.copy(z, z.list("/"), f, dst, false, pg)
            } finally {
                z.close()
            }
        }) { load(dir) }
    }

    private fun zipDialog() {
        val f = fs ?: return
        val items = selected()
        if (items.isEmpty()) return
        val dir = cwd
        val first = items[0]
        val base = if (items.size == 1) {
            if (first.dir) first.name else first.name.substringBeforeLast('.', first.name)
        } else {
            "archive"
        }
        val et = field("NAME", "$base.zip")
        AlertDialog.Builder(this)
            .setTitle("COMPRESS TO ZIP")
            .setView(wrap(et))
            .setPositiveButton("OK") { _, _ ->
                var n = et.text.toString().trim()
                if (n.isEmpty() || n.contains('/')) {
                    toast("BAD NAME")
                } else {
                    if (!n.lowercase().endsWith(".zip")) n += ".zip"
                    val taken = entries.map { it.name }.toSet()
                    var name = n
                    var k = 1
                    while (name in taken) {
                        name = n.substringBeforeLast('.') + " ($k).zip"
                        k++
                    }
                    val target = join(dir, name)
                    runOp("ZIP", { pg ->
                        val dst = if (f.local) f else f.dup()
                        try {
                            Pack.zip(f, items, dst, target, pg)
                        } finally {
                            if (dst !== f) dst.close()
                        }
                    }) { sel.clear(); load(dir) }
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    /** Лента для листания: изображения и (если включён видеоплеер) видео текущей папки. */
    private fun mediaList(): List<Entry> =
        entries.filter { !it.dir && (isImage(it.name) || (Prefs.video && Cat.VIDEO.has(it.name))) }

    private fun openViewer(e: Entry) {
        val f = fs ?: return
        val imgs = mediaList()
        val i = imgs.indexOfFirst { it.path == e.path }
        if (i < 0) return
        val v = ImageViewer(
            this, f, imgs, i,
            { vid ->
                viewer?.close()
                openVideo(vid)
            },
            { en, done ->
                deleteDialog(listOf(en)) { ok ->
                    if (ok) {
                        entries = entries.filter { it.path != en.path }
                        load(cwd)
                        done()
                    }
                }
            },
            {
                viewer?.let { frame.removeView(it) }
                viewer = null
            }
        )
        viewer = v
        frame.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    /** ask = true: всегда показать выбор приложения («Открыть с помощью»). */
    private fun openFile(e: Entry, ask: Boolean = false) {
        val f = fs ?: return
        if (!ask && Prefs.player && Cat.AUDIO.has(e.name)) {
            playAudio(e)
            return
        }
        if (!ask && Prefs.video && Cat.VIDEO.has(e.name)) {
            openVideo(e)
            return
        }
        if (!ask && f !is ZipFs && opensAsArchive(e.name)) {
            openArchive(e)
            return
        }
        if (!ask && isImage(e.name)) {
            openViewer(e)
            return
        }
        if (f.local) {
            launch(File(e.path), ask)
            return
        }
        val dir = File(cacheDir, "open").apply { mkdirs() }
        val out = File(dir, e.name)
        runOp("FETCH ${e.name}", { pg ->
            pg.line = e.name
            f.input(e.path).use { i -> FileOutputStream(out).use { o -> Ops.pump(i, o, pg) } }
        }) { ok -> if (ok) launch(out, ask) else out.delete() }
    }

    /** По умолчанию файл открывается приложением по умолчанию; chooser — если ask или включено в CFG. */
    private fun launch(file: File, ask: Boolean = false) {
        val uri = try {
            FileProvider.getUriForFile(this, "$packageName.fp", file)
        } catch (x: Exception) {
            toast("CANNOT OPEN THIS FILE")
            return
        }
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mimeOf(file.name) ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(if (ask || Prefs.askOpen) Intent.createChooser(i, "OPEN WITH") else i)
        } catch (x: Exception) {
            toast("NO HANDLER FOR THIS FILE")
        }
    }

    // ------------------------------------------------------------------ MIME, выбор и «поделиться»

    private fun mimeOf(name: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

    // Подходит ли файл под тип, запрошенный другим приложением (например, любые изображения или video/mp4).
    // Внимание: в блочных комментариях Kotlin нельзя писать слэш со звёздочкой, он открывает вложенный комментарий.
    private fun mimeOk(name: String): Boolean {
        if (pickMimes.isEmpty()) return true
        val m = mimeOf(name)
        for (p in pickMimes) {
            if (p == "*/*" || p == "*") return true
            if (m == null) continue
            if (p.endsWith("/*")) {
                if (m.startsWith(p.dropLast(1))) return true
            } else if (p.equals(m, true)) {
                return true
            }
        }
        return false
    }

    /** Локальные файлы — как есть; сетевые сначала скачиваются в кэш (имя файла сохраняется). */
    private fun materialize(f: Fs, items: List<Entry>, sub: String, pg: Progress): List<File> {
        val out = ArrayList<File>()
        for (e in items) {
            if (e.dir) continue
            if (f.local) {
                out.add(File(e.path))
                continue
            }
            val dir = File(File(cacheDir, sub), Integer.toHexString(e.path.hashCode())).apply { mkdirs() }
            val t = File(dir, e.name)
            pg.line = e.name
            try {
                f.input(e.path).use { i -> FileOutputStream(t).use { o -> Ops.pump(i, o, pg) } }
            } catch (x: Throwable) {
                t.delete()
                throw x
            }
            out.add(t)
        }
        return out
    }

    /** Чистит кэш выбранных/отправленных файлов старше часа (их может ещё читать другое приложение). */
    private fun sweep() {
        val cut = System.currentTimeMillis() - 3600_000L
        for (n in arrayOf("share", "pick", "arc", "vid")) {
            File(cacheDir, n).listFiles()?.forEach { if (it.lastModified() < cut) it.deleteRecursively() }
        }
    }

    private fun finishPick(items: List<Entry>) {
        val f = fs ?: return
        if (items.isEmpty()) return
        if (f.local) {
            deliverPick(items.filter { !it.dir }.map { File(it.path) })
            return
        }
        val files = ArrayList<File>()
        runOp("PREPARE", { pg -> files.addAll(materialize(f, items, "pick", pg)) }) { ok ->
            if (ok) deliverPick(files)
        }
    }

    private fun deliverPick(files: List<File>) {
        if (files.isEmpty()) return
        val uris = try {
            files.map { FileProvider.getUriForFile(this, "$packageName.fp", it) }
        } catch (x: Exception) {
            toast("CANNOT SHARE THIS FILE")
            return
        }
        val cd = ClipData.newRawUri(files[0].name, uris[0])
        for (k in 1 until uris.size) cd.addItem(ClipData.Item(uris[k]))
        val r = Intent()
            .setData(uris[0])
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        r.clipData = cd
        setResult(RESULT_OK, r)
        finish()
    }

    private fun shareSel() {
        val f = fs ?: return
        val all = selected()
        val items = all.filter { !it.dir }
        if (items.size < all.size) toast("FOLDERS CANNOT BE SHARED, SKIPPED")
        if (items.isEmpty()) return
        if (f.local) {
            sendFiles(items.map { File(it.path) })
            return
        }
        val files = ArrayList<File>()
        runOp("PREPARE", { pg -> files.addAll(materialize(f, items, "share", pg)) }) { ok ->
            if (ok) sendFiles(files)
        }
    }

    private fun sendFiles(files: List<File>) {
        if (files.isEmpty()) return
        val uris = ArrayList<Uri>()
        try {
            for (fl in files) uris.add(FileProvider.getUriForFile(this, "$packageName.fp", fl))
        } catch (x: Exception) {
            toast("CANNOT SHARE THIS FILE")
            return
        }
        val mimes = files.map { mimeOf(it.name) ?: "*/*" }
        val type = when {
            mimes.distinct().size == 1 -> mimes[0]
            mimes.map { it.substringBefore('/') }.distinct().size == 1 -> mimes[0].substringBefore('/') + "/*"
            else -> "*/*"
        }
        val i = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        i.type = type
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val cd = ClipData.newRawUri("", uris[0])
        for (k in 1 until uris.size) cd.addItem(ClipData.Item(uris[k]))
        i.clipData = cd
        try {
            startActivity(Intent.createChooser(i, "SHARE"))
        } catch (x: Exception) {
            toast("NO APP TO SHARE WITH")
        }
    }

    // ------------------------------------------------------------------ свойства

    private fun walk(f: Fs, e: Entry, st: Stat, top: Boolean) {
        if (st.cancel) return
        if (e.dir) {
            if (!top) st.dirs++
            try {
                for (c in f.list(e.path)) walk(f, c, st, false)
            } catch (x: Exception) {
                st.errs++
            }
        } else {
            st.files++
            st.bytes += e.size
        }
    }

    private fun propsDialog() {
        val f = fs ?: return
        val items = selected()
        if (items.isEmpty()) return
        val one = items.size == 1
        val st = Stat()
        val body = tv("", 12f, C.TEXT)

        fun line(k: String, v: String) = k.padEnd(11) + v + "\n"
        fun text(): String {
            val sb = StringBuilder()
            if (one) {
                val e = items[0]
                sb.append(line("NAME", e.name))
                sb.append(line("PATH", e.path))
                sb.append(line("SOURCE", f.title))
                sb.append(line("TYPE", if (e.dir) "FOLDER" else "FILE " + (mimeOf(e.name) ?: "")))
                if (!e.dir && st.dim.isNotEmpty()) sb.append(line("IMAGE", st.dim))
                sb.append(line("MODIFIED", fmtDate(e.mtime).ifEmpty { "--" }))
                if (f.local) {
                    val fl = File(e.path)
                    sb.append(line("ACCESS", (if (fl.canRead()) "R" else "-") + (if (fl.canWrite()) "W" else "-")))
                }
            } else {
                sb.append(line("ITEMS", "${items.size} SELECTED"))
                sb.append(line("SOURCE", f.title))
                sb.append(line("FOLDER", cwd))
            }
            val b = st.bytes
            sb.append(line("SIZE", fmtSize(b) + (if (b >= 1024) " ($b B)" else "") + (if (!st.done) "  ..." else "")))
            if (items.any { it.dir }) sb.append(line("CONTAINS", "${st.files} FILES, ${st.dirs} FOLDERS"))
            if (st.errs > 0) sb.append(line("UNREADABLE", "${st.errs} FOLDERS"))
            return sb.toString().trimEnd()
        }

        val tick = object : Runnable {
            override fun run() {
                body.text = text()
                if (!st.done) ui.postDelayed(this, 300)
            }
        }
        AlertDialog.Builder(this)
            .setTitle("PROPERTIES")
            .setView(ScrollView(this).apply { addView(wrap(body)) })
            .setPositiveButton("CLOSE", null)
            .setOnDismissListener {
                st.cancel = true
                ui.removeCallbacks(tick)
            }
            .show()
        ui.post(tick)

        Ops.exec.execute {
            try {
                for (e in items) walk(f, e, st, true)
                if (one && f.local && isImage(items[0].name)) {
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(items[0].path, o)
                    if (o.outWidth > 0) st.dim = "${o.outWidth}x${o.outHeight}"
                }
            } catch (x: Exception) { }
            st.done = true
            ui.post { body.text = text() }
        }
    }
}
