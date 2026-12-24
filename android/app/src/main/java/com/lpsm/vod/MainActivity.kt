package com.lpsm.vod

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.Toast
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.content.pm.ActivityInfo
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import coil3.load
import coil3.request.crossfade
import com.lpsm.vod.data.CatalogApi
import com.lpsm.vod.data.DeviceApi
import com.lpsm.vod.data.LocalLibrary
import com.lpsm.vod.databinding.ActivityMainBinding
import com.lpsm.vod.model.Category
import com.lpsm.vod.model.PosterItem
import com.lpsm.vod.ui.CategoryAdapter
import com.lpsm.vod.ui.PosterAdapter
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

class MainActivity: Activity() {
    private var touchDevice = false
    private var foregroundGeneration = 0
    private lateinit var b: ActivityMainBinding
    private val pool = LifecycleExecutor(4)
    private val cats = CategoryAdapter(
        onClick = { selectCategory(it) },
        onDown = { loadCategory(it, focusGrid = true) }
    )
    private val posters = PosterAdapter(
        onClick = { openItem(it) },
        onLongClick = { handlePosterAction(it) },
        onFocus = { showHero(it) },
        onUp = { focusSelectedCategory() }
    )
    private var catalogGeneration = 0
    private var modeSeries = false
    private lateinit var api: CatalogApi
    private lateinit var library: LocalLibrary
    private var activation: DeviceApi.Activation? = null

    private var serverCategories = listOf<Category>()
    private var currentCategoryId: String? = null
    private var currentCategoryAdult = false
    private var localAdultIds = emptySet<String>()

    private val continueCategoryId = "__continue__"
    private val favoritesCategoryId = "__favorites__"

    private val pin = "0202"
    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private val updateHandler = Handler(Looper.getMainLooper())
    private val updateCheck = object : Runnable {
        override fun run() {
            if (!canLoad()) return
            UpdateManager.check(this@MainActivity)
            updateHandler.postDelayed(this, 60 * 1000L)
        }
    }
    private var heartbeatRunning = false
    private val heartbeat = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || pool.isShutdown) return
            if (!heartbeatRunning) {
                heartbeatRunning = true
                pool.execute {
                    try { DeviceApi.heartbeat(applicationContext) }
                    finally { heartbeatHandler.post { heartbeatRunning = false } }
                }
            }
            heartbeatHandler.postDelayed(this, 30000)
        }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        foregroundGeneration = (application as VodApplication).foregroundGeneration
        modeSeries = s?.getBoolean("modeSeries", false) ?: false
        currentCategoryId = s?.getString("categoryId")
        touchDevice = DeviceUi.isTouchDevice(this)
        if (!touchDevice) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        b = if (touchDevice) {
            ActivityMainBinding.bind(layoutInflater.inflate(R.layout.activity_main_mobile, null))
        } else {
            ActivityMainBinding.inflate(layoutInflater)
        }
        setContentView(b.root)
        api = CatalogApi(this)
        library = LocalLibrary(this)
        activation = DeviceApi.fastCachedActivation(this)

        b.categories.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        b.categories.adapter = cats

        // Grade estilo catálogo de streaming: várias capas visíveis ao mesmo tempo.
        val widthDp = resources.configuration.screenWidthDp
        val columns = when {
            touchDevice -> (widthDp / 120).coerceIn(2, 6)
            widthDp >= 1200 -> 8
            widthDp >= 1000 -> 7
            widthDp >= 800 -> 6
            widthDp >= 600 -> 5
            else -> 3
        }

        posters.setSpanCount(columns)
        b.grid.layoutManager = GridLayoutManager(this, columns)
        b.grid.adapter = posters
        b.grid.setHasFixedSize(true)
        b.grid.setItemViewCacheSize(if (touchDevice) columns else columns * 3)

        b.moviesTab.setOnClickListener { switchMode(false) }
        b.seriesTab.setOnClickListener { switchMode(true) }
        b.searchBtn.setOnClickListener { openSearch() }
        b.accountBtn.setOnClickListener { showAccount() }
        b.settingsBtn.text = "AJUSTES"
        b.settingsBtn.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Ajustes")
                .setItems(arrayOf("Ajustar tela", "Ativação do aparelho")) { _, option ->
                    if (option == 0) ScreenAdjustment.show(this)
                    else startActivityForResult(Intent(this, SetupActivity::class.java), 9)
                }
                .setNegativeButton("VOLTAR", null)
                .show()
        }

        // Só atravessa entre as áreas no PRIMEIRO toque.
        // Quando o usuário segura a seta, os eventos repetidos ficam na área atual
        // e não fazem o foco "pular" para outro lugar.
        val downToCategories = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            ) {
                if (event.repeatCount == 0) focusSelectedCategory()
                true
            } else {
                false
            }
        }
        b.moviesTab.setOnKeyListener(downToCategories)
        b.seriesTab.setOnKeyListener(downToCategories)
        b.searchBtn.setOnKeyListener(downToCategories)
        b.accountBtn.setOnKeyListener(downToCategories)
        b.settingsBtn.setOnKeyListener(downToCategories)

        b.grid.itemAnimator = null
        b.grid.preserveFocusAfterLayout = true
        b.categories.itemAnimator = null
        b.categories.preserveFocusAfterLayout = true

        if (touchDevice) {
            val header = b.root.findViewById<View>(R.id.mobileHeader)
            b.grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                    if (view.scrollState != RecyclerView.SCROLL_STATE_DRAGGING) return
                    if (dy > 8 && header.visibility == View.VISIBLE) header.visibility = View.GONE
                    if (dy < -8 && header.visibility == View.GONE) header.visibility = View.VISIBLE
                }
            })
        }

        verifyAndLoad()
        // Verifica poucos segundos após abrir e continua verificando enquanto o app estiver em uso.
        updateHandler.postDelayed(updateCheck, 1500L)
    }

    private fun openSearch() {
        val input = EditText(this).apply {
            hint = if (modeSeries) "Pesquisar séries" else "Pesquisar filmes"
            isSingleLine = true
            textSize = 18f
            setSelectAllOnFocus(true)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (modeSeries) "Pesquisar séries" else "Pesquisar filmes")
            .setView(input)
            .setPositiveButton("BUSCAR", null)
            .setNegativeButton("CANCELAR", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val query = input.text.toString().trim()
                if (query.length < 2) {
                    input.error = "Digite pelo menos 2 letras"
                    return@setOnClickListener
                }
                dialog.dismiss()
                searchCatalog(query)
            }

            input.requestFocus()
            input.postDelayed({
                try {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Exception) { }
            }, 180L)
        }

        dialog.show()
    }

    private fun searchCatalog(query: String) {
        if (!canLoad()) return
        b.listError.visibility = View.GONE
        val requestGeneration = ++catalogGeneration
        val requestSeries = modeSeries
        b.progress.visibility = View.VISIBLE
        b.sectionTitle.text = "Busca"
        b.status.text = "Pesquisando “$query”..."
        posters.submit(emptyList())
        clearHero()
        cats.clearSelection()
        currentCategoryId = null
        currentCategoryAdult = false
        localAdultIds = emptySet()

        pool.execute {
            try {
                val list = api.search(requestSeries, query).filterNot { it.adult || isAdult(it.name) }
                runIfAlive {
                    if (requestGeneration != catalogGeneration) return@runIfAlive
                    b.progress.visibility = View.GONE
                    posters.submit(list)
                    b.sectionTitle.text = "Resultados para “$query”"
                    b.status.text = "${list.size} resultado${if (list.size == 1) "" else "s"}"

                    if (list.isNotEmpty()) {
                        showHero(list.first())
                        focusFirstPoster()
                    } else {
                        b.heroTitle.text = "Nenhum resultado"
                        b.heroMeta.text = "Tente outro nome."
                        b.heroPoster.load(null)
                    }
                }
            } catch (e: Exception) {
                runIfAlive {
                    if (requestGeneration != catalogGeneration) return@runIfAlive
                    showListError(e)
                }
            }
        }
    }

    private fun focusFirstPoster() {
        if (touchDevice && b.root.isInTouchMode) return
        b.grid.scrollToPosition(0)
        b.grid.postDelayed({
            b.grid.findViewHolderForAdapterPosition(0)
                ?.itemView
                ?.requestFocus()
        }, 80L)
    }

    private fun showAccount() {
        val expiry = activation?.let {
            if (it.expiresAt.isBlank()) "Sem validade" else formatExpiry(it.expiresAt)
        } ?: "Indisponível"
        val mac = DeviceApi.deviceCode(this)
        AlertDialog.Builder(this)
            .setTitle("Conta")
            .setMessage("MAC: $mac\nValidade: $expiry")
            .setPositiveButton("Fechar", null)
            .show()
    }

    private fun formatExpiry(value: String): String {
        val timestamp = value.removeSuffix("Z") + "+0000"
        if (!value.endsWith("Z")) return value
        val pattern = if ('.' in value) "yyyy-MM-dd'T'HH:mm:ss.SSSZ" else "yyyy-MM-dd'T'HH:mm:ssZ"
        return try {
            val date = SimpleDateFormat(pattern, Locale.US).parse(timestamp) ?: return value
            SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("pt", "BR")).format(date)
        } catch (_: java.text.ParseException) {
            value
        }
    }

    private var activationGeneration = 0

    private fun resetCatalog() {
        catalogGeneration++
        serverCategories = emptyList()
        currentCategoryId = null
        currentCategoryAdult = false
        localAdultIds = emptySet()
        cats.submit(emptyList())
        posters.submit(emptyList())
        clearHero()
    }

    private fun showListError(error: Exception) {
        b.progress.visibility = View.GONE
        if (error is com.lpsm.vod.data.DeviceDenied) {
            activationGeneration++
            activation = null
            resetCatalog()
            startActivityForResult(Intent(this, SetupActivity::class.java), 9)
            return
        }
        b.status.text = ""
        val reason = when (error) {
            is com.lpsm.vod.data.CatalogError -> error.message
            is java.net.SocketTimeoutException -> "Tempo esgotado ao carregar o catálogo."
            else -> "Catálogo temporariamente indisponível."
        }
        b.listError.text = "$reason   •   Tentar novamente"
        b.listError.isFocusable = true
        b.listError.setOnClickListener { verifyAndLoad() }
        b.listError.visibility = View.VISIBLE
        if (!touchDevice && posters.itemCount == 0) b.listError.requestFocus()
    }

    private fun switchMode(series: Boolean) {
        if (modeSeries == series && (b.grid.adapter?.itemCount ?: 0) > 0) return
        resetCatalog()
        modeSeries = series
        currentCategoryId = null
        currentCategoryAdult = false
        localAdultIds = emptySet()
        updateTabs()
        loadCategories()
    }

    private fun updateTabs() {
        b.moviesTab.isSelected = !modeSeries
        b.seriesTab.isSelected = modeSeries
        b.sectionTitle.text = if (modeSeries) "Séries" else "Filmes"
    }

    private fun verifyAndLoad() {
        if (!canLoad()) return
        b.listError.visibility = View.GONE
        b.progress.visibility = View.VISIBLE

        val check = ++activationGeneration
        catalogGeneration++
        if (currentCategoryAdult) resetCatalog()
        b.status.text = "Preparando seu catálogo..."
        pool.execute {
            try {
                DeviceApi.heartbeat(this)
                val result = DeviceApi.fetchActivation(this)
                runIfAlive {
                    if (check != activationGeneration) return@runIfAlive
                    if (!result.active || result.sourceKey.isBlank() || result.sourceKey != activation?.sourceKey) resetCatalog()
                    activation = result.takeIf { it.active }
                    if (result.active) {
                        updateTabs()
                        loadCategories()
                    } else {
                        b.progress.visibility = View.GONE
                        startActivityForResult(Intent(this, SetupActivity::class.java), 9)
                    }
                }
            } catch (_: Exception) {
                runIfAlive {
                    if (check != activationGeneration) return@runIfAlive
                    if (DeviceApi.fastCachedActivation(this) == null) {
                        activation = null
                        resetCatalog()
                    }
                    showListError(java.io.IOException())
                }
            }
        }
    }

    private fun isAdult(name: String): Boolean = AdultContent.isAdultName(name)
    private fun isAdultCategory(category: Category): Boolean = category.adult || isAdult(category.name)

    private fun askPin(ok: () -> Unit) {
        if (!canLoad()) return
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Senha"
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Conteúdo adulto")
            .setView(input)
            .setPositiveButton("ENTRAR", null)
            .setNegativeButton("CANCELAR", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.toString() == pin) {
                    dialog.dismiss()
                    if (canLoad()) ok()
                } else input.error = "Senha incorreta"
            }
        }
        dialog.show()
    }

    private fun localCategories(): List<Category> =
        listOf(
            Category(continueCategoryId, "Continuar assistindo"),
            Category(favoritesCategoryId, "★ Favoritos")
        )

    private fun orderedCategories(): List<Category> {
        val normal = serverCategories.filterNot { isAdultCategory(it) }
        val adults = serverCategories.filter { isAdultCategory(it) }

        // Continuar/Favoritos primeiro; XXX/adultos sempre no final.
        return localCategories() + normal + adults
    }

    private fun refreshCategoryBar() {
        if (serverCategories.isNotEmpty()) {
            cats.submit(orderedCategories())
        }
    }

    private fun loadCategories() {
        if (!canLoad()) return
        b.listError.visibility = View.GONE
        val requestGeneration = ++catalogGeneration
        val requestSeries = modeSeries
        b.progress.visibility = View.VISIBLE
        b.status.text = if (modeSeries) "Carregando séries..." else "Carregando filmes..."
        pool.execute {
            try {
                val (list, summary) = api.categories(requestSeries)

                runIfAlive {
                    if (requestGeneration != catalogGeneration) return@runIfAlive
                    b.progress.visibility = View.GONE
                    serverCategories = list

                    val display = orderedCategories()
                    cats.submit(display)
                    b.status.text = "$summary • ${list.size} categorias"

                    // Mantém a mesma Home funcional da 1.8.0:
                    // abre primeiro uma categoria real do servidor.
                    val firstServer = display.firstOrNull {
                        it.id != continueCategoryId &&
                        it.id != favoritesCategoryId && !isAdultCategory(it)
                    }

                    val restoredCategory = display.firstOrNull { it.id == currentCategoryId }
                    if (restoredCategory != null && !isAdultCategory(restoredCategory)) {
                        cats.select(restoredCategory)
                        loadCategory(restoredCategory, focusGrid = false)
                    } else if (firstServer != null) {
                        cats.select(firstServer)
                        loadCategory(firstServer, focusGrid = false)
                    } else if (display.isNotEmpty()) {
                        cats.select(display.first())
                        loadCategory(display.first(), focusGrid = false)
                    }
                }
            } catch (e: Exception) {
                runIfAlive {
                    if (requestGeneration != catalogGeneration) return@runIfAlive
                    showListError(e)
                }
            }
        }
    }

    private fun selectCategory(c: Category) = loadCategory(c, focusGrid = true)

    private fun loadCategory(c: Category, focusGrid: Boolean, adultAuthorized: Boolean = false) {
        if (!canLoad()) return
        // Centraliza a senha: clique, seta para baixo e abertura automática seguem a mesma regra.
        if (isAdultCategory(c) && !adultAuthorized) {
            askPin { loadCategory(c, focusGrid, adultAuthorized = true) }
            return
        }
        val requestGeneration = ++catalogGeneration
        val requestSeries = modeSeries
        b.listError.visibility = View.GONE
        val refreshing = currentCategoryId == c.id && !currentCategoryAdult && !isAdultCategory(c) && posters.itemCount > 0
        if (!refreshing) {
            posters.submit(emptyList())
            clearHero()
        }
        cats.select(c)
        currentCategoryId = c.id
        currentCategoryAdult = false
        localAdultIds = emptySet()
        b.sectionTitle.text = c.name

        if (c.id == continueCategoryId) {
            b.progress.visibility = View.GONE
            val list = library.continueItems(modeSeries).filterNot { it.adult || isAdult(it.name) }
            localAdultIds = library.continueAdultIds(modeSeries)
            posters.submit(list)
            b.status.text = "Continuar assistindo • ${list.size} títulos"

            if (list.isNotEmpty()) {
                showHero(list.first())
                if (focusGrid) focusFirstPoster()
            } else {
                b.heroTitle.text = "Continuar assistindo"
                b.heroMeta.text = "Assista por alguns segundos para aparecer aqui."
                b.heroPoster.load(null)
            }
            return
        }

        if (c.id == favoritesCategoryId) {
            b.progress.visibility = View.GONE
            val list = library.favoriteItems(modeSeries).filterNot { it.adult || isAdult(it.name) }
            localAdultIds = library.favoriteAdultIds(modeSeries)
            posters.submit(list)
            b.status.text = "★ Favoritos • ${list.size} títulos"

            if (list.isNotEmpty()) {
                showHero(list.first())
                if (focusGrid) focusFirstPoster()
            } else {
                b.heroTitle.text = "★ Favoritos"
                b.heroMeta.text = "Segure OK em uma capa para adicionar aos favoritos."
                b.heroPoster.load(null)
            }
            return
        }

        currentCategoryAdult = isAdultCategory(c)
        b.progress.visibility = View.VISIBLE
        b.status.text = "${c.name} • carregando..."

        pool.execute {
            try {
                val list = api.items(requestSeries, c.id)
                    .map { if (isAdultCategory(c)) it.copy(adult = true) else it }
                    .filter { isAdultCategory(c) || (!it.adult && !isAdult(it.name)) }

                runIfAlive {
                    if (requestGeneration != catalogGeneration) return@runIfAlive
                    b.progress.visibility = View.GONE
                    if (refreshing && list.isEmpty()) {
                        showListError(com.lpsm.vod.data.CatalogError("Resposta vazia. Mantendo os títulos anteriores."))
                        return@runIfAlive
                    }
                    posters.submit(list)
                    b.status.text = "${c.name} • ${list.size} títulos"

                    if (list.isNotEmpty()) {
                        showHero(list.first())
                        if (focusGrid) focusFirstPoster()
                    } else {
                        clearHero()
                    }
                }
            } catch (e: Exception) {
                runIfAlive {
                    if (requestGeneration != catalogGeneration) return@runIfAlive
                    showListError(e)
                }
            }
        }
    }

    private fun focusSelectedCategory() {
        if (touchDevice && b.root.isInTouchMode) return
        val pos = cats.selectedPosition().coerceAtLeast(0)
        b.categories.scrollToPosition(pos)
        b.categories.postDelayed({
            b.categories.findViewHolderForAdapterPosition(pos)
                ?.itemView
                ?.requestFocus()
        }, 60L)
    }

    private fun showHero(item: PosterItem) {
        b.heroTitle.text = item.name

        val baseText =
            if (item.isSeries) {
                "SÉRIE • OK para abrir temporadas"
            } else {
                "FILME • OK para assistir"
            }

        b.heroMeta.text = when (currentCategoryId) {
            continueCategoryId ->
                "CONTINUAR • OK para retomar • segure OK para remover"

            favoritesCategoryId ->
                "$baseText • ★ Favorito • segure OK para remover"

            else -> {
                if (library.isFavorite(item.id, modeSeries)) {
                    "$baseText • ★ Favorito • segure OK para remover"
                } else {
                    "$baseText • segure OK para favoritar"
                }
            }
        }

        // O painel de destaque fica oculto no celular: não decodifique uma segunda capa.
        if (!touchDevice) b.heroPoster.load(item.image) {
            size(320, 480)
            crossfade(true)
        }
    }

    private fun clearHero() {
        b.heroTitle.text = if (modeSeries) "Séries" else "Filmes"
        b.heroMeta.text = "Escolha uma categoria"
        b.heroPoster.load(null)
    }

    private fun handlePosterAction(item: PosterItem) {
        when (currentCategoryId) {
            continueCategoryId -> {
                library.removeContinue(item.id)
                Toast.makeText(
                    this,
                    "Removido de Continuar assistindo",
                    Toast.LENGTH_SHORT
                ).show()
                loadCategory(
                    Category(continueCategoryId, "Continuar assistindo"),
                    focusGrid = false
                )
            }

            favoritesCategoryId -> {
                library.removeFavorite(item.id, modeSeries)
                Toast.makeText(
                    this,
                    "Removido dos favoritos",
                    Toast.LENGTH_SHORT
                ).show()
                loadCategory(
                    Category(favoritesCategoryId, "★ Favoritos"),
                    focusGrid = false
                )
            }

            else -> {
                val added = library.toggleFavorite(
                    item = item,
                    modeSeries = modeSeries,
                    adult = currentCategoryAdult || item.adult || isAdult(item.name)
                )

                Toast.makeText(
                    this,
                    if (added) "Adicionado aos favoritos" else "Removido dos favoritos",
                    Toast.LENGTH_SHORT
                ).show()

                showHero(item)
            }
        }
    }

    private fun itemNeedsPin(item: PosterItem): Boolean =
        item.adult || currentCategoryAdult ||
        localAdultIds.contains(item.id) ||
        isAdult(item.name)

    private fun openItem(item: PosterItem) {
        if (itemNeedsPin(item) && !currentCategoryAdult) {
            askPin { openItemUnlocked(item) }
        } else {
            openItemUnlocked(item)
        }
    }

    private fun openItemUnlocked(item: PosterItem) {
        // Esta parte é a mesma regra da 1.8.0:
        // série SEMPRE abre SeriesActivity para mostrar temporadas/episódios.
        if (item.isSeries) {
            startActivity(
                Intent(this, SeriesActivity::class.java)
                    .putExtra("seriesId", item.id)
                    .putExtra("name", item.name)
                    .putExtra("image", item.image)
                    .putExtra("adult", itemNeedsPin(item))
            )
            return
        }

        val url = item.url ?: return

        val contentKey =
            if (currentCategoryId == continueCategoryId) {
                item.id
            } else {
                "m:${item.id}"
            }

        play(
            url = url,
            headers = item.headers,
            title = item.name,
            contentKey = contentKey,
            image = item.image,
            seriesMode = modeSeries,
            adult = itemNeedsPin(item)
        )
    }

    private fun play(
        url: String,
        headers: Map<String, String>,
        title: String,
        contentKey: String,
        image: String?,
        seriesMode: Boolean,
        adult: Boolean
    ) {
        val intent = Intent(this, PlayerActivity::class.java)
            .putExtra("url", url)
            .putExtra("title", title)
            .putExtra("headers", JSONObject(headers).toString())
            .putExtra("contentKey", contentKey)
            .putExtra("contentName", title)
            .putExtra("contentImage", image)
            .putExtra("contentModeSeries", seriesMode)
            .putExtra("contentAdult", adult)

        startActivity(intent)
    }

    override fun onRestart() {
        super.onRestart()

        // Atualiza listas locais sem refazer download do catálogo.
        when (currentCategoryId) {
            continueCategoryId ->
                loadCategory(
                    Category(continueCategoryId, "Continuar assistindo"),
                    focusGrid = false
                )

            favoritesCategoryId ->
                loadCategory(
                    Category(favoritesCategoryId, "★ Favoritos"),
                    focusGrid = false
                )

            else -> refreshCategoryBar()
        }
    }

    private fun canLoad(): Boolean = !isFinishing && !isDestroyed && !pool.isShutdown

    private fun runIfAlive(action: () -> Unit) {
        runOnUiThread {
            if (canLoad()) action()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (touchDevice && event.action == KeyEvent.ACTION_DOWN && event.keyCode in listOf(
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            b.root.findViewById<View>(R.id.mobileHeader)?.visibility = View.VISIBLE
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_SEARCH) {
            openSearch()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        CrashDiagnostics.showPending(this)
        val generation = (application as VodApplication).foregroundGeneration
        if (generation != foregroundGeneration) {
            foregroundGeneration = generation
            verifyAndLoad()
        }
        heartbeatHandler.removeCallbacks(heartbeat)
        heartbeatHandler.post(heartbeat)
        UpdateManager.onResume(this)

        // Segunda tentativa rápida ajuda TV Boxes que demoram para conectar ao Wi-Fi.
        updateHandler.removeCallbacks(updateCheck)
        updateHandler.postDelayed(updateCheck, 12_000L)
    }

    override fun onActivityResult(r: Int, c: Int, d: Intent?) {
        super.onActivityResult(r,c,d)
        if (r == 9 && c == RESULT_OK) verifyAndLoad()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("modeSeries", modeSeries)
        outState.putString("categoryId", currentCategoryId)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        heartbeatHandler.removeCallbacks(heartbeat)
        updateHandler.removeCallbacks(updateCheck)
        super.onPause()
    }

    override fun onDestroy() {
        pool.shutdownNow()
        heartbeatHandler.removeCallbacksAndMessages(null)
        updateHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
